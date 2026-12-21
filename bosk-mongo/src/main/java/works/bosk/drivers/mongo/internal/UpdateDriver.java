package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoOperationTimeoutException;
import com.mongodb.TransactionOptions;
import java.time.Duration;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import works.bosk.BoskDriver;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.StateTreeNode;
import works.bosk.drivers.mongo.exceptions.DisconnectedException;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.exceptions.RetryableUpdateException;

import static com.mongodb.MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static works.bosk.ReferenceUtils.requireNotTaggedUnionCase;
import static works.bosk.ReferenceUtils.requireTagMatchesIfTaggedUnion;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.Done;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.NeedsTransaction;
import static works.bosk.drivers.mongo.internal.AtomicUpdateOperation.Outcome.NothingChanged;
import static works.bosk.drivers.mongo.internal.MongoFailures.WRITE_CONFLICT_CODE;
import static works.bosk.drivers.mongo.internal.TransactionalUpdateOperation.Outcome.ABORT;

/**
 * Executes {@link UpdateOperation} objects produced by a {@link FormatDriver}.
 * <p>
 * This is an internal driver that only handles updates. It owns the session and
 * transaction lifecycle, runs an atomic operation as a retryable write with at
 * most one transactional fallback, and classifies database failures. A failure
 * before any write was dispatched to the MongoDB client cannot have changed the
 * collection: transient failures are re-thrown for {@link MainDriver} to retry,
 * and other failures are re-thrown without disconnecting. Once a write was
 * dispatched, a transient failure becomes a {@link RetryableUpdateException}
 * without a retry, and other failures disconnect and are re-thrown, because
 * the write may have applied.
 * It does not own reconnection, retries, polyfill initialization, or state
 * loading; those remain {@link MainDriver}'s job.
 * <p>
 * Each instance is bound to a single {@link FormatDriver}. When
 * {@link MainDriver} replaces its format driver, it replaces this driver too,
 * so a retry always plans against the current format driver rather than
 * replaying an operation captured from a replaced one.
 * <p>
 * Three rules make this work, and they are why the format check never runs on
 * the success path:
 * <ol><li>
 *     A write changes nothing if the format has changed, because every write
 *     filter requires the epoch.
 * </li><li>
 *     An update that changes nothing says so: an atomic operation reports
 *     {@link AtomicUpdateOperation.Outcome.NothingChanged}, and a transactional
 *     operation returns {@link TransactionalUpdateOperation.Outcome#ABORT}
 *     rather than committing.
 * </li><li>
 *     An update that changes nothing gets a format check, and one that changes
 *     something does not, because the write that matched proves the format was
 *     right.
 * </li></ol>
 */
final class UpdateDriver implements BoskDriver {
	private final FormatDriver<?> formatDriver;
	private final SessionCollection collection;
	private final TransactionOptions transactionOptions;
	private final Consumer<Throwable> onFailure;
	private final Duration retryAfter;

	/**
	 * @param formatDriver the format driver that plans this executor's updates
	 * @param collection the session-bound collection used to reach the database
	 * @param timescaleMS the driver's timescale, used as the transaction timeout
	 * and as the retry hint when write conflicts exhaust that timeout
	 * @param onFailure called when the driver must be disconnected; the
	 * {@link MainDriver} uses this to stop submitting updates until it has
	 * re-established a valid understanding of the database
	 */
	UpdateDriver(FormatDriver<?> formatDriver, SessionCollection collection, long timescaleMS, Consumer<Throwable> onFailure) {
		this.formatDriver = formatDriver;
		this.collection = collection;
		this.transactionOptions = TransactionOptions.builder()
			.timeout(timescaleMS, MILLISECONDS)
			.build();
		this.onFailure = onFailure;
		this.retryAfter = Duration.ofMillis(timescaleMS);
	}

	@Override
	public <T> void submitReplacement(Reference<T> target, T newValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		execute(formatDriver.submitReplacement(target, newValue));
	}

	@Override
	public <T> void submitConditionalReplacement(Reference<T> target, T newValue, Reference<Identifier> precondition, Identifier requiredValue) {
		requireTagMatchesIfTaggedUnion(target, newValue);
		execute(formatDriver.submitConditionalReplacement(target, newValue, precondition, requiredValue));
	}

	@Override
	public <T> void submitConditionalCreation(Reference<T> target, T newValue) {
		execute(formatDriver.submitConditionalCreation(target, newValue));
	}

	@Override
	public <T> void submitDeletion(Reference<T> target) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		execute(formatDriver.submitDeletion(target));
	}

	@Override
	public <T> void submitConditionalDeletion(Reference<T> target, Reference<Identifier> precondition, Identifier requiredValue) {
		requireNotTaggedUnionCase(target);
		requireDeletable(target);
		execute(formatDriver.submitConditionalDeletion(target, precondition, requiredValue));
	}

	/**
	 * Fails unless {@code target} is a reference that the {@link BoskDriver}
	 * contract permits deleting. Callers at the update boundary use this before
	 * planning a database operation, so a format-specific driver never sees an
	 * invalid deletion target.
	 */
	private static void requireDeletable(Reference<?> target) {
		if (!target.isDeletable()) {
			throw new IllegalArgumentException("Object is not deletable: " + target);
		}
	}

	void execute(UpdateOperation operation) {
		switch (operation) {
			case AtomicUpdateOperation atomic -> runAtomic(atomic);
			case TransactionalUpdateOperation transactional -> runTransactional(transactional);
		}
	}

	/**
	 * Runs a single-document retryable write, escalating to a transaction if the
	 * operation says it could not complete atomically.
	 */
	private void runAtomic(AtomicUpdateOperation operation) {
		try (var _ = collection.newSession()) {
			Outcome outcome;
			try {
				outcome = operation.execute(collection);
			} catch (MongoInterruptedException e) {
				throw interruptFailure(e);
			} catch (MongoException e) {
				throw databaseFailure(e);
			}
			// An atomic attempt has no transaction to commit or abort, so a
			// transaction here means the format driver broke the contract and its
			// writes would be silently rolled back when the session closes.
			collection.requireNoTransaction();
			switch (outcome) {
				case Done _ ->
					LOGGER.debug("Update matched a document; no need for a format check");
				case NothingChanged _ -> {
					collection.clearWriteDispatched();
					requireFormatUnchanged();
				}
				case NeedsTransaction n -> {
					collection.clearWriteDispatched();
					runTransactionalInCurrentSession(n.operation());
				}
			}
		} catch (FailedMongoClientSessionException e) {
			throw sessionFailure(e);
		}
	}

	/**
	 * Runs a multi-document update in a transaction owned by MongoDB's client
	 * library, which starts the transaction, retries the body on transient
	 * errors, and commits it.
	 */
	private void runTransactional(TransactionalUpdateOperation operation) {
		try (var _ = collection.newSession()) {
			runTransactionalInCurrentSession(operation);
		} catch (FailedMongoClientSessionException e) {
			throw sessionFailure(e);
		}
	}

	private void runTransactionalInCurrentSession(TransactionalUpdateOperation operation) {
		try {
			collection.withTransaction(transactionOptions, () -> {
				if (operation.execute(collection) == ABORT) {
					// The operation changed nothing: either it had nothing to do,
					// or it missed because the format changed. Only the format
					// driver can tell those apart.
					collection.clearWriteDispatched();
					requireFormatUnchanged();
					collection.abortTransaction();
				}
				return null;
			});
		} catch (MongoInterruptedException e) {
			throw interruptFailure(e);
		} catch (MongoException e) {
			throw transactionFailure(e);
		}
	}

	/**
	 * Chooses the exception that an update should throw for a failed
	 * transaction. Write-conflict exhaustion is retryable and leaves the driver
	 * connected; everything else is classified like any other database failure.
	 */
	private RuntimeException transactionFailure(MongoException e) {
		if (isWriteConflict(e)) {
			// The transaction kept losing to other writers. That's contention,
			// not a database-health problem, so leave the driver connected and
			// let the caller retry later.
			LOGGER.warn("Exhausted transaction conflict retries after {} ms", retryAfter.toMillis(), e);
			return new RetryableUpdateException(
				"Unable to complete update after transaction conflict retries",
				retryAfter, e);
		} else {
			return databaseFailure(e);
		}
	}

	/**
	 * Chooses the exception an update should throw for a database failure.
	 * <p>
	 * A failure before any write was dispatched to the MongoDB client cannot
	 * have changed the collection, so it is rethrown without disconnecting: a
	 * transient failure is retried by {@link MainDriver} against the same driver,
	 * and any other failure goes to the caller as it is.
	 * <p>
	 * Once a write was dispatched, its outcome may be unknown, so it must not
	 * be replayed against a new retryable-write identity. A transient failure
	 * becomes a {@link RetryableUpdateException} and leaves the driver
	 * connected; any other failure disconnects and is rethrown.
	 */
	private RuntimeException databaseFailure(MongoException e) {
		if (collection.writeWasDispatched()) {
			if (MongoFailures.isTransient(e)) {
				LOGGER.debug("Transient database failure after a write was dispatched; not retrying", e);
				return new RetryableUpdateException(
					"Transient database failure after the update may have been applied",
					retryAfter, e);
			} else {
				LOGGER.debug("MongoException after a write was dispatched; disconnecting", e);
				onFailure.accept(e);
				return e;
			}
		} else {
			LOGGER.debug("Database failure before a write was dispatched; leaving the driver connected", e);
			return e;
		}
	}

	/**
	 * Chooses the exception an update should throw when a MongoDB session could
	 * not be created. Starting a session does not write to the collection, so a
	 * failure is classified by its cause: an interrupt or transient database
	 * failure leaves the driver connected, as does a request error, while a
	 * failure of the client itself still disconnects.
	 */
	private RuntimeException sessionFailure(FailedMongoClientSessionException e) {
		Throwable cause = e.getCause();
		if (cause instanceof MongoInterruptedException interrupt) {
			return interruptFailure(interrupt);
		} else if (cause instanceof MongoException mongoException) {
			return databaseFailure(mongoException);
		} else {
			LOGGER.debug("Unable to start a MongoDB session; disconnecting", e);
			return disconnect(e);
		}
	}

	/**
	 * Handles an interrupt during an update. The MongoDB client sets the
	 * interrupt flag before throwing, so clear it first. If no write was
	 * dispatched, the operation can be retried safely; otherwise its outcome is
	 * unknown and the interrupt must not cause a replay.
	 */
	private RuntimeException interruptFailure(MongoInterruptedException e) {
		Thread.interrupted();
		if (collection.writeWasDispatched()) {
			return new RetryableUpdateException(
				"Update was interrupted after a write may have been applied",
				retryAfter, e);
		} else {
			return e;
		}
	}

	/**
	 * Whether {@code e} is the client library giving up on a transaction because
	 * it kept losing write conflicts to other writers.
	 * <p>
	 * The client library's {@code withTransaction} puts the
	 * transient-transaction-error label on connectivity failures as well as on
	 * write conflicts, but a connectivity failure means the change receiver is
	 * probably broken and must still take the disconnect path. Only a genuine
	 * write conflict is safe to report as a retryable update.
	 * <p>
	 * The library may also wrap the last write conflict in a timeout exception
	 * when the transaction budget expires, which lacks the label, so accept that
	 * form as well.
	 */
	private static boolean isWriteConflict(MongoException e) {
		if (e.hasErrorLabel(TRANSIENT_TRANSACTION_ERROR_LABEL) || e instanceof MongoOperationTimeoutException) {
			for (Throwable t = e; t != null; t = t.getCause()) {
				if (t instanceof MongoException m && m.getCode() == WRITE_CONFLICT_CODE) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Asks the format driver whether the update missed because the format
	 * changed, turning a positive answer into the disconnect that makes the
	 * caller retry against the new format.
	 */
	private void requireFormatUnchanged() {
		try {
			formatDriver.requireFormatUnchanged();
		} catch (FormatChangedDuringUpdateException e) {
			throw disconnect(e);
		}
	}

	private DisconnectedException disconnect(Throwable reason) {
		onFailure.accept(reason);
		return new DisconnectedException(reason);
	}

	@Override
	public <RR extends StateTreeNode> RR initialState() throws InvalidTypeException {
		throw new UnsupportedOperationException("UpdateDriver only handles updates");
	}

	@Override
	public void flush() {
		throw new UnsupportedOperationException("UpdateDriver only handles updates");
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(UpdateDriver.class);
}
