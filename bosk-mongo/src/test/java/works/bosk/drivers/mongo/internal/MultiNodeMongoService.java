package works.bosk.drivers.mongo.internal;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.ClusterConnectionMode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * A three-member MongoDB replica set for tests that need more than one node.
 * <p>
 * Two members are ordinary voting members, so a primary can step down and be
 * replaced. The third is a delayed replica: {@code secondaryDelaySecs = 5},
 * priority 0, and hidden, which is how MongoDB requires a delayed member to be
 * configured. A hidden member is omitted from {@code hello}, so no replica-set
 * client can select one; a test that wants it must connect directly. It still
 * votes.
 * <p>
 * All three {@code mongod} processes run in one container, each on its own
 * port, and every member advertises {@code 127.0.0.1:<port>}. The test picks
 * ports that are free on the host, and the container publishes each one on the
 * identical host port, so the members and the test JVM resolve the advertised
 * addresses to the same processes and the driver's server discovery works from
 * both sides. Picking the ports rather than fixing them lets concurrent test
 * runs, and a previous run's container that has not been reaped yet, coexist.
 * <p>
 * The deployment is shared by every multi-node test in the JVM, so tests that
 * change which member is primary take the {@link MultiNodeMongo} resource
 * lock.
 */
class MultiNodeMongoService implements MongoTestService {
	/**
	 * The index of the delayed replica. A replica-set client cannot select it;
	 * see the class javadoc.
	 */
	static final int DELAYED_MEMBER = 2;
	static final int DELAY_SECONDS = 5;

	/**
	 * Names the replica set. Not a real cluster topology; just the id the
	 * members agree on.
	 */
	static final String REPLICA_SET_NAME = "rs0";

	/**
	 * The tag the {@code member} variable of a read preference can select.
	 */
	static final String MEMBER_TAG = "member";

	private final MongoClient mongoClient = MongoClients.create(baseSettings());

	MultiNodeMongoService() {
		LOGGER.debug("Using multi-node MongoDB at {}", memberAddresses());
	}

	static MultiNodeMongoService shared() {
		return Shared.INSTANCE;
	}

	@Override
	public MongoClientSettings clientSettings(TestInfo testInfo) {
		return MongoClientSettings.builder(baseSettings())
			.applicationName(SingleNodeMongoService.clientApplicationName(testInfo))
			.build();
	}

	@Override
	public MongoClient client() {
		return mongoClient;
	}

	@Override
	public void assertNoOpenTransactions(String applicationName) throws InterruptedException {
		for (int member = 0; member < MEMBER_COUNT; member++) {
			try (MongoClient client = MongoClients.create(memberSettings(member))) {
				SingleNodeMongoService.assertNoOpenTransactions(client, applicationName);
			}
		}
	}

	/**
	 * The members of the replica set, in index order.
	 */
	List<ServerAddress> memberAddresses() {
		return MEMBER_ADDRESSES;
	}

	ServerAddress memberAddress(int member) {
		return MEMBER_ADDRESSES.get(member);
	}

	/**
	 * A member a read preference can select as a secondary: neither the current
	 * primary nor the hidden delayed replica.
	 */
	int secondaryMember() {
		return indexOf(otherElectableMember(requirePrimary()));
	}

	/**
	 * The member currently accepting writes, or null if there is no primary at
	 * the moment.
	 */
	ServerAddress primaryAddress() {
		for (int member = 0; member < MEMBER_COUNT; member++) {
			try (MongoClient client = MongoClients.create(memberSettings(member))) {
				Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
				if (Boolean.TRUE.equals(hello.getBoolean("isWritablePrimary"))) {
					return memberAddress(member);
				}
			} catch (MongoException e) {
				LOGGER.trace("Member {} did not answer hello", memberAddress(member), e);
			}
		}
		return null;
	}

	/**
	 * Waits until the set has elected a primary.
	 */
	void awaitPrimary() {
		long deadline = System.nanoTime() + SECONDS.toNanos(60);
		while (primaryAddress() == null) {
			if (System.nanoTime() - deadline >= 0) {
				throw new IllegalStateException("Replica set did not elect a primary; members: " + MEMBER_ADDRESSES);
			}
			sleepBriefly();
		}
	}

	/**
	 * Makes the current primary step down, which forces an election among the
	 * surviving voting members.
	 * Returns once the successor has been elected primary.
	 *
	 * @param seconds how long the stepped-down member refuses to seek election
	 */
	void stepDown(int seconds) {
		ServerAddress primary = requirePrimary();
		ServerAddress successor = otherElectableMember(primary);
		LOGGER.debug("Stepping down {} and electing {}", primary, successor);
		try (MongoClient client = MongoClients.create(memberSettings(indexOf(primary)))) {
			client.getDatabase("admin").runCommand(
				new Document("replSetStepDown", seconds).append("force", true));
		} catch (MongoException e) {
			// The server closes connections as it steps down, so the command
			// usually reports a network error even though it took effect.
			LOGGER.debug("Step-down of {} ended with {}", primary, e.toString());
		}
		// The successor can refuse an election while it catches up with the
		// stepped-down member, so keep prompting it until it becomes primary.
		long deadline = System.nanoTime() + SECONDS.toNanos(ELECTION_TIMEOUT_SECONDS);
		while (!successor.equals(primaryAddress())) {
			if (System.nanoTime() - deadline >= 0) {
				throw new IllegalStateException("Replica set did not elect " + successor + " after stepping down " + primary);
			}
			forceElection(successor);
			sleepBriefly();
		}
	}

	/**
	 * Makes the member call for an election now, so tests don't depend on the
	 * server's election timeout. The member must be electable.
	 */
	private void forceElection(ServerAddress member) {
		LOGGER.debug("Forcing an election on {}", member);
		try (MongoClient client = MongoClients.create(memberSettings(indexOf(member)))) {
			client.getDatabase("admin").runCommand(
				new Document("replSetStepUp", 1).append("force", true));
		} catch (MongoException e) {
			LOGGER.debug("Step-up of {} ended with {}", member, e.toString());
		}
	}

	private ServerAddress otherElectableMember(ServerAddress primary) {
		for (int member = 0; member < MEMBER_COUNT; member++) {
			if (member != DELAYED_MEMBER && !memberAddress(member).equals(primary)) {
				return memberAddress(member);
			}
		}
		throw new IllegalStateException("No other electable member; primary is " + primary);
	}

	/**
	 * The tag that selects a member through a read preference.
	 */
	static Document tagOf(int member) {
		return new Document(MEMBER_TAG, String.valueOf(member));
	}

	private ServerAddress requirePrimary() {
		ServerAddress primary = primaryAddress();
		if (primary == null) {
			throw new IllegalStateException("Replica set has no primary; members: " + MEMBER_ADDRESSES);
		} else {
			return primary;
		}
	}

	private static int indexOf(ServerAddress address) {
		return MEMBER_ADDRESSES.indexOf(address);
	}

	private static List<ServerAddress> addresses() {
		List<ServerAddress> result = new ArrayList<>();
		for (int member = 0; member < MEMBER_COUNT; member++) {
			result.add(new ServerAddress("127.0.0.1", MEMBER_PORTS[member]));
		}
		return List.copyOf(result);
	}

	/**
	 * Ports that are free on the host right now. The container will listen on
	 * these same ports, so the advertised addresses work from both sides.
	 */
	private static int[] freePorts(int count) {
		List<ServerSocket> reserved = new ArrayList<>();
		try {
			List<Integer> ports = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				ServerSocket socket = new ServerSocket(0);
				reserved.add(socket);
				ports.add(socket.getLocalPort());
			}
			return ports.stream().mapToInt(Integer::intValue).toArray();
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to reserve ports for the multi-node replica set", e);
		} finally {
			for (ServerSocket socket : reserved) {
				try {
					socket.close();
				} catch (IOException e) {
					LOGGER.warn("Failed to release a reserved port", e);
				}
			}
		}
	}

	private static MongoClientSettings baseSettings() {
		return MongoClientSettings.builder()
			.applyToClusterSettings(builder -> builder
				.hosts(MEMBER_ADDRESSES)
				.requiredReplicaSetName(REPLICA_SET_NAME))
			.build();
	}

	/**
	 * Settings that connect straight to one member, bypassing discovery, for
	 * commands that must reach a particular node.
	 */
	private static MongoClientSettings memberSettings(int member) {
		return MongoClientSettings.builder()
			.applyToClusterSettings(builder -> builder
				.hosts(List.of(MEMBER_ADDRESSES.get(member)))
				.mode(ClusterConnectionMode.SINGLE))
			.build();
	}

	private static GenericContainer<?> startContainer() {
		GenericContainer<?> container = new GenericContainer<>(MONGO_IMAGE)
			.withEnv("MEMBER_PORTS", String.join(",", Arrays.stream(MEMBER_PORTS).mapToObj(String::valueOf).toList()))
			.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
				.withPortBindings(portBindings()));
		container.start();
		try {
			awaitMongods();
			initiateReplicaSet();
		} catch (RuntimeException e) {
			LOGGER.error("Multi-node MongoDB failed to start; container logs:\n{}", container.getLogs(), e);
			throw e;
		}
		return container;
	}

	private static List<PortBinding> portBindings() {
		List<PortBinding> result = new ArrayList<>();
		for (int port : MEMBER_PORTS) {
			result.add(new PortBinding(Binding.bindPort(port), ExposedPort.tcp(port)));
		}
		return result;
	}

	private static void awaitMongods() {
		long deadline = System.nanoTime() + SECONDS.toNanos(60);
		for (int member = 0; member < MEMBER_COUNT; member++) {
			while (true) {
				try (MongoClient client = MongoClients.create(memberSettings(member))) {
					client.getDatabase("admin").runCommand(new Document("ping", 1));
					break;
				} catch (MongoException e) {
					if (System.nanoTime() - deadline >= 0) {
						throw new IllegalStateException("MongoDB member " + member + " did not start", e);
					}
					sleepBriefly();
				}
			}
		}
	}

	private static void initiateReplicaSet() {
		try (MongoClient client = MongoClients.create(memberSettings(0))) {
			client.getDatabase("admin").runCommand(new Document("replSetInitiate", replicaSetConfig()));
		}
	}

	private static Document replicaSetConfig() {
		List<Document> members = new ArrayList<>();
		for (int member = 0; member < MEMBER_COUNT; member++) {
			Document description = new Document("_id", member)
				.append("host", MEMBER_ADDRESSES.get(member).toString())
				.append("priority", member == DELAYED_MEMBER ? 0 : 1)
				.append("tags", tagOf(member));
			if (member == DELAYED_MEMBER) {
				description.append("secondaryDelaySecs", DELAY_SECONDS)
					.append("hidden", true);
			}
			members.add(description);
		}
		return new Document("_id", REPLICA_SET_NAME)
			.append("members", members);
	}

	private static void sleepBriefly() {
		try {
			Thread.sleep(SETTLE_TIME_MS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for the multi-node replica set", e);
		}
	}

	private static final class Shared {
		private static final MultiNodeMongoService INSTANCE = new MultiNodeMongoService();
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(MultiNodeMongoService.class);

	private static final int MEMBER_COUNT = 3;
	private static final long SETTLE_TIME_MS = 100;

	/**
	 * How long to keep prompting the successor to call an election.
	 * This is three times MongoDB's default 10-second election timeout, so a
	 * successor that is still catching up has time to become eligible.
	 */
	private static final int ELECTION_TIMEOUT_SECONDS = 30;
	private static final int[] MEMBER_PORTS = freePorts(MEMBER_COUNT);
	private static final List<ServerAddress> MEMBER_ADDRESSES = addresses();
	private static final DockerImageName MONGO_IMAGE =
		SingleNodeMongoService.newImageFromDockerfile("mongo", "src/test/resources/multi-node-mongo.dockerfile");

	static {
		startContainer();
	}
}
