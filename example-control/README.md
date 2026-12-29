# example-control

A proof of concept of a Bosk-based controller cluster driving other services toward desired state.
This is the first step of the plan recorded in
[issue #600](https://github.com/boskworks/bosk/issues/600): prove the control model against an
ordinary HTTP CRUD target (Spring Data REST), then swap the adapter for a Bosk maintenance-API
child.

## Shape

- **Controller cluster** (`works.bosk.example.control`): an in-JVM `ReplicaSet` of `Bosk`
  replicas. State is arranged by who modifies it: `setpoints` is a `Catalog<Setpoint>` of
  configuration, `members` is a `Catalog<Member>` of written liveness rows, and `observations` is a
  `SideTable<Setpoint, Observation>` holding each child's last observed value, revision, and entity
  tag. Ownership is rendezvous (HRW) hashing per child; ownership, convergence, and the next action
  are pure functions of configuration and observations, not stored decisions. Revisions are opaque
  identifiers compared only for equality.
- **Hooks** enqueue prompt updates and newly acquired children. The first snapshot is treated as
  an acquisition from empty, so cold start needs no special sweep. Hooks do no external I/O.
- **Workqueue** (`PerChildWorkQueue`): one pending entry per child, coalescing changes, fair
  round-robin dispatch across children, one reconcile per child at a time, and per-child
  exponential backoff checked when work is handed out, so neither hooks nor the loop can bypass it.
- **Continuous loop** (`Controller.runLoop`): enqueues every child this replica owns and drains
  due work. It is the authority for lagging reads, lost responses, races, and remote drift. The
  prompt path is expected to be correct in the ordinary case; the loop covers the rest.
- **Reconciliation** is read-first and fenced: observe the child, compare revision equality and
  value with the setpoint, and only if they differ issue a conditional write using the observed
  entity tag. Same-revision value drift is repaired; a child with a different revision is brought
  to the current setpoint.
- **Fresh reads** (`Controller.FRESH_READ_AFTER_FAILURES`): plain reads are safe for correctness,
  so normal operation is flush-free. After two consecutive failed attempts, the next observation
  uses `CacheControl.NO_CACHE` (`Cache-Control: no-cache` on the Bosk maintenance API) to escape a
  persistently stale serving replica.
- **Write outcomes** are `APPLIED` (200/201/204), `NOT_APPLIED` (412/409; retried after backoff),
  or `UNKNOWN` (202, timeout, lost response; not retried immediately, confirmed by the next
  observation). Synchronous feedback is an optimization; 202-only targets are fully supported.
- **SDR target** (`works.bosk.example.control.sdr`): a Spring Boot application exposing a flat
  JPA entity `ControlRecord { id, @Version version, revision, value }` through Spring Data REST.
  `version` is the store's optimistic-lock version and the entity tag used for fencing; `revision`
  is the controller's opaque desired-state stamp, compared for equality.
- **Bosk maintenance target** (`works.bosk.example.control.boskchild`): a small Bosk service whose
  `Catalog<ControlledChild>` under `/children` is exposed by `bosk-spring-boot`'s maintenance API.
  Identity is the node path (controller-chosen), `revision` is the controller-assigned stamp
  exposed as the ETag, and `If-Match` / `If-None-Match: *` are evaluated at the store. Every
  accepted write is answered `202`, so the adapter reports `UNKNOWN` and the loop confirms by the
  next observation.

## Running

```bash
./gradlew :example-control:test
./gradlew :example-control:bootRun   # the child service on http://localhost:8080/controlRecords
```

## What the tests demonstrate

- `ControllerTest` (in-memory, deterministic clock):
  - a change is written exactly once across a 3-replica cluster; a converged loop pass is
    read-only and uses the recorded entity tags (`304`);
  - cold start creates every owned child once from hooks alone;
  - removing or adding a replica costs one conditional GET per reassigned child, answered `304`
    from the entity tags recorded in replicated state, with no writes;
  - observations (including entity tags) are recorded in the replicated `observations` side table
    and visible on every replica;
  - same-revision value drift is repaired; a deleted child is recreated; a child with a different
    revision is updated to the setpoint; a desired deletion deletes it;
  - stale entity tags back off and then retry; ambiguous outcomes are confirmed or repaired by
    the next observation; failed observations never trigger a write;
  - fresh reads are requested only after two consecutive failed attempts.
- `PerChildWorkQueueTest`: coalescing, fair dispatch, backoff gating, and no head-of-line
  blocking for a backed-off child.
- `SdrTargetResourceTest` (real Spring Data REST child over HTTP): create/observe/update/delete,
  conditional GET `304`, stale `If-Match` rejection, and out-of-band direct PUT drift.
- `SdrControlIntegrationTest`: the controller cluster creates, updates, repairs drift (direct PUT
  and DELETE), and deletes through SDR over HTTP.
- `BoskMaintenanceTargetResourceTest` (stub HTTP server): conditional GET with recorded ETag,
  fresh-read `Cache-Control: no-cache`, `If-None-Match: *` on create, `If-Match` on update/delete,
  and `202` mapped to `UNKNOWN`.
- `BoskMaintenanceControlIntegrationTest` (real Bosk child over HTTP): create/update confirmed by
  the loop, silent `202` no-op on stale `If-Match`, out-of-band regression and deletion repair,
  and desired deletion.
- `AsyncReplicationTest`: per-replica asynchronous drivers still produce exactly one write.

## Findings and current limits

- The adapter sends `If-None-Match: *` on create, per RFC 9110. Spring Data REST evaluates
  `If-Match` on `PUT`/`DELETE` but not `If-None-Match`, and `PUT` to an item URL
  creates-or-replaces. Under SDR a create race is therefore not fenced at the target; the loop
  repairs it. Targets that honour the header return 412, which the adapter maps to `NOT_APPLIED`.
  Conditional updates and deletes are fenced.
- Spring Data REST reports write outcomes synchronously (412/409 for a stale tag), unlike the Bosk
  maintenance API's silent `202`. The controller treats both through the same outcome model.
- The controller is driven explicitly (`runWorkDueBy(now)` / `runLoop(now)`) for deterministic
  tests; there are no background threads or real worker pool yet, and no load measurements yet.
- Takeover after a healthy owner costs one conditional GET per reassigned child, normally
  answered `304` using the entity tag recorded in controller state; no writes occur when the child
  is converged. Recording each changed observation in controller state is itself a replicated
  write, so the saving is on target traffic, not controller-state traffic.
- For the Bosk maintenance child, ETag is the revision field. An out-of-band writer that changes
  value without bumping revision does not change the ETag, so conditional GET can hide that edit;
  writers are expected to bump revision. Any observed revision different from the setpoint revision
  is treated as needing an update; because revisions are compared only for equality, ordering
  between revisions is not assumed.
- Precondition capability configuration and yolo/single-node mode are deliberately deferred until
  targets other than Bosk services are the focus.

## Open questions to revisit

- **Flushing a lagging server under load**: forcing `Cache-Control: no-cache` after failures makes
  the target do fresh-read work when it may already be struggling. The hunch is that flushing is
  still right because we have made flush cheap enough, but this deserves a dedicated look once
  there are load measurements.

## Next

- Noisy-neighbour and scale runs on the in-JVM harness.
- Precondition capability matrix and opt-out/yolo mode when broadening beyond Bosk maintenance
  targets.
- Server-assigned-ID CRUD targets with controller-ID mappings and create-recovery rules.
