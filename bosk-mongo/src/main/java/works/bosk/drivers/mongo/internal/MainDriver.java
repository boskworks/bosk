package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.TransactionOptions;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.TransactionBody;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.result.UpdateResult;
import com.mongodb.connection.ServerDescription;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.BsonTimestamp;
import org.bson.BsonValue;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.BoskDriver;
import works.bosk.BoskInfo;
import works.bosk.Identifier;
import works.bosk.MapValue;
import works.bosk.Reference;
import works.bosk.StateTreeNode;
import works.bosk.drivers.PartialDriver;
import works.bosk.drivers.mongo.BsonSerializer;
import works.bosk.drivers.mongo.MongoDriver;
import works.bosk.drivers.mongo.MongoDriverSettings;
import works.bosk.drivers.mongo.MongoDriverSettings.DatabaseFormat;
import works.bosk.drivers.mongo.MongoDriverSettings.InitialDatabaseUnavailableMode;
import works.bosk.drivers.mongo.MongoDriverSettings.SequoiaFormat;
import works.bosk.drivers.mongo.PandoFormat;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.drivers.mongo.exceptions.InitialStateFailureException;
import works.bosk.drivers.mongo.status.MongoStatus;
import works.bosk.exceptions.FlushFailureException;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.RetryableFlushException;
import works.bosk.exceptions.RetryableUpdateException;
import works.bosk.logging.MappedDiagnosticContext.MDCScope;
import works.bosk.util.TunneledCheckedException;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.nor;
import static com.mongodb.client.model.Sorts.ascending;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static works.bosk.ReferenceUtils.rawClass;
import static works.bosk.drivers.mongo.MongoDriverSettings.InitialDatabaseUnavailableMode.DISCONNECT;
import static works.bosk.logging.MappedDiagnosticContext.setupMDC;

/**
 * This is the driver returned to the user by {@link MongoDriver#factory}.
 * This class implements the fault tolerance framework in cooperation with {@link ChangeReceiver}.
 * It's mostly exception handling code and diagnostics.
 * The actual database interactions used to implement the {@link BoskDriver} methods,
 * as well as most interactions with the downstream driver,
 * are delegated to a {@link FormatDriver} object and its {@link UpdateDriver},
 * both of which can be swapped out dynamically as the database format evolves.
 */
public final class MainDriver<R extends StateTreeNode> implements MongoDriver {
	private final BoskInfo<R> boskInfo;
	private final ChangeReceiver receiver;
	private final MongoDriverSettings driverSettings;
	private final BsonSerializer bsonSerializer;
	private final BoskDriver downstream;
	private final Deque<Closeable> closeables = new ArrayDeque<>();
	private final SessionCollection queryCollection;
	private final MongoClient queryClient;
	private final Listener listener;
	private final AtomicBoolean loggedConnectionDiagnostics = new AtomicBoolean(false);
	private final Formatter formatter;

	private final long timescaleMS;
	private final Duration flushTimeout;
	private final Duration queryTimeout;
	private final Duration reinitializationTimeout;

	/**
	 * {@link MongoClient#close()} throws if called more than once.
	 * {@link MongoDriver} is more civilized: subsequent calls do nothing.
	 * Hence, we must keep track of whether we've already closed the {@link MongoClient}.
	 */
	private final AtomicBoolean isClosed = new AtomicBoolean(false);

	/**
	 * Hold this while waiting on {@link #driversChanged}
	 */
	private final ReentrantLock driversLock = new ReentrantLock();

	/**
	 * Wait on this in cases where the current {@link #drivers} isn't working
	 * and might be asynchronously repaired.
	 */
	private final Condition driversChanged = driversLock.newCondition();

	private volatile Drivers<R> drivers;

	/**
	 * Allows tests to install test probes controlling the driver's internals.
	 * <p>
	 * This works because {@code MainDriver} is instantiated
	 * on the same thread as the {@code Bosk}: the probes are read here and
	 * captured at construction, so they apply to every thread that later
	 * does database work. See {@link TestProbes}.
	 */
	private static final ThreadLocal<TestProbes> TEST_PROBES = ThreadLocal.withInitial(TestProbes::noop);

	/**
	 * Replaces the current thread's {@link TestProbes} with the given ones.
	 */
	static void setProbes(TestProbes newProbes) {
		TEST_PROBES.set(newProbes);
	}

	/**
	 * Modifies the current thread's {@link TestProbes} by applying the given
	 * operation, so tests can change an individual probe without discarding the
	 * others.
	 */
	static void modifyProbes(UnaryOperator<TestProbes> op) {
		TEST_PROBES.set(op.apply(TEST_PROBES.get()));
	}

	/**
	 * Clears the current thread's {@link TestProbes} so the next use reverts to
	 * the {@link TestProbes#noop()} default.
	 */
	static void resetProbes() {
		TEST_PROBES.remove();
	}

	record MongoClientFactory(
		Function<MongoClientSettings, MongoClient> function,
		boolean shouldClose
	) {
		static final MongoClientFactory ALWAYS_CREATE = new MongoClientFactory(MongoClients::create, true);
	}

	/**
	 * The driver stack currently in use, the time that the in-memory state
	 * corresponds to, and how the receiver should start its next cursor for that state.
	 *
	 * @param loadTime the time of the snapshot the state was loaded from, or of
	 * the commit that initialized it, or empty if there is no state to compare
	 * change events against
	 * @param cursorStart how the receiver should open its next cursor for this
	 * connection; consuming an event advances this reference without replacing the
	 * format connection, while replacing the connection replaces the reference too
	 */
	private record Drivers<R extends StateTreeNode>(
		FormatDriver<R> formatDriver,
		UpdateDriver updateDriver,
		Optional<BsonTimestamp> loadTime,
		AtomicReference<CursorStart> cursorStart
	) {}

	/**
	 * Records the value of {@link #TEST_PROBES} as it was
	 * at the time of the constructor call.
	 */
	final TestProbes testProbes = TEST_PROBES.get();

	public MainDriver(
		BoskInfo<R> boskInfo,
		MongoClientSettings clientSettings,
		MongoDriverSettings driverSettings,
		BsonSerializer bsonSerializer,
		BoskDriver downstream
	) {
		try (MDCScope _ = setupMDC(boskInfo.name(), boskInfo.instanceID())) {
			this.boskInfo = boskInfo;
			this.driverSettings = driverSettings;
			this.bsonSerializer = bsonSerializer;
			this.downstream = downstream;

			// The timescale on which the system notices outages.
			// Everything below is derived from it.
			timescaleMS = driverSettings.timescaleMS();
			ClientSettings clients = ClientSettings.derive(clientSettings, driverSettings);

			// A flush attempt has one flushTimeout budget, shared by the wait for
			// the loaded state and the wait for the change stream. Normally that's
			// just one event delivery, so one operation's worth of time is ample;
			// a flush that failed during a disconnect and is retrying may also
			// have to wait out a reconnect first.
			// (The flush retries once, so it can take twice this long before
			// throwing a FlushFailureException.)
			flushTimeout = Duration.ofMillis(4L * timescaleMS);

			// The query client's operation timeout, taken from the settings that
			// build the client, so the diagnostic summary cannot drift from it.
			queryTimeout = clients.queryTimeout();

			// How long an operation waits for the change stream to recover and
			// publish a new FormatDriver. This is the sum of the steps of one
			// recovery cycle:
			//
			//   timescaleMS          the connectionLoop's poll interval before it retries
			//   + 3 * timescaleMS    opening the change-stream cursor
			//                        (serverSelectionTimeout plus connectTimeout)
			//   + 4 * timescaleMS    reloading the state (one query, bounded by queryTimeout)
			//
			// = 8 * timescaleMS, plus a little extra so we don't cut off a cycle
			// that is about to succeed.
			reinitializationTimeout = Duration.ofMillis(10L * timescaleMS);

			LOGGER.debug("Timeouts: timescale={}ms flushTimeout={}ms queryTimeout={}ms reinitializationTimeout={}ms",
				timescaleMS, flushTimeout.toMillis(), queryTimeout.toMillis(), reinitializationTimeout.toMillis());

			var clientFactory = testProbes.clientFactory();

			var changeStreamClient = clientFactory.function.apply(clients.changeStream());
			if (clientFactory.shouldClose) {
				closeables.addFirst(changeStreamClient);
			}

			this.queryClient = clientFactory.function.apply(clients.query());
			if (clientFactory.shouldClose) {
				closeables.addFirst(this.queryClient);
			}

			this.queryCollection = SessionCollection.of(queryClient
				.getDatabase(driverSettings.database())
				.getCollection(driverSettings.collection(), BsonDocument.class), queryClient, testProbes.findInterceptor(), testProbes.writeInterceptor(), testProbes.writeListener(), testProbes.commitInterceptor(), testProbes.sessionInterceptor());
			FormatDriver<R> initialFormatDriver = new DisconnectedDriver<>(new Exception("Driver not yet initialized"));
			this.drivers = newDrivers(initialFormatDriver, Optional.empty(), new CursorStart.Now());
			LOGGER.debug("Using database \"{}\" collection \"{}\"", driverSettings.database(), driverSettings.collection());

			this.formatter = new Formatter(boskInfo, bsonSerializer);


			// Build the receiver
			Type rootType = boskInfo.rootReference().targetType();
			ChangeListener listener = this.listener = new Listener(new RemoteCallable<>(
				attrs -> doInitialState(rootType, attrs)));
			var factory = testProbes.listenerFactory();
			if (factory != null) {
				listener = factory.apply(listener);
			}
			this.receiver = new ChangeReceiver(
				boskInfo.name(),
				boskInfo.instanceID(),
				listener,
				driverSettings,
				clients.changeStreamMaxAwaitTimeMS(),
				changeStreamClient
					.getDatabase(driverSettings.database())
					.getCollection(driverSettings.collection(), BsonDocument.class)
			);
		}

	}

	@Override
	@SuppressWarnings("unchecked")
	public <RR extends StateTreeNode> RR initialState() throws InvalidTypeException, InterruptedException, IOException {
		Type rootType = boskInfo.rootReference().targetType();
		try (var _ = beginDriverOperation("initialState({})", rootType)) {
			// The actual loading of the initial state happens on the ChangeReceiver thread.
			// Here, we just wait for that to finish and deal with the consequences.
			var task = listener.initialStateTask;
			if (task == null) {
				throw new IllegalStateException("initialState has already run");
			}
			try {
				InitialStateResult<R> result = task.call(boskInfo.context().getAttributes());
				testProbes.beforeInitialStateApplied().run();
				if (result.fallbackReason() != null) {
					// The driver couldn't initialize the database and fell back to the
					// downstream initial state. Fire the probe on the constructing thread
					// so a throwing probe fails the Bosk constructor.
					testProbes.onDisruption().accept(result.fallbackReason());
				}
				return (RR) rawClass(rootType).cast(result.state());
			} catch (ExecutionException e) {
				switch (e.getCause()) {
					case InitialStateFailureException i -> {
						if (i.getCause() instanceof DownstreamInitialStateException d) {
							switch (d.getCause()) {
								case IOException io -> throw io;
								case InvalidTypeException ite -> throw ite;
								case InterruptedException ie -> throw ie;
								case RuntimeException r -> throw r;
								case null, default -> throw i;
							}
						} else {
							throw i;
						}
					}
					case null, default -> throw new AssertionError("Exception from initialState was not wrapped in InitialStateFailureException: " + e.getClass().getSimpleName(), e);
				}
			} finally {
				LOGGER.debug("Done initialState");
			}
		}
	}

	/**
	 * The result of {@link #doInitialState}: the state to use as the initial state,
	 * plus the reason the driver fell back to the downstream initial state (null if
	 * the database was loaded or initialized successfully).
	 */
	private record InitialStateResult<S>(S state, @Nullable Throwable fallbackReason) {}

	/**
	 * Called on the {@link ChangeReceiver}'s background thread via {@link Listener#initialStateTask}
	 * because it's important that this logic finishes before processing any change events,
	 * and no other change events can arrive concurrently.
	 *
	 * @param diagnosticAttributes the attributes from the {@link #initialState() initialState} call
	 * @throws DatabaseLoadException if unable to load the initial state from the database
	 * @throws DownstreamInitialStateException if we attempt to delegate {@link #initialState} to
	 * the {@link #downstream} driver and it throws an exception
	 */
	private InitialStateResult<R> doInitialState(Type rootType, MapValue<String> diagnosticAttributes) throws InitialStateException {
		// This establishes a safe fallback in case things go wrong. It also causes any
		// calls to driver update methods to wait until we're finished here. (There shouldn't
		// be any such calls while initialState is still running, but this ensures that if any
		// do happen, they won't corrupt our internal state in confusing ways.)
		setDisconnectedDriver(FAILURE_TO_COMPUTE_INITIAL_STATE, currentFormatDriver());

		// In effect, at this point, the entire driver is now single-threaded for the remainder
		// of this method. Our only concurrency concerns now involve database operations performed
		// by other processes.

		R entireState;
		Throwable fallbackReason = null;
		try {
			LoadResult<R> loaded = loadState();
			entireState = loaded.state();

			publishFormatDriver(loaded.driver(), loaded.snapshotTime());
			// The state isn't in the tree yet, but the constructor won't return
			// until it is, and nothing can flush before then.
			loaded.driver().markLoaded(loaded.snapshotTime());
		} catch (UninitializedCollectionException e) {
			// We log this at warn because, in production, this is a big deal.
			// Annoying in tests, so we log it with UNINITIALIZED_COLLECTION_LOGGER so we can selectively disable it.
			UNINITIALIZED_COLLECTION_LOGGER.warn("Database collection is uninitialized; initializing now. ({})", e.getMessage());
			entireState = callDownstreamInitialState();
			try (
				var session = queryCollection.newSession()
			) {
				Identifier epoch = Manifest.newEpoch();
				FormatDriver<R> preferredDriver = newPreferredFormatDriver(epoch);

				// The state document(s) and the manifest must be written atomically,
				// so that a failure partway through initialization doesn't leave the
				// collection half-initialized. This is the one place where MainDriver
				// starts a transaction itself: refurbish already starts its own.
				queryCollection.ensureTransactionStarted();
				try (var _ = boskInfo.context().withOnly(diagnosticAttributes)) {
					preferredDriver.writeAllState(entireState);
				}
				writeManifest(Manifest.forFormat(driverSettings.preferredDatabaseFormat(), epoch));
				session.commitTransactionIfAny();
				// We can now publish the driver knowing that the transaction has committed.
				// The commit's operation time is later than every initialization write,
				// so events at or before it describe a state that we have already
				// replaced: the deletions that emptied the collection, and our own
				// writes. They must not be replayed into the new state.
				BsonTimestamp initializationTime = session.operationTime();
				publishFormatDriver(preferredDriver, initializationTime);
				preferredDriver.markLoaded(initializationTime);
			} catch (RuntimeException | FailedMongoClientSessionException e2) {
				LOGGER.warn("Failed to initialize database; disconnecting", e2);
				setDisconnectedDriver(e2, currentFormatDriver());
				fallbackReason = e2;
			}
		} catch (UnrecognizedFormatException | InvalidCollectionContentsException | IOException | FailedMongoClientSessionException e) {
			throw new DatabaseLoadException("Unable to load initial state from MongoDB", e);
		}
		return new InitialStateResult<>(entireState, fallbackReason);
	}

	/**
	 * The result of {@link #loadState()}: the driver for the format the state
	 * was stored in, the state itself, and the time of the snapshot it was read
	 * from.
	 */
	private record LoadResult<S extends StateTreeNode>(FormatDriver<S> driver, S state, BsonTimestamp snapshotTime) {}

	/**
	 * Loads the database state in a consistent snapshot.
	 * <p>
	 * The returned snapshot time identifies the state the database had when the
	 * load began: change events at or before it are already reflected in the
	 * returned state.
	 *
	 * @throws UninitializedCollectionException if the collection has not been initialized
	 * @throws UnrecognizedFormatException if the collection does not contain a format we recognize
	 * @throws InvalidCollectionContentsException if the collection contents are invalid
	 * @throws IOException if the state documents could not be read
	 * @throws FailedMongoClientSessionException if a session could not be started
	 */
	private LoadResult<R> loadState() throws UninitializedCollectionException, UnrecognizedFormatException, InvalidCollectionContentsException, IOException, FailedMongoClientSessionException {
		try (var _ = queryCollection.newReadOnlySession()) {
			// All the load's reads come from one snapshot, whose time tells the
			// listener which change events the loaded state already includes. A
			// transaction is consistent too, but its operation time moves past
			// the snapshot boundary, leaving nothing to compare against.
			BsonTimestamp snapshotTime = queryCollection.establishSnapshot();
			FormatDriver<R> driver = detectFormat();
			R state = driver.loadAllState();
			return new LoadResult<>(driver, state, snapshotTime);
		}
	}

	/**
	 * @throws DownstreamInitialStateException only
	 */
	private R callDownstreamInitialState() throws DownstreamInitialStateException {
		try {
			return downstream.initialState();
		} catch (RuntimeException | Error | InvalidTypeException | IOException | InterruptedException e) {
			LOGGER.error("Downstream driver failed to compute initial state", e);
			throw new DownstreamInitialStateException("Fatal error: downstream driver failed to compute initial state", e);
		}
	}

	/**
	 * Rewrites the collection in the preferred format, and returns once the transaction has committed.
	 * A same-format refurbish keeps the root document and updates it in place,
	 * so connected drivers see ordinary state events rather than a collection rewrite.
	 * A format-changing refurbish deletes the old state,
	 * so the change stream makes every driver reload.
	 * The write is done through a temporary driver that is never published.
	 * <p>
	 * The transaction body can't throw checked exceptions, so it tunnels them
	 * through {@link TunneledCheckedException}; this method is both the method
	 * that contains the throws and the method that catches them, which unwraps
	 * back to the checked {@link IOException} that our callers expect.
	 */
	private void refurbishTransaction() throws IOException {
		try {
			runRefurbishTransaction(
				() -> {
					LOGGER.debug("Refurbishing to {}", driverSettings.preferredDatabaseFormat());
					testProbes.beforeRefurbishLoad().run();
					try {
						DatabaseFormat preferredFormat = driverSettings.preferredDatabaseFormat();
						Identifier epoch;
						boolean formatChanged;
						R allState;
						// loadAllState seeds the live driver's field tracker, which
						// event processing also updates, so the two must not run
						// concurrently.
						synchronized (receiver) {
							// Use the driver that does the load throughout: a retry can run after
							// another replica refurbished the collection, so the driver this
							// operation started with may no longer describe what was loaded.
							FormatDriver<R> loadingDriver = currentFormatDriver();
							allState = loadingDriver.loadAllState();
							formatChanged = !preferredFormat.equals(loadingDriver.format());
							epoch = formatChanged ? Manifest.newEpoch() : loadingDriver.epoch();
						}

						// The write goes through a temporary driver that is never published,
						// so it has no effect on the live driver or its event processing.
						FormatDriver<R> newFormatDriver = newPreferredFormatDriver(epoch);

						// The manifest is replaced by writeManifest anyway,
						// so deleting it has no value; and if we do delete it, then every
						// FormatDriver must cope with deletions of the manifest document
						// to avoid disconnection during refurbish operations,
						// which is a burden. Let's just not.
						Bson deletionFilter = new BsonDocument("_id", new BsonDocument("$ne", MANIFEST_ID));
						if (!formatChanged) {
							// A same-format refurbish preserves the root document, so omit it from the deletion
							deletionFilter = and(deletionFilter, nor(newFormatDriver.rootDocumentsFilter()));
						}
						LOGGER.trace("Deleting state documents: {}", deletionFilter);
						testProbes.beforeRefurbishDelete().run();
						queryCollection.deleteMany(deletionFilter);

						newFormatDriver.writeAllState(allState);
						if (formatChanged) {
							writeManifest(Manifest.forFormat(preferredFormat, epoch));
						}
						return null;
					} catch (InvalidCollectionContentsException e) {
						throw new TunneledCheckedException(new IOException("Unable to refurbish database collection with invalid contents", e));
					} catch (IOException e) {
						throw new TunneledCheckedException(e);
					}
				},
				// Refurbish loads and rewrites the whole state, so it gets the
				// same budget as a reconnect-and-reload rather than the client
				// library's fixed 120-second default, which wouldn't scale with
				// timescaleMS.
				TransactionOptions.builder()
					.timeout(reinitializationTimeout.toMillis(), MILLISECONDS)
					.build());
		} catch (TunneledCheckedException e) {
			// The body only tunnels IOExceptions, so this cast is safe.
			throw (IOException) e.getCause();
		}
	}


	@Override
	public <T> void submitReplacement(Reference<T> target, T newValue) {
		initializeEnclosingPolyfills(target);
		doRetryableUpdate(() -> currentUpdateDriver().submitReplacement(target, newValue),
			"submitReplacement({})", target);
	}

	@Override
	public <T> void submitConditionalReplacement(Reference<T> target, T newValue, Reference<Identifier> precondition, Identifier requiredValue) {
		initializeEnclosingPolyfills(target);
		doRetryableUpdate(() -> currentUpdateDriver().submitConditionalReplacement(target, newValue, precondition, requiredValue),
			"submitConditionalReplacement({}, {}={})", target, precondition, requiredValue);
	}

	@Override
	public <T> void submitConditionalCreation(Reference<T> target, T newValue) {
		initializeEnclosingPolyfills(target);
		doRetryableUpdate(() -> currentUpdateDriver().submitConditionalCreation(target, newValue),
			"submitConditionalCreation({})", target);
	}

	@Override
	public <T> void submitDeletion(Reference<T> target) {
		AbstractFormatDriver.requireDeletable(target);
		initializeEnclosingPolyfills(target);
		doRetryableUpdate(() -> currentUpdateDriver().submitDeletion(target),
			"submitDeletion({})", target);
	}

	@Override
	public <T> void submitConditionalDeletion(Reference<T> target, Reference<Identifier> precondition, Identifier requiredValue) {
		AbstractFormatDriver.requireDeletable(target);
		initializeEnclosingPolyfills(target);
		doRetryableUpdate(() -> currentUpdateDriver().submitConditionalDeletion(target, precondition, requiredValue),
			"submitConditionalDeletion({}, {}={})", target, precondition, requiredValue);
	}

	/**
	 * Materializes each missing enclosing polyfill as its own retryable update
	 * before the main update, since polyfills are independent updates and not
	 * part of the main update's atomic unit.
	 */
	private void initializeEnclosingPolyfills(Reference<?> target) {
		bsonSerializer.initializeAllEnclosingPolyfills(target, new PartialDriver() {
			@Override
			public <T> void submitConditionalCreation(Reference<T> target, T newValue) {
				doRetryableUpdate(() -> currentUpdateDriver().submitConditionalCreation(target, newValue),
					"submitConditionalCreation({})", target);
			}
		});
	}

	private Drivers<R> currentDrivers() {
		return drivers;
	}

	private FormatDriver<R> currentFormatDriver() {
		return currentDrivers().formatDriver();
	}

	private UpdateDriver currentUpdateDriver() {
		return currentDrivers().updateDriver();
	}

	@Override
	public void flush() throws IOException, InterruptedException {
		try {
			doRetryableFlush();
		} catch (IOException e) {
			throw classifyFlushFailure(e, reinitializationTimeout);
		} catch (RuntimeException e) {
			throw classifyFlushFailure(e, reinitializationTimeout);
		}
	}

	/**
	 * Runs a flush attempt under the flush's own failure policy.
	 * <p>
	 * Flush is read-only: a failed read says nothing about the receiver's change
	 * stream. The policy can therefore differ from the one updates use, which
	 * must assume a failed write may have applied.
	 */
	private void doRetryableFlush() throws IOException, InterruptedException {
		try (var _ = beginDriverOperation("flush")) {
			FormatDriver<R> driverInUse = currentDrivers().formatDriver();
			RetryableOperation<IOException, InterruptedException> operation = () -> currentFormatDriver().flush();
			try {
				operation.run();
			} catch (DisconnectedException e) {
				LOGGER.debug("Driver is disconnected; will wait and retry flush ({})", e.getMessage());
				waitAndRetry(operation, "flush");
			} catch (Exception e) {
				if (isInterrupt(e)) {
					Thread.interrupted();
					LOGGER.debug("Interrupted during flush; will retry without disconnecting", e);
					waitAndRetry(operation, "flush");
				} else if (flushNeedsReload(e)) {
					disconnectAndRetry(driverInUse, e, operation, "flush");
				} else {
					LOGGER.debug("Flush failed without requiring a disconnect; will retry", e);
					waitAndRetry(operation, "flush");
				}
			} finally {
				LOGGER.debug("Finished operation flush");
			}
		}
	}

	/**
	 * Whether a failed flush attempt must rebuild the driver rather than retry
	 * against the same one. A failed database read doesn't mean the receiver's
	 * stream is broken, so it retries; that includes a request error such as an
	 * authorization failure, which reloading cannot fix either. A timeout,
	 * database content that no longer matches this driver, or an oplog that no
	 * longer contains the flush's starting point cannot be fixed by retrying
	 * against the same barrier.
	 */
	static boolean flushNeedsReload(Exception e) {
		return switch (e) {
			case FlushTimeoutException _,
				DatabaseContentException _,
				OplogHistoryLostException _ -> true;
			case MongoException _ -> false;
			case FlushFailureException _ -> false;
			default -> true;
		};
	}

	static IOException classifyFlushFailure(IOException e, Duration retryAfter) {
		return switch (e) {
			case FlushTimeoutException timeout -> new RetryableFlushException(retryAfter, timeout);
			default -> e;
		};
	}

	static IOException classifyFlushFailure(RuntimeException e, Duration retryAfter) {
		return switch (e) {
			case ImmediateReconnectException immediate -> {
				// Immediate-reconnect conditions aren't retryable-later conditions. If this
				// escaped the receiver, it's a persistent format problem.
				yield new FlushFailureException(immediate);
			}
			case DisconnectedException disconnected -> new RetryableFlushException(retryAfter, disconnected);
			case MongoException m when MongoFailures.isTransient(m) ->
				new RetryableFlushException(retryAfter, m);
			default -> new FlushFailureException(e);
		};
	}

	/**
	 * Refurbish is the one operation that always <em>must</em> happen in a transaction,
	 * or else we could fail after deleting the existing contents but before rewriting them,
	 * which would be catastrophic.
	 * <p>
	 * <em>Design note:</em> This operation shouldn't do any special coordination with
	 * the receiver/listener system, because other replicas won't.
	 * That system needs to cope with refurbish operations without any help.
	 * <p>
	 * In particular, it publishes no new FormatDriver.
	 * A same-format refurbish updates the root document in place,
	 * so connected drivers process it as an ordinary write.
	 * A format-changing refurbish makes them reload because the collection's format has changed.
	 * <p>
	 * A failure is reported to the caller without disconnecting the current
	 * format connection. Either the transaction committed, and the receiver
	 * learns about the rewrite from the change stream, or it did not, leaving
	 * the current format connection valid.
	 */
	@Override
	public void refurbish() throws IOException {
		try (var _ = beginDriverOperation("refurbish")) {
			try {
				refurbishTransaction();
			} finally {
				LOGGER.debug("Finished operation refurbish");
			}
		}
	}

	@Override
	public MongoStatus readStatus() throws Exception {
		try (
			var _ = queryCollection.newReadOnlySession()
		) {
			Manifest manifest = loadManifest().manifest();
			MongoStatus partialResult = detectFormat(manifest).readStatus();
			return partialResult.with(driverSettings.preferredDatabaseFormat(), manifest);
		}
	}

	@Override
	public void close() {
		// Each step is attempted even if an earlier one fails, because closing the
		// MongoClients is what aborts any transaction the session's own close missed.
		var suppressedExceptions = new ArrayList<Exception>();
		closeQuietly(receiver::close, suppressedExceptions);
		closeQuietly(currentFormatDriver()::close, suppressedExceptions);
		if (!isClosed.getAndSet(true)) {
			// It's important we don't call these twice, or else they will throw
			closeables.forEach(closeable -> closeQuietly(closeable::close, suppressedExceptions));
		}
		if (!suppressedExceptions.isEmpty()) {
			var e = new IllegalStateException("Exceptions occurred while closing MainDriver");
			suppressedExceptions.forEach(e::addSuppressed);
			throw e;
		}
	}

	@FunctionalInterface
	private interface CloseAction {
		void close() throws Exception;
	}

	private static void closeQuietly(CloseAction action, List<Exception> suppressedExceptions) {
		try {
			action.close();
		} catch (Exception e) {
			LOGGER.warn("Exception while closing; will be reported together with any others", e);
			suppressedExceptions.add(e);
		}
	}

	/**
	 * Contains logic that runs on the {@link ChangeReceiver}'s background thread
	 * to update {@link MainDriver}'s state in response to various occurrences.
	 */
	private class Listener implements ChangeListener {
		final RemoteCallable<MapValue<String>, InitialStateResult<R>, InitialStateException> initialStateTask;

		private Listener(RemoteCallable<MapValue<String>, InitialStateResult<R>, InitialStateException> initialStateTask) {
			this.initialStateTask = initialStateTask;
		}

		@Override
		public CursorStart cursorStart() {
			return currentDrivers().cursorStart().get();
		}

		@Override
		public void onCursorStarted(CursorStart start) throws
			UnrecognizedFormatException,
			FailedMongoClientSessionException,
			InterruptedException,
			IOException,
			InitialStateException,
			InvalidCollectionContentsException
		{
			LOGGER.debug("onCursorStarted({})", start);
			if (!(start instanceof CursorStart.Now)) {
				LOGGER.debug("Keeping existing format connection for resumed cursor");
				return;
			}
			logConnectionDiagnostics();
			if (initialStateTask.isDone()) {
				LoadResult<R> loaded;
				try {
					LOGGER.debug("Loading database state to submit to downstream driver");
					loaded = loadState();
					LOGGER.trace("Loaded state: {}", loaded.state());
				} catch (UninitializedCollectionException e) {
					// We don't auto-initialize after the initialStateTask is done
					throw new DatabaseLoadException("Cannot reload state from database", e);
				}

				// Note: can't call downstream methods with a session open,
				// because that could run hooks, which could themselves submit
				// new updates, and those updates need their own session.

				// Update the FormatDriver before submitting the new state downstream in case
				// a hook is triggered that calls more driver methods.
				// Note: that there's no risk that another thread will submit a downstream update "out of order"
				// before ours (below) because this code runs on the ChangeReceiver thread, which is
				// the only thread that submits updates downstream.

				publishFormatDriver(loaded.driver(), loaded.snapshotTime());

				downstream.submitReplacement(boskInfo.rootReference(), loaded.state());
				LOGGER.debug("Done submitting downstream");

				loaded.driver().markLoaded(loaded.snapshotTime());
			} else {
				LOGGER.debug("Running initialStateTask");
				try {
					initialStateTask.run();
				} catch (InitialStateException | RuntimeException e) {
					handleInitFailure(e);
					if (driverSettings.initialDatabaseUnavailableMode() == DISCONNECT) {
						throw new DatabaseLoadException("Unable to load initial state from MongoDB", e);
					}
				}
				awaitBoskReady();
			}
		}

		/**
		 * Blocks until the bosk is ready to accept updates.
		 *
		 * @throws InitialStateFailureException if the {@link Bosk} constructor failed
		 * after the state was loaded
		 */
		private void awaitBoskReady() throws InterruptedException, InitialStateFailureException {
			try {
				boskInfo.boskFuture().get();
			} catch (ExecutionException e) {
				throw new InitialStateFailureException("Bosk construction failed after loading the initial state", e.getCause());
			}
		}

		@Override
		public void onEvent(ChangeStreamDocument<BsonDocument> event) throws UnprocessableEventException, CollectionRewrittenException {
			LOGGER.debug("onEvent({}:{})", event.getOperationType().getValue(), getDocumentKeyValue(event));
			LOGGER.trace("Event details: {}", event);
			switch (event.getOperationType()) {
				case INSERT:
				case UPDATE:
				case REPLACE:
				case DELETE:
					break;
				case RENAME:
				case DROP:
				case DROP_DATABASE:
				case INVALIDATE:
				case OTHER:
					throw new UnprocessableEventException("Disruptive event received", event.getOperationType());
			}
			BsonTimestamp eventTime = event.getClusterTime();
			if (eventTime == null) {
				throw new UnprocessableEventException("Change event has no cluster time", event.getOperationType());
			}
			AtomicReference<CursorStart> cursorStart = currentDrivers().cursorStart();
			Optional<BsonTimestamp> loadTime = currentDrivers().loadTime();
			// Events at or before the load time are already reflected in the
			// driver's state.
			if (loadTime.isPresent() && eventTime.compareTo(loadTime.get()) <= 0) {
				LOGGER.debug("Ignoring {} event at {}, at or before the state's boundary at {}",
					event.getOperationType(), eventTime, loadTime.get());
			} else {
				currentFormatDriver().onEvent(event);
			}
			BsonDocument resumeToken = event.getResumeToken();
			if (resumeToken != null) {
				cursorStart.set(new CursorStart.AfterToken(resumeToken));
			}
		}

		private Object getDocumentKeyValue(ChangeStreamDocument<BsonDocument> event) {
			BsonDocument documentKey = event.getDocumentKey();
			if (documentKey == null) {
				return null;
			} else  {
				BsonValue value = documentKey.get("_id");
				if (value instanceof BsonString b) {
					return b.getValue();
				} else {
					return value;
				}
			}
		}

		@Override
		public void onConnectionFailed(Exception cause) throws DownstreamInitialStateException {
			LOGGER.debug("onConnectionFailed");
			// If there's an initialStateAction, the main thread is waiting for us.
			// Signal the failure to the waiting main thread.
			if (initialStateTask.isDone()) {
				LOGGER.debug("Nothing to do");
			} else {
				handleInitFailure(cause);
			}
		}

		/**
		 * Resolves a failure to load the initial state from the database, from either
		 * {@link #onCursorStarted} (the change stream cursor opened but reading the
		 * state failed) or {@link ChangeListener#onConnectionFailed} (the cursor could not open).
		 * Both converge here so the {@link InitialDatabaseUnavailableMode mode} decision
		 * lives in exactly one place.
		 *
		 * @param cause why we were unable to load the initial state from the database
		 * @throws DownstreamInitialStateException if DISCONNECT mode was used and the
		 * downstream driver also failed to provide initial state
		 */
		private void handleInitFailure(Exception cause) throws DownstreamInitialStateException {
			switch (driverSettings.initialDatabaseUnavailableMode()) {
				case FAIL_FAST:
					LOGGER.debug("Unable to load initial state from database; aborting initialization", cause);
					initialStateTask.fail(new InitialStateFailureException("Unable to load initial state from MongoDB", cause));
					break;
				case DISCONNECT:
					LOGGER.info("Unable to load initial state from database; will proceed with downstream.initialState", cause);
					setDisconnectedDriver(cause, currentFormatDriver());
					try {
						initialStateTask.complete(new InitialStateResult<>(callDownstreamInitialState(), null));
					} catch (DownstreamInitialStateException e) {
						// The main thread gets an InitialStateFailureException
						var mainThreadException = new InitialStateFailureException("Unable to obtain initial state from MongoDB or downstream driver", e);
						mainThreadException.addSuppressed(cause);
						initialStateTask.fail(mainThreadException);

						// The ChangeReceiver thread gets the original DownstreamInitialStateException
						throw e;
					}
					break;
			}
		}

		@Override
		public void onDisconnect(Throwable e) {
			LOGGER.debug("onDisconnect({})", e.toString());
			FormatDriver<R> driverInUse = currentFormatDriver();
			driverInUse.close();
			setDisconnectedDriver(e, driverInUse);
		}
	}

	private FormatDriver<R> newPreferredFormatDriver(Identifier epoch) {
		return newFormatDriver(driverSettings.preferredDatabaseFormat(), epoch);
	}

	private FormatDriver<R> detectFormat() throws UninitializedCollectionException, UnrecognizedFormatException {
		return detectFormat(loadManifest().manifest());
	}

	private FormatDriver<R> detectFormat(Manifest manifest) {
		LOGGER.debug("Detecting format");
		return newFormatDriver(manifest.format(), manifest.epoch());
	}

	record ManifestInfo(Manifest manifest, @Nullable BsonString manifestId) {}

	private ManifestInfo loadManifest() throws UnrecognizedFormatException, UninitializedCollectionException {
		// The manifest ID is deliberately chosen to sort first by ID.
		// This way we can distinguish three cases in one query:
		// 1) No documents at all: the collection is uninitialized.
		// 2) A manifest document exists: the collection is initialized and we can proceed.
		// 3) No manifest document, but another document exists: the collection contents are invalid.
		try (DocCursor cursor = queryCollection
			.find(new BsonDocument())
			.sort(ascending("_id"))
			.limit(1)
			.cursor()
		) {
			if (cursor.hasNext()) {
				BsonDocument doc = cursor.next();
				if (MANIFEST_ID.equals(doc.getString("_id"))) {
					return new ManifestInfo(formatter.decodeManifest(doc), doc.getString("_id"));
				} else {
					throw new UnrecognizedFormatException("Manifest document not found: "
						+ "collection=" + driverSettings.database()
						+ "." + driverSettings.collection()
						+ " _id=" + MANIFEST_ID
						+ "; found \"" + doc.getString("_id") + "\"");
				}
			} else {
				throw new UninitializedCollectionException(
					"Collection is empty: " + driverSettings.database()
						+ "." + driverSettings.collection()
				);
			}
		}
	}

	/**
	 * Meant for tests
	 */
	ManifestInfo loadManifestInfo() throws UnrecognizedFormatException, FailedMongoClientSessionException, UninitializedCollectionException {
		try (var _ = queryCollection.newReadOnlySession()) {
			return loadManifest();
		}
	}

	/**
	 * Writes the manifest document declaring the given format. Called as part of
	 * initializing the collection, so it must occur in the same transaction as the
	 * {@link FormatDriver#writeAllState} call that writes the state documents.
	 */
	private void writeManifest(Manifest manifest) {
		BsonDocument doc = new BsonDocument("_id", MANIFEST_ID);
		doc.putAll((BsonDocument) formatter.object2bsonValue(manifest, Manifest.class));
		BsonDocument filter = new BsonDocument("_id", MANIFEST_ID);
		LOGGER.debug("| Initial manifest: {}", doc);
		ReplaceOptions options = new ReplaceOptions().upsert(true);
		UpdateResult result = queryCollection.replaceOne(filter, doc, options);
		LOGGER.debug("| Manifest result: {}", result);
	}

	private Drivers<R> newDrivers(FormatDriver<R> formatDriver, Optional<BsonTimestamp> loadTime, CursorStart cursorStart) {
		return new Drivers<>(formatDriver, newUpdateDriver(formatDriver), loadTime,
			new AtomicReference<>(cursorStart));
	}

	private UpdateDriver newUpdateDriver(FormatDriver<R> driver) {
		return new UpdateDriver(driver, queryCollection, timescaleMS, reason -> setDisconnectedDriver(reason, driver));
	}

	private FormatDriver<R> newFormatDriver(DatabaseFormat format, Identifier epoch) {
		return switch (format) {
			case SequoiaFormat _ -> new SequoiaFormatDriver<>(
				boskInfo,
				queryCollection,
				driverSettings,
				bsonSerializer,
				flushTimeout,
				downstream,
				epoch
			);
			case PandoFormat pandoFormat -> new PandoFormatDriver<>(
				boskInfo,
				queryCollection,
				driverSettings,
				pandoFormat,
				bsonSerializer,
				flushTimeout,
				downstream,
				epoch);
		};
	}


	private MDCScope beginDriverOperation(String description, Object... args) {
		if (isClosed.get()) {
			throw new IllegalStateException("Driver is closed");
		}
		MDCScope ex = setupMDC(boskInfo.name(), boskInfo.instanceID());
		if (LOGGER.isDebugEnabled()) {
			Object[] argsWithContext = new Object[args.length + 2];
			System.arraycopy(args, 0, argsWithContext, 0, args.length);
			argsWithContext[args.length] = boskInfo.name();
			argsWithContext[args.length + 1] = boskInfo.instanceID();
			LOGGER.debug(description + " w/{}@{}", argsWithContext);
		}
		if (driverSettings.testing().eventDelayMS() < 0) {
			LOGGER.debug("| eventDelayMS {}ms ", driverSettings.testing().eventDelayMS());
			try {
				Thread.sleep(-driverSettings.testing().eventDelayMS());
			} catch (InterruptedException e) {
				LOGGER.debug("Sleep interrupted", e);
			}
		}
		return ex;
	}

	/**
	 * Runs an update operation, conventionally a {@link BoskDriver} submit method,
	 * which doesn't declare checked exceptions.
	 * <p>
	 * The MongoDB client retries a retryable write itself, preserving the write
	 * identity so it applies at most once. We retry an attempt only when the
	 * previous attempt definitely did not apply: the driver was disconnected, or
	 * no write was dispatched to the MongoDB client during the attempt, including
	 * any polyfill writes before the main update, or a format change made the
	 * write miss. In those
	 * cases the retry does not depend on the receiver having caught up, and
	 * reloading is unnecessary when the driver is still connected.
	 * <p>
	 * A failure after a write may have been dispatched is not replayed against
	 * the same driver: that would create a new retryable-write identity and
	 * could apply the update twice. A transient failure in that case reaches the
	 * caller as {@link RetryableUpdateException} without disconnecting the
	 * driver; other failures disconnect and are rethrown.
	 */
	private void doRetryableUpdate(Runnable operationArg, String description, Object... args) {
		try (var _ = beginDriverOperation(description, args)) {
			try {
				for (int attempt = 1; ; attempt++) {
					// Capture the driver now so a failure doesn't tear down a replacement.
					FormatDriver<R> driverInUse = currentDrivers().formatDriver();
					try {
						operationArg.run();
						return;
					} catch (RetryableUpdateException e) {
						throw e;
					} catch (IllegalArgumentException e) {
						// Invalid update input is a caller error, not a database-health problem,
						// so don't disconnect a healthy driver.
						throw e;
					} catch (RuntimeException e) {
						boolean retrying = attempt < MAX_UPDATE_ATTEMPTS;
						if (e instanceof DisconnectedException) {
							if (retrying) {
								LOGGER.debug("Driver is disconnected; will wait and retry operation ({})", e.getMessage());
								waitForReconnect(description, args);
							} else {
								throw e;
							}
						} else if (isInterrupt(e)) {
							// An interrupt gives us no indication that we've lost the ability
							// to follow the collection's state via change events, so don't
							// disconnect a healthy driver. Retry immediately (waitAndRetry
							// skips its wait because the driver is healthy).
							Thread.interrupted();
							if (retrying) {
								LOGGER.debug("Interrupted during update; will retry without disconnecting", e);
								waitForReconnect(description, args);
							} else {
								throw e;
							}
						} else if (e instanceof MongoException m) {
							if (MongoFailures.isTransient(m)) {
								if (retrying) {
									LOGGER.debug("Transient database failure before a write was dispatched; will retry update without disconnecting", m);
									waitForReconnect(description, args);
								} else {
									// The retry failed too. The driver is still connected, so tell the
									// caller to try again later instead of reporting a disconnect.
									throw new RetryableUpdateException("Database failure outlasted the update retry", Duration.ofMillis(timescaleMS), m);
								}
							} else {
								// UpdateDriver disconnects for failures after a write was dispatched.
								LOGGER.debug("Rethrowing MongoException", m);
								throw m;
							}
						} else {
							LOGGER.debug("Unexpected exception; disconnecting", e);
							logTimeoutDiagnostics(description, e);
							setDisconnectedDriver(e, driverInUse);
							throw e;
						}
					}
				}
			} finally {
				LOGGER.debug("Finished operation " + description, args);
			}
		}
	}

	/**
	 * Whether the failure is an interrupt, which says nothing about the driver's
	 * ability to follow the collection.
	 * <p>
	 * We can't catch these in their own clauses, because the operation's thrown
	 * type is a generic type parameter that could be any checked exception. The
	 * MongoDB driver wraps interrupts as {@link MongoInterruptedException}.
	 */
	private static boolean isInterrupt(Exception e) {
		return e instanceof InterruptedException || e instanceof MongoInterruptedException;
	}

	/**
	 * Rebuilds the driver after a failure and retries the operation once.
	 */
	private <X extends Exception, Y extends Exception> void disconnectAndRetry(FormatDriver<R> driverInUse, Exception e, RetryableOperation<X,Y> operation, String description, Object... args) throws X,Y {
		disconnectForRetry(driverInUse, e, description);
		waitAndRetry(operation, description, args);
	}

	private void disconnectForRetry(FormatDriver<R> driverInUse, Exception e, String description) {
		LOGGER.debug("Unexpected exception; will disconnect and retry operation", e);
		logTimeoutDiagnostics(description, e);
		setDisconnectedDriver(e, driverInUse);
	}

	/**
	 * Runs {@code body} in a transaction owned by MongoDB's client library,
	 * which retries the transaction on transient errors within its timeout budget.
	 * Failures are reported to the caller without disconnecting the driver.
	 */
	private <T> T runRefurbishTransaction(TransactionBody<T> body, TransactionOptions options) throws IOException {
		try (var session = queryCollection.newSession()) {
			return queryCollection.withTransaction(options, body);
		} catch (FailedMongoClientSessionException e) {
			throw new IOException("Unable to start a MongoDB session for refurbish", e);
		} catch (MongoException e) {
			throw new IOException("Refurbish transaction failed", e);
		}
	}

	private <X extends Exception, Y extends Exception> void waitAndRetry(RetryableOperation<X, Y> operation, String description, Object... args) throws X, Y {
		waitForReconnect(description, args);
		operation.run();
	}

	private void waitForReconnect(String description, Object... args) {
		testProbes.prePublicationWaitAction().run();
		driversLock.lock();
		try {
			// The driver may have recovered before we acquired the lock; the loop's
			// first predicate check handles that without waiting.
			long remainingNanos = reinitializationTimeout.toNanos();
			while (drivers.formatDriver() instanceof DisconnectedDriver<R> && remainingNanos > 0) {
				LOGGER.debug("Waiting for MongoDB to reconnect for {} ms", MILLISECONDS.convert(remainingNanos, NANOSECONDS));
				remainingNanos = driversChanged.awaitNanos(remainingNanos);
			}
			if (drivers.formatDriver() instanceof DisconnectedDriver<R>) {
				LOGGER.warn("Timed out waiting for MongoDB to reconnect; will retry anyway, but the operation may fail");
				logTimeoutDiagnostics(description, null);
			}
		} catch (InterruptedException e) {
			// In a library, it's hard to know what a user expects when interrupting a thread.
			// Usually they'd like to stop the current operation, but since most BoskDriver methods
			// don't throw InterruptedException, we have no clear way to report this to the application.
			//
			// We're going to assume the user would be satisfied if, instead of aborting,
			// the operation succeeded or failed immediately, and so we'll respond to the interruption
			// by retrying immediately. On failure, the exception thrown to the application
			// will be the natural one we would have thrown anyway; on success, the effect will be
			// as though it had succeeded on the first attempt and the retry hadn't been necessary.
			//
			// This is not ideal if the operation we're retrying is time-consuming,
			// because the interruption won't have the desired effect of stopping the operation,
			// and two interruptions would be required; but this seems like a decent compromise
			// until we devise something better. Hopefully this kind of behaviour is not too astonishing
			// to a user of a library that contains automatic retry logic.
			LOGGER.debug("Interrupted while waiting to retry; proceeding");
		} finally {
			driversLock.unlock();
		}
		LOGGER.debug("Retrying " + description + " w/" + drivers.formatDriver().getClass().getSimpleName(), args);
	}

	/**
	 * Logs information to help diagnose a timeout, in particular to show whether
	 * {@code timescaleMS} is too small relative to the network round trip.
	 */
	private void logTimeoutDiagnostics(String phase, Throwable cause) {
		if (LOGGER.isDebugEnabled()) {
			LOGGER.debug("Timeout diagnostics ({}): {}", phase, diagnosticSummary(), cause);
		}
	}

	/**
	 * Logs the measured round trip the first time we connect, so that a timescale
	 * that is too small relative to the network shows up before it causes a
	 * failure.
	 */
	private void logConnectionDiagnostics() {
		if (loggedConnectionDiagnostics.compareAndSet(false, true) && LOGGER.isDebugEnabled()) {
			LOGGER.debug("Connection diagnostics: {}", diagnosticSummary());
		}
	}

	/**
	 * A summary of the timeout settings and the measured network round trip,
	 * suitable for inclusion in a log message. When the round trip is a large
	 * fraction of the timescale, this suggests a larger timescale.
	 */
	private String diagnosticSummary() {
		StringBuilder result = new StringBuilder()
			.append("timescaleMS=").append(timescaleMS)
			.append(", flushTimeoutMS=").append(flushTimeout.toMillis())
			.append(", queryTimeoutMS=").append(queryTimeout.toMillis())
			.append(", reinitializationTimeoutMS=").append(reinitializationTimeout.toMillis());
		long minRoundTripMS = measuredMinRoundTripMS();
		if (minRoundTripMS < 0) {
			result.append(", roundTrip=not measured yet");
		} else {
			result.append(", minRoundTrip=").append(minRoundTripMS).append("ms");
			if (minRoundTripMS * 10 > timescaleMS) {
				result.append(", suggestedTimescaleMS=").append(minRoundTripMS * 10);
			}
		}
		return result.toString();
	}

	/**
	 * @return the smallest recent round-trip time the driver has measured for any
	 * server, in milliseconds, or -1 if it hasn't measured one yet.
	 */
	private long measuredMinRoundTripMS() {
		try {
			long minNanos = -1;
			for (ServerDescription server : queryClient.getClusterDescription().getServerDescriptions()) {
				long nanos = server.getRoundTripTimeNanos();
				if (nanos > 0 && (minNanos < 0 || nanos < minNanos)) {
					minNanos = nanos;
				}
			}
			return minNanos < 0 ? -1 : MILLISECONDS.convert(minNanos, NANOSECONDS);
		} catch (RuntimeException e) {
			LOGGER.debug("Unable to read the measured round trip time", e);
			return -1;
		}
	}

	/**
	 * Disconnects the current {@link FormatDriver} from the {@link MainDriver}: the
	 * FormatDriver is closed and discarded, and {@link #drivers} becomes a
	 * {@link DisconnectedDriver} that refuses updates.
	 * <p>
	 * Does not signal threads waiting on {@link #driversChanged}: there's no point
	 * waking them to retry with {@link DisconnectedDriver} (which is bound to fail); they
	 * might as well keep waiting and hope for another better driver to arrive instead.
	 * <p>
	 * This is called by code that is already handling a failure: an operation that failed
	 * and will be retried, or a change-stream problem the receiver is recovering from. Its
	 * only job is to keep the driver from submitting updates while its understanding of the
	 * database is suspect.
	 * <p>
	 * The {@link ChangeReceiver} is poked to reconnect unless it has already been
	 * disconnected by someone else, or it will hear about the failure from the change
	 * stream. A format-changing refurbish is the latter: it is itself a database change,
	 * so the receiver sees it and reconnects when it processes that event, and an
	 * interrupt would only risk aborting that reconnect.
	 * <p>
	 * If {@link #drivers} no longer contains the {@code currentDriver} the caller expected,
	 * nothing happens: the current FormatDriver has already been disconnected, or the
	 * driver has recovered and published a new one. Either way, the failure in question is
	 * being dealt with by the caller, so there's nothing more for this method to do.
	 *
	 * @param currentDriver the driver the caller believes to be the current
	 * {@link #drivers}; if it is not, this method does nothing
	 */
	void setDisconnectedDriver(Throwable reason, FormatDriver<R> currentDriver) {
		LOGGER.debug("setDisconnectedDriver({}) (previously {})", reason.getClass().getSimpleName(), currentFormatDriver().getClass().getSimpleName());
		FormatDriver<R> oldDriver;
		try {
			driversLock.lock();
			Drivers<R> oldDrivers = drivers;
			oldDriver = oldDrivers.formatDriver();
			if (oldDriver != currentDriver) {
				// The current FormatDriver has already been disconnected from us (or the driver
				// has recovered and published a new one). Either way, the caller handles its own
				// failure, so there's nothing to do here.
				LOGGER.debug("Not disconnecting: formatDriver has been replaced");
				return;
			}
			oldDriver.close();
			FormatDriver<R> disconnectedDriver = new DisconnectedDriver<>(reason);
			drivers = newDrivers(disconnectedDriver, Optional.empty(), new CursorStart.Now());
		} finally {
			driversLock.unlock();
		}

		if (!(oldDriver instanceof DisconnectedDriver<?>)) {
			if (reason instanceof FormatChangedDuringUpdateException) {
				// The change stream is already delivering the refurbish, so interrupting
				// the receiver here could abort the reconnect that event is prompting.
				LOGGER.debug("Not interrupting receiver: the change stream is already delivering the refurbish");
			} else {
				// The receiver is what reconnects us. Poke it to make sure it knows things
				// have gone south, and we need to try to reconnect.
				receiver.interrupt();
			}
		}
	}

	/**
	 * Sets {@link #drivers} and also signals any threads waiting on {@link #driversChanged}
	 * to retry their operation.
	 * <p>
	 * The new driver's barrier has no frontier until the caller reports its
	 * initial state's frontier with {@link FormatDriver#markLoaded}, so a
	 * flush that retries against the new driver waits for that.
	 *
	 * @param loadTime the time of the state the new driver represents: the
	 * snapshot it was loaded from, or the commit that initialized it
	 */
	void publishFormatDriver(FormatDriver<R> newFormatDriver, BsonTimestamp loadTime) {
		LOGGER.debug("publishFormatDriver({}) (was {})", newFormatDriver.getClass().getSimpleName(), currentFormatDriver().getClass().getSimpleName());
		try {
			driversLock.lock();
			currentFormatDriver().close();
			drivers = newDrivers(newFormatDriver, Optional.of(loadTime), new CursorStart.AtTime(loadTime));
			LOGGER.debug("Signaling");
			driversChanged.signalAll();
		} finally {
			driversLock.unlock();
		}
	}

	private interface RetryableOperation<X extends Exception, Y extends Exception> {
		void run() throws X,Y;

		static <X extends Exception, Y extends Exception> RetryableOperation<X,Y> of(RetryableOperation<X,Y> operation) {
			return operation;
		}
	}

	private static final int MAX_UPDATE_ATTEMPTS = 2;

	public static final BsonString MANIFEST_ID = new BsonString("!Manifest");
	private static final Exception FAILURE_TO_COMPUTE_INITIAL_STATE = new IllegalStateException("Failure to compute initial state");
	private static final Logger LOGGER = LoggerFactory.getLogger(MainDriver.class);
	private static final Logger UNINITIALIZED_COLLECTION_LOGGER = LoggerFactory.getLogger(UNINITIALIZED_COLLECTION_LOGGER_NAME);
}
