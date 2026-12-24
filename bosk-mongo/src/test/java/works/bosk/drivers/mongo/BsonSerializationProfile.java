package works.bosk.drivers.mongo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import jdk.jfr.Recording;
import org.bson.BsonBinaryReader;
import org.bson.BsonBinaryWriter;
import org.bson.BsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.EncoderContext;
import org.bson.io.BasicOutputBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import works.bosk.Bosk;
import works.bosk.BoskConfig;
import works.bosk.Catalog;
import works.bosk.CatalogReference;
import works.bosk.Identifier;
import works.bosk.Reference;
import works.bosk.drivers.mongo.internal.BsonFormatter;
import works.bosk.exceptions.InvalidTypeException;
import works.bosk.testing.drivers.state.TestEntity;

/**
 * A standalone profile harness for the BSON state-tree serializer.
 *
 * <p>Builds a large in-memory state tree once, serializes it to BSON once, and then
 * repeatedly measures the individual encode/decode steps. This isolates the
 * state-tree serializer from MongoDB and from the Pando scatter/gather layer,
 * so a JFR recording of the measurement phase shows where the serializer itself
 * spends its time.
 *
 * <p>Run with {@code --profileOp=<op> --profile=<file>} to record the measurement
 * phase of one operation. See {@link #usage()} for the options.
 *
 * <p>The {@link #profile()} test runs the default suite when {@code BSON_PROFILE}
 * is set, so the harness stays part of the build's test sources without making
 * ordinary test runs pay for a benchmark.
 */
public final class BsonSerializationProfile {
	private static volatile Object sink;

	public static void main(String[] args) throws IOException, InvalidTypeException {
		int entities = intArg(args, "--entities", 100_000);
		int valueBytes = intArg(args, "--valueBytes", 16);
		int warmupMs = intArg(args, "--warmupMs", 5_000);
		int measureMs = intArg(args, "--measureMs", 10_000);
		String opsArg = stringArg(args, "--ops", "buildRoot,encodeDocument,decodeDocument,encodeWire,decodeWire");
		String profileOp = stringArg(args, "--profileOp", null);
		String profilePath = stringArg(args, "--profile", null);
		String label = stringArg(args, "--label", "profile");

		System.out.printf("# %s: %d entities, %d-byte values%n", label, entities, valueBytes);
		System.out.flush();

		long buildStart = System.nanoTime();
		Bosk<TestEntity> bosk = buildBosk(entities, valueBytes);
		Reference<TestEntity> rootRef = bosk.rootReference();
		TestEntity root;
		try (var _ = bosk.readSession()) {
			root = rootRef.value();
		}
		System.out.printf("# built state tree in %d ms%n", (System.nanoTime() - buildStart) / 1_000_000);
		System.out.flush();

		BsonSerializer serializer = new BsonSerializer();
		BsonFormatter formatter = new BsonFormatter(bosk, serializer);

		long encodeStart = System.nanoTime();
		BsonDocument document = (BsonDocument) formatter.object2bsonValue(root, rootRef.targetType());
		System.out.printf("# encoded state to BSON in %d ms (%d BSON bytes)%n",
			(System.nanoTime() - encodeStart) / 1_000_000, documentSize(document));
		System.out.flush();

		byte[] wire = toWire(document);
		System.out.printf("# serialized BSON to %d wire bytes%n", wire.length);
		System.out.flush();

		List<Op> allOps = List.of(
			new Op("buildRoot", () -> buildRoot(bosk, entities, valueBytes)),
			new Op("encodeDocument", () -> formatter.object2bsonValue(root, rootRef.targetType())),
			new Op("decodeDocument", () -> formatter.bsonValue2object(document, rootRef)),
			new Op("encodeWire", () -> toWire((BsonDocument) formatter.object2bsonValue(root, rootRef.targetType()))),
			new Op("decodeWire", () -> {
				BsonDocument decoded = fromWire(wire);
				return formatter.bsonValue2object(decoded, rootRef);
			})
		);

		for (String name : opsArg.split(",")) {
			Op op = allOps.stream().filter(o -> o.name.equals(name.trim())).findFirst()
				.orElseThrow(() -> new IllegalArgumentException("Unknown op \"" + name + "\". " + usage()));
			warmup(op, warmupMs);
			Recording recording = null;
			if (op.name.equals(profileOp)) {
				recording = startRecording();
			}
			Result result = measure(op, measureMs);
			if (recording != null) {
				recording.stop();
				recording.dump(java.nio.file.Path.of(profilePath));
				recording.close();
				System.out.printf("# profile of %s written to %s%n", op.name, java.nio.file.Path.of(profilePath).toAbsolutePath());
			}
			System.out.printf("RESULT op=%-16s iterations=%-6d nsPerOp=%-14.0f opsPerSec=%.4f%n",
				op.name, result.iterations, result.nsPerOp(), result.opsPerSec());
			System.out.flush();
		}
	}

	@Test
	@EnabledIfEnvironmentVariable(named = "BSON_PROFILE", matches = ".+")
	void profile() throws IOException, InvalidTypeException {
		main(new String[0]);
	}

	private static Bosk<TestEntity> buildBosk(int entities, int valueBytes) {
		return new Bosk<>("bson-profile", TestEntity.class, bosk -> buildRoot(bosk, entities, valueBytes), BoskConfig.simple());
	}

	private static TestEntity buildRoot(Bosk<TestEntity> bosk, int entities, int valueBytes) throws InvalidTypeException {
		CatalogReference<TestEntity> catalogRef = bosk.rootReference().thenCatalog(TestEntity.class, TestEntity.Fields.catalog);
		Catalog<TestEntity> catalog = Catalog.of(IntStream.range(0, entities)
			.mapToObj(i -> TestEntity.empty(Identifier.from("entity" + i), catalogRef)
				.withString(padded("init-" + i, valueBytes))));
		return TestEntity.empty(Identifier.from("root"), catalogRef).withCatalog(catalog);
	}

	private static String padded(String value, int length) {
		if (value.length() >= length) {
			return value.substring(0, length);
		} else {
			return value + "x".repeat(length - value.length());
		}
	}

	private static void warmup(Op op, int millis) throws IOException, InvalidTypeException {
		long deadline = System.nanoTime() + millis * 1_000_000L;
		long iterations = 0;
		while (System.nanoTime() < deadline) {
			sink = op.run.get();
			iterations++;
		}
		System.out.printf("# warmup %-16s %d iterations%n", op.name, iterations);
		System.out.flush();
	}

	private static Result measure(Op op, int millis) throws IOException, InvalidTypeException {
		long deadline = System.nanoTime() + millis * 1_000_000L;
		long iterations = 0;
		long start = System.nanoTime();
		while (System.nanoTime() < deadline) {
			sink = op.run.get();
			iterations++;
		}
		long elapsed = System.nanoTime() - start;
		return new Result(iterations, elapsed);
	}

	private static Recording startRecording() {
		Recording recording = new Recording();
		recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(1));
		recording.enable("jdk.ObjectAllocationSample").withStackTrace();
		recording.enable("jdk.GarbageCollection");
		recording.start();
		return recording;
	}

	private static long documentSize(BsonDocument document) {
		return toWire(document).length;
	}

	private static byte[] toWire(BsonDocument document) {
		BasicOutputBuffer buffer = new BasicOutputBuffer();
		try (BsonBinaryWriter writer = new BsonBinaryWriter(buffer)) {
			new BsonDocumentCodec().encode(writer, document, EncoderContext.builder().build());
		}
		return buffer.toByteArray();
	}

	private static BsonDocument fromWire(byte[] wire) {
		return new BsonDocumentCodec().decode(
			new BsonBinaryReader(ByteBuffer.wrap(wire)),
			DecoderContext.builder().build());
	}

	private static String usage() {
		return """
			Options:
			--entities=N       number of catalog entries (default 100000)
			--valueBytes=N     length of each entity's string field (default 16)
			--warmupMs=N       warmup duration per operation (default 5000)
			--measureMs=N      measurement duration per operation (default 10000)
			--ops=a,b,c        operations to run (default buildRoot,encodeDocument,decodeDocument,encodeWire,decodeWire)
			--profileOp=op     operation whose measurement phase should be recorded
			--profile=path     JFR output path
			--label=text       prefix for the first output line
			""";
	}

	private record Op(String name, ThrowingSupplier<Object> run) {}

	private record Result(long iterations, long elapsedNanos) {
		double nsPerOp() {
			return (double) elapsedNanos / iterations;
		}

		double opsPerSec() {
			return iterations * 1e9 / elapsedNanos;
		}
	}

	@FunctionalInterface
	private interface ThrowingSupplier<T> {
		T get() throws IOException, InvalidTypeException;
	}

	private static String stringArg(String[] args, String name, String dflt) {
		for (String a : args) {
			if (a.startsWith(name + "=")) {
				return a.substring(name.length() + 1);
			}
		}
		return dflt;
	}

	private static int intArg(String[] args, String name, int dflt) {
		String value = stringArg(args, name, null);
		return value == null ? dflt : Integer.parseInt(value);
	}
}
