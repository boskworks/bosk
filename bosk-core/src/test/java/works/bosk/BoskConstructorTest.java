package works.bosk;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import works.bosk.Bosk.DefaultStateFunction;
import works.bosk.TypeValidationTest.ArrayField;
import works.bosk.TypeValidationTest.BoxedPrimitives;
import works.bosk.TypeValidationTest.CatalogOfInvalidType;
import works.bosk.TypeValidationTest.SimpleTypes;
import works.bosk.drivers.ForwardingDriver;
import works.bosk.drivers.NoOpDriver;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.libtesting.AbstractBoskTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static works.bosk.TypeValidationTest.SimpleTypes.MyEnum.LEFT;
import static works.bosk.testing.BoskTestUtils.boskName;

/**
 * These tests don't use @{@link org.junit.jupiter.api.BeforeEach}
 * to pre-create a {@link Bosk} because we want to test the constructor itself.
 */
public class BoskConstructorTest {

	@Test
	void basicProperties() {
		String name = boskName();
		Bosk<AbstractBoskTest.TestRoot> bosk = new Bosk<>(
			name,
			AbstractBoskTest.TestRoot.class,
			AbstractBoskTest::initialState,
			BoskConfig.simple()
		);

		assertEquals(name, bosk.name());
		assertNotNull(bosk.instanceID());
		assertEquals(AbstractBoskTest.TestRoot.class, bosk.rootReference().targetClass());
	}

	@Test
	void basicProperties_correctValues() {
		String name = boskName();
		Type rootType = SimpleTypes.class;
		StateTreeNode root = newEntity();

		AtomicReference<BoskDriver> driver = new AtomicReference<>();
		Bosk<StateTreeNode> bosk = new Bosk<>(
			name,
			rootType,
			_ -> root,
			BoskConfig.builder().driverFactory((_, d) -> {
				driver.set(new ForwardingDriver(d));
				return driver.get();
			}).build());

		assertEquals(name, bosk.name());
		assertEquals(rootType, bosk.rootReference().targetType());

		// The driver object and root node should be exactly the same object passed in

		assertSame(driver.get(), bosk.getDriver(ForwardingDriver.class));

		try (var _ = bosk.readSession()) {
			assertSame(root, bosk.rootReference().value());
		}
	}

	/**
	 * Not a thorough test of type validation. Just testing that invalid types are rejected.
	 *
	 * @see TypeValidationTest
	 */
	@Test
	void invalidRootType_throws() {
		assertThrows(IllegalArgumentException.class, ()->
			new Bosk<TypeValidationTest.ArrayField>(
				boskName("Invalid root type"),
				TypeValidationTest.ArrayField.class,
				_ -> new ArrayField(Identifier.from("test"), new String[0]),
				BoskConfig.simple()));
	}

	@Test
	void badDriverInitialRoot_throws() {
		assertInitialRootThrows(NullPointerException.class, () -> null);
		assertInitialRootThrows(IllegalArgumentException.class, () -> { throw new InvalidTypeException("Whoopsie"); });
		assertInitialRootThrows(IllegalArgumentException.class, () -> { throw new IOException("Whoopsie"); });
		assertInitialRootThrows(IllegalArgumentException.class, () -> { throw new InterruptedException("Whoopsie"); });
	}

	@Test
	void badDefaultRootFunction_throws() {
		assertDefaultRootThrows(NullPointerException.class, _ -> null);
		assertDefaultRootThrows(NullPointerException.class, _ -> (StateTreeNode) null);
		assertDefaultRootThrows(ClassCastException.class, _ -> new CatalogOfInvalidType(Identifier.from("whoops"), Catalog.empty()));
		assertDefaultRootThrows(IllegalArgumentException.class, _ -> { throw new InvalidTypeException("Whoopsie"); });
	}

	@Test
	void driverInitialRootThrowsRuntimeException_completesBoskFutureExceptionally() {
		AtomicReference<BoskInfo<SimpleTypes>> boskInfo = new AtomicReference<>();
		RuntimeException failure = new RuntimeException("Whoopsie");
		DriverFactory<SimpleTypes> factory = (info, downstream) -> {
			boskInfo.set(info);
			return new NoOpDriver() {
				@Override
				@SuppressWarnings("unchecked")
				public <RR extends StateTreeNode> RR initialState() {
					throw failure;
				}
			};
		};

		assertThrows(RuntimeException.class, () -> new Bosk<>(
			boskName(),
			SimpleTypes.class,
			_ -> newEntity(),
			BoskConfig.<SimpleTypes>builder().driverFactory(factory).build()));

		assertFutureCompletedExceptionally(boskInfo.get(), failure);
	}

	@Test
	void driverFactoryThrows_completesBoskFutureExceptionally() {
		AtomicReference<BoskInfo<SimpleTypes>> boskInfo = new AtomicReference<>();
		RuntimeException failure = new RuntimeException("Whoopsie");
		DriverFactory<SimpleTypes> factory = (info, downstream) -> {
			boskInfo.set(info);
			throw failure;
		};

		assertThrows(RuntimeException.class, () -> new Bosk<>(
			boskName(),
			SimpleTypes.class,
			_ -> newEntity(),
			BoskConfig.<SimpleTypes>builder().driverFactory(factory).build()));

		assertFutureCompletedExceptionally(boskInfo.get(), failure);
	}

	@Test
	void registrarFactoryThrows_completesBoskFutureExceptionally() {
		AtomicReference<BoskInfo<SimpleTypes>> boskInfo = new AtomicReference<>();
		RuntimeException failure = new RuntimeException("Whoopsie");
		DriverFactory<SimpleTypes> factory = (info, downstream) -> {
			boskInfo.set(info);
			return downstream;
		};
		BoskConfig<SimpleTypes> config = BoskConfig.<SimpleTypes>builder()
			.driverFactory(factory)
			.registrarFactory((info, downstream) -> {
				throw failure;
			})
			.build();

		assertThrows(RuntimeException.class, () -> new Bosk<>(
			boskName(),
			SimpleTypes.class,
			_ -> newEntity(),
			config));

		assertFutureCompletedExceptionally(boskInfo.get(), failure);
	}

	@Test
	void mismatchedRootType_throws() {
		assertThrows(ClassCastException.class, ()->
			new Bosk<Entity>(
				boskName("Mismatched root"),
				BoxedPrimitives.class,
				_ -> newEntity(),
				BoskConfig.simple())
		);
	}

	@Test
	void driverInitialRoot_matches() {
		SimpleTypes root = newEntity();
		Bosk<SimpleTypes> bosk = new Bosk<>(
			boskName(),
			SimpleTypes.class,
			_ -> { throw new AssertionError("Shouldn't be called"); },
			BoskConfig.<SimpleTypes>builder().driverFactory(initialStateDriver(() -> root)).build());
		try (var _ = bosk.readSession()) {
			assertSame(root, bosk.rootReference().value());
		}
	}

	@Test
	void defaultRoot_matches() {
		SimpleTypes root = newEntity();
		Bosk<StateTreeNode> valueBosk = Bosk.simple(boskName(), root);
		try (var _ = valueBosk.readSession()) {
			assertSame(root, valueBosk.rootReference().value());
		}
	}

	//
	//  Helpers
	//

	/**
	 * The "initial root" is the one returned from the driver.
	 */
	private static void assertInitialRootThrows(Class<? extends Throwable> expectedType, InitialStateFunction<SimpleTypes> initialStateFunction) {
		assertThrows(expectedType, () -> new Bosk<>(
			boskName(),
			SimpleTypes.class,
			_ -> newEntity(),
			BoskConfig.<SimpleTypes>builder()
				.driverFactory(initialStateDriver(initialStateFunction))
				.build()
		));
	}

	private static void assertFutureCompletedExceptionally(BoskInfo<SimpleTypes> boskInfo, Throwable failure) {
		CompletableFuture<Bosk<SimpleTypes>> future = boskInfo.boskFuture();
		assertTrue(future.isCompletedExceptionally(), "Failed construction must complete the bosk future exceptionally");
		ExecutionException e = assertThrows(ExecutionException.class, future::get);
		assertSame(failure, e.getCause());
	}

	/**
	 * The "default root" is the one passed to the bosk constructor.
	 */
	private static void assertDefaultRootThrows(Class<? extends Throwable> expectedType, DefaultStateFunction<StateTreeNode> defaultStateFunction) {
		assertThrows(expectedType, () -> new Bosk<>(
			boskName(),
			SimpleTypes.class,
			defaultStateFunction,
			BoskConfig.simple()));
	}

	@NonNull
	private static <R extends StateTreeNode> DriverFactory<R> initialStateDriver(InitialStateFunction<R> initialStateFunction) {
		return (_, _) -> new NoOpDriver() {
			@Override
			@SuppressWarnings("unchecked")
			public <RR extends StateTreeNode> RR initialState() throws InvalidTypeException, IOException, InterruptedException {
				return (RR) initialStateFunction.get();
			}
		};
	}

	interface InitialStateFunction<R extends StateTreeNode> {
		R get() throws InvalidTypeException, IOException, InterruptedException;
	}

	private static SimpleTypes newEntity() {
		return new SimpleTypes(Identifier.unique("test"), "string", LEFT);
	}

}
