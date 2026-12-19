package works.bosk.drivers.mongo.internal;

import com.mongodb.MongoClientSettings;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.ConnectionCheckOutFailedEvent;
import com.mongodb.event.ConnectionCheckOutStartedEvent;
import com.mongodb.event.ConnectionCheckedOutEvent;
import com.mongodb.event.ConnectionClosedEvent;
import com.mongodb.event.ConnectionCreatedEvent;
import com.mongodb.event.ConnectionPoolListener;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.Network;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.DockerImageName;

import static java.util.Collections.singletonList;
import static org.testcontainers.containers.wait.strategy.Wait.forLogMessage;

/**
 * An interface to the dockerized single-node MongoDB replica set, suitable for
 * use by a test class.
 *
 * <p>
 * Use {@link DisruptsMongoProxy} to make sure that
 * the network outage tests don't run at the same time as other tests that use the proxy.
 *
 * <p>
 * All instances use the same MongoDB container, so
 * different tests should use different database names.
 * All instances use the same proxy, so network outage tests
 * will disrupt other outage tests running in parallel.
 *
 */
public class SingleNodeMongoService implements Closeable, MongoTestService {
	// We do logging in some static initializers, so this needs to be initialized first
	private static final Logger LOGGER = LoggerFactory.getLogger(SingleNodeMongoService.class);

	private final MongoClient mongoClient = MongoClients.create(normalClientSettings);

	// We need this in static initializers too
	private static final ConnectionPoolListener CONNECTION_POOL_LOGGER = new ConnectionPoolListener() {
		@Override
		public void connectionCheckOutStarted(ConnectionCheckOutStartedEvent event) {
			LOGGER.debug("Pool checkout started: {}", event.getServerId());
		}

		@Override
		public void connectionCheckedOut(ConnectionCheckedOutEvent event) {
			LOGGER.debug("Pool checkout: {}", event.getConnectionId());
		}

		@Override
		public void connectionCheckOutFailed(ConnectionCheckOutFailedEvent event) {
			LOGGER.debug("Pool checkout FAILED: {} reason={}", event.getServerId(), event.getReason());
		}

		@Override
		public void connectionCreated(ConnectionCreatedEvent event) {
			LOGGER.debug("Connection created: {}", event.getConnectionId());
		}

		@Override
		public void connectionClosed(ConnectionClosedEvent event) {
			LOGGER.debug("Connection closed: {} reason={}", event.getConnectionId(), event.getReason());
		}
	};


	// Expensive stuff shared among instances as much as possible, hence static
	private static final Network NETWORK = Network.newNetwork();
	private static final DockerImageName MONGO_IMAGE = MongoTestSupport.newImageFromDockerfile(
		"mongo",
		"src/test/resources/mongo.dockerfile");
	private static final MongoDBContainer MONGO_CONTAINER = mongoContainer();
	private static final MongoClientSettings normalClientSettings = mongoClientSettings(
		new ServerAddress(MONGO_CONTAINER.getHost(), MONGO_CONTAINER.getFirstMappedPort())
	);

	public static final DockerImageName TOXIPROXY_IMAGE = MongoTestSupport.newImageFromDockerfile(
		"shopify/toxiproxy",
		"src/test/resources/toxiproxy.dockerfile");

	private static final ToxiproxyFixture TOXIPROXY = startToxiproxy();
	private static final ToxiproxyContainer TOXIPROXY_CONTAINER = TOXIPROXY.container();
	private static final Proxy MONGO_PROXY = TOXIPROXY.mongoProxy();
	private static final int PROXY_PORT = 8666;
	private static final String PARTITION_UPSTREAM_TOXIC = "partitionUpstream";
	private static final String PARTITION_DOWNSTREAM_TOXIC = "partitionDownstream";
	private static final ServerAddress DISRUPTABLE_SERVER_ADDRESS = new ServerAddress(TOXIPROXY_CONTAINER.getHost(), TOXIPROXY_CONTAINER.getMappedPort(PROXY_PORT));
	private static final int TCP_CONNECTION_TIMEOUT_MS = 1000;
	private static final MongoClientSettings disruptableClientSettings = mongoClientSettings(DISRUPTABLE_SERVER_ADDRESS);

	/**
	 * The way in which a test disrupts the database connection.
	 * Each mode is implemented with a Toxiproxy feature: {@link #CLOSE} takes the
	 * proxy down ({@code enabled=false}), and {@link #PARTITION} applies a
	 * {@code timeout} toxic with a timeout of 0.
	 */
	public enum FailureMode {
		/**
		 * Closes the open connections, as when the server restarts or a load balancer resets them.
		 */
		CLOSE,
		/**
		 * Drops all packets in both directions without closing the connections,
		 * as in a network partition.
		 */
		PARTITION,
	}

	/**
	 * Disrupts the database connection in the given way.
	 */
	public void disruptConnection(FailureMode mode) {
		switch (mode) {
			case CLOSE -> {
				try {
					MONGO_PROXY.disable();
				} catch (IOException e) {
					throw new IllegalStateException("Failed to close the database connection", e);
				}
			}
			case PARTITION -> {
				try {
					MONGO_PROXY.toxics().timeout(PARTITION_UPSTREAM_TOXIC, ToxicDirection.UPSTREAM, 0);
					MONGO_PROXY.toxics().timeout(PARTITION_DOWNSTREAM_TOXIC, ToxicDirection.DOWNSTREAM, 0);
				} catch (IOException e) {
					throw new IllegalStateException("Failed to partition the database connection", e);
				}
			}
		}
	}

	/**
	 * Restores the database connection after {@link #disruptConnection(FailureMode)}.
	 */
	public void restoreConnection(FailureMode mode) {
		switch (mode) {
			case CLOSE -> {
				try {
					MONGO_PROXY.enable();
					awaitTcpConnection();
				} catch (IOException e) {
					throw new IllegalStateException("Failed to restore the database connection", e);
				}
			}
			case PARTITION -> {
				try {
					removeToxic(PARTITION_UPSTREAM_TOXIC);
					removeToxic(PARTITION_DOWNSTREAM_TOXIC);
				} catch (IOException e) {
					throw new IllegalStateException("Failed to heal the database partition", e);
				}
			}
		}
	}

	/**
	 * Removes the named toxic if it is present.
	 * Removing a {@code timeout} toxic also closes the connection it was applied to,
	 * so the client notices that the disruption is over.
	 */
	private static void removeToxic(String name) throws IOException {
		for (Toxic toxic : MONGO_PROXY.toxics().getAll()) {
			if (toxic.getName().equals(name)) {
				toxic.remove();
			}
		}
	}

	void awaitTcpConnection() throws IOException {
		try (Socket socket = new Socket()) {
			socket.connect(
				new InetSocketAddress(DISRUPTABLE_SERVER_ADDRESS.getHost(), DISRUPTABLE_SERVER_ADDRESS.getPort()),
				TCP_CONNECTION_TIMEOUT_MS
			);
		}
	}

	public MongoClientSettings clientSettings(TestInfo testInfo) {
		MongoClientSettings base = testInfo.getTags().contains(DisruptsMongoProxy.TAG) ? disruptableClientSettings : normalClientSettings;
		return MongoClientSettings.builder(base)
			.applicationName(MongoTestSupport.clientApplicationName(testInfo))
			.build();
	}

	@Override
	public void assertNoOpenTransactions(String applicationName) throws InterruptedException {
		MongoTestSupport.assertNoOpenTransactions(mongoClient, applicationName);
	}

	public MongoClient client() {
		return mongoClient;
	}

	@Override
	public void close() {
		mongoClient.close();
	}

	private static MongoDBContainer mongoContainer() {
		MongoDBContainer container = newPlainMongoContainer()
			.withTmpFs(Map.of("/data/db", "rw"))
			.withNetwork(NETWORK)
			.withReplicaSet();
		container.start();
		return container;
	}

	/**
	 * @return just the {@link MongoDBContainer} with no options, and not yet started
	 */
	static MongoDBContainer newPlainMongoContainer() {
		return new MongoDBContainer(MONGO_IMAGE);
	}

	private static ToxiproxyFixture startToxiproxy() {
		// Recreating the container recreates its host port binding, which usually
		// repairs a stuck Docker Desktop userland proxy.
		IllegalStateException lastFailure = null;
		for (int attempt = 1; attempt <= TOXIPROXY_START_ATTEMPTS; attempt++) {
			ToxiproxyContainer container = toxiproxyContainer();
			try {
				ToxiproxyClient client = createToxiproxyClient(container);
				Proxy proxy = createMongoProxy(client, container);
				return new ToxiproxyFixture(container, proxy);
			} catch (IllegalStateException e) {
				lastFailure = e;
				try {
					container.stop();
				} catch (RuntimeException stopFailure) {
					e.addSuppressed(stopFailure);
				}
				if (attempt < TOXIPROXY_START_ATTEMPTS) {
					LOGGER.warn("Toxiproxy control API did not respond; restarting its container", e);
				}
			}
		}
		throw lastFailure;
	}

	private static ToxiproxyContainer toxiproxyContainer() {
		// Wait for the server's log line rather than the mapped host port, which
		// can stall in Docker Desktop while the container is already healthy.
		ToxiproxyContainer result = new ToxiproxyContainer(TOXIPROXY_IMAGE)
			.withNetwork(NETWORK)
			.waitingFor(forLogMessage(".*Starting Toxiproxy HTTP server.*", 1));
		result.start();
		return result;
	}

	private static ToxiproxyClient createToxiproxyClient(ToxiproxyContainer container) {
		return new ToxiproxyClient(
			container.getHost(),
			container.getControlPort()
		);
	}

	private static Proxy createMongoProxy(ToxiproxyClient client, ToxiproxyContainer container) {
		IOException lastFailure = null;
		for (int attempt = 1; attempt <= TOXIPROXY_CONTROL_ATTEMPTS; attempt++) {
			try {
				return client.createProxy(
					"mongo",
					"0.0.0.0:" + PROXY_PORT,
					MONGO_CONTAINER.getNetworkAliases().getFirst() + ":27017"
				);
			} catch (IOException e) {
				lastFailure = e;
				if (attempt < TOXIPROXY_CONTROL_ATTEMPTS) {
					sleepBeforeToxiproxyRetry();
				}
			}
		}
		throw new IllegalStateException(
			"Toxiproxy control API at " + container.getHost() + ":" + container.getControlPort()
				+ " did not accept the Mongo proxy after " + TOXIPROXY_CONTROL_ATTEMPTS + " attempts",
			lastFailure);
	}

	private static void sleepBeforeToxiproxyRetry() {
		try {
			Thread.sleep(TOXIPROXY_CONTROL_RETRY_DELAY_MS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while retrying the Toxiproxy control API", e);
		}
	}

	private record ToxiproxyFixture(ToxiproxyContainer container, Proxy mongoProxy) {}

	@NonNull
	static MongoClientSettings mongoClientSettings(ServerAddress serverAddress) {
		LOGGER.info("MongoDB: {}", serverAddress);
		return MongoClientSettings.builder()
			.applyToClusterSettings(builder ->
				builder.hosts(singletonList(serverAddress))
			)
			.applyToConnectionPoolSettings(builder ->
				builder.addConnectionPoolListener(CONNECTION_POOL_LOGGER))
			.build();
	}

	private static final int TOXIPROXY_CONTROL_ATTEMPTS = 10;
	private static final long TOXIPROXY_CONTROL_RETRY_DELAY_MS = 100;
	private static final int TOXIPROXY_START_ATTEMPTS = 2;
}
