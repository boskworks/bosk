package works.bosk.example.control;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import works.bosk.Identifier;
import works.bosk.example.control.state.Observation;

/**
 * A faithful in-memory target used to exercise the controller deterministically. Entity tags are
 * strong target-side version tags independent of the controller's revision field, like a Spring
 * Data REST {@code @Version} (unlike the Bosk maintenance API, where the ETag is derived from the
 * {@code revision} field). Conditional writes compare entity tags; every observation and write is
 * counted.
 */
final class InMemoryTarget implements TargetResource {
	private final Map<Identifier, Record> records = new HashMap<>();
	private final Map<Identifier, Integer> writesByChild = new HashMap<>();
	private long observes;
	private long notModifieds;
	private long freshObserves;
	private long creates;
	private long updates;
	private long deletes;
	private boolean failNextObserve;
	private boolean applyAndReportUnknownNextWrite;
	private boolean reportUnknownWithoutApplyNextWrite;
	private Runnable beforeNextUpdate;

	record Record(String value, Identifier revision, long version) {
	}

	@Override
	public synchronized ObserveResult observe(Identifier id, Optional<String> knownEtag, CacheControl cacheControl) throws IOException {
		if (failNextObserve) {
			failNextObserve = false;
			throw new IOException("injected observation failure");
		}
		observes++;
		if (cacheControl == CacheControl.NO_CACHE) {
			freshObserves++;
		}
		Record record = records.get(id);
		if (record == null) {
			return new ObserveResult.Absent();
		}
		if (knownEtag.isPresent() && knownEtag.get().equals(etag(record.version()))) {
			notModifieds++;
			return new ObserveResult.NotModified();
		}
		return new ObserveResult.Present(new Observation(record.value(), record.revision(), etag(record.version())));
	}

	@Override
	public synchronized WriteResult create(Identifier id, String value, Identifier revision) {
		creates++;
		countWrite(id);
		if (reportUnknownWithoutApplyNextWrite) {
			reportUnknownWithoutApplyNextWrite = false;
			return WriteResult.unknown();
		}
		Record current = records.get(id);
		long nextVersion = current == null ? 1 : current.version() + 1;
		records.put(id, new Record(value, revision, nextVersion));
		if (applyAndReportUnknownNextWrite) {
			applyAndReportUnknownNextWrite = false;
			return WriteResult.unknown();
		}
		return WriteResult.applied(Optional.of(etag(nextVersion)));
	}

	@Override
	public synchronized WriteResult update(Identifier id, Observation observed, String value, Identifier revision) {
		updates++;
		countWrite(id);
		runBeforeNextUpdate();
		if (reportUnknownWithoutApplyNextWrite) {
			reportUnknownWithoutApplyNextWrite = false;
			return WriteResult.unknown();
		}
		Record current = records.get(id);
		if (current == null || observed.etag() == null || !observed.etag().equals(etag(current.version()))) {
			return WriteResult.notApplied();
		}
		long nextVersion = current.version() + 1;
		records.put(id, new Record(value, revision, nextVersion));
		if (applyAndReportUnknownNextWrite) {
			applyAndReportUnknownNextWrite = false;
			return WriteResult.unknown();
		}
		return WriteResult.applied(Optional.of(etag(nextVersion)));
	}

	@Override
	public synchronized WriteResult delete(Identifier id, Observation observed) {
		deletes++;
		countWrite(id);
		runBeforeNextUpdate();
		if (reportUnknownWithoutApplyNextWrite) {
			reportUnknownWithoutApplyNextWrite = false;
			return WriteResult.unknown();
		}
		Record current = records.get(id);
		if (current == null) {
			return WriteResult.applied(Optional.empty());
		}
		if (observed.etag() == null || !observed.etag().equals(etag(current.version()))) {
			return WriteResult.notApplied();
		}
		records.remove(id);
		if (applyAndReportUnknownNextWrite) {
			applyAndReportUnknownNextWrite = false;
			return WriteResult.unknown();
		}
		return WriteResult.applied(Optional.empty());
	}

	private void runBeforeNextUpdate() {
		if (beforeNextUpdate != null) {
			Runnable action = beforeNextUpdate;
			beforeNextUpdate = null;
			action.run();
		}
	}

	// Test controls and inspection

	synchronized void failNextObserve() {
		failNextObserve = true;
	}

	synchronized void applyAndReportUnknownNextWrite() {
		applyAndReportUnknownNextWrite = true;
	}

	synchronized void reportUnknownWithoutApplyNextWrite() {
		reportUnknownWithoutApplyNextWrite = true;
	}

	/**
	 * Runs once immediately before the next update or delete; useful for simulating a concurrent
	 * writer that invalidates the entity tag the controller observed.
	 */
	synchronized void beforeNextUpdate(Runnable action) {
		beforeNextUpdate = action;
	}

	/**
	 * An out-of-band write that ignores entity tags, like an operator's direct PUT.
	 */
	synchronized String directPut(Identifier id, String value, Identifier revision) {
		Record current = records.get(id);
		long nextVersion = current == null ? 1 : current.version() + 1;
		records.put(id, new Record(value, revision, nextVersion));
		return etag(nextVersion);
	}

	synchronized void directDelete(Identifier id) {
		records.remove(id);
	}

	synchronized Record record(Identifier id) {
		return records.get(id);
	}

	synchronized long observes() {
		return observes;
	}

	synchronized long notModifieds() {
		return notModifieds;
	}

	synchronized long freshObserves() {
		return freshObserves;
	}

	synchronized long creates() {
		return creates;
	}

	synchronized long updates() {
		return updates;
	}

	synchronized long deletes() {
		return deletes;
	}

	synchronized long writes() {
		return creates + updates + deletes;
	}

	synchronized int writesByChild(Identifier id) {
		return writesByChild.getOrDefault(id, 0);
	}

	synchronized void resetCounters() {
		observes = 0;
		notModifieds = 0;
		freshObserves = 0;
		creates = 0;
		updates = 0;
		deletes = 0;
		writesByChild.clear();
	}

	private void countWrite(Identifier id) {
		writesByChild.merge(id, 1, Integer::sum);
	}

	private static String etag(long version) {
		return "\"" + version + "\"";
	}
}
