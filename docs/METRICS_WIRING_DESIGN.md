# Wiring the Event-Loop, Network and Persistence Metrics: Design and Plan

Status: proposal. Nothing described here is implemented yet. The costs below are estimates
from reading the code and typical costs of the operations involved; none were measured.

## 1. Where things stand

Micrometer is the metrics library throughout. `MetricsComponent` (`metrics/`) creates a
`PrometheusMeterRegistry`, registers the JVM binders, and serves `GET /api/metrics`. Engines
pass the registry to their sessions, which register per-session meters (messages, logons,
sequence numbers, heartbeats, gaps, rejects, ring-claim failures, read-cap hits, and a FIX
processing-time summary).

The `metrics` module also contains four binders. Only one is registered:

| Binder | Meters | Registered |
|--------|--------|------------|
| `SessionMetricsBinder` | `omnibridge.session.total`, `.connected.count`, `.logged_on.count` | Yes, by `MetricsComponent` |
| `EventLoopMetricsBinder` | `omnibridge.eventloop.select.count`, `.iteration.time`, `.task_queue.size`, `.busy_spin` | No |
| `NetworkMetricsBinder` | `omnibridge.network.bytes.read.total`, `.bytes.written.total`, `.connections.accepted.total`, `.connections.active` | No |
| `PersistenceMetricsBinder` | `omnibridge.persistence.write.time`, `.entries.written.total{stream_name}` | No |

Nothing instantiates the last three or calls their `record*` methods, so those series are not
published. Any dashboard or alert rule that uses them shows no data.

## 2. Cost of wiring them as written

For scale: the measured FIX round trip is about 28 to 46 µs, and a busy-spin loop iteration is
well under a microsecond.

| Metric | Recorded | Estimated cost as written | Verdict |
|--------|----------|---------------------------|---------|
| Connections accepted / active | On accept and close | None on the message path | Wire as is |
| Bytes read / written | Once per read and per write | One counter add each, about 5–10 ns | Acceptable; cheaper form below |
| Select count | Every loop iteration | One counter add per spin, millions per second | Wasteful as a Micrometer counter |
| Iteration time | Every loop iteration | Two clock reads plus a timer record, about 70–120 ns on an iteration of a few hundred | Do not wire as written |
| Persistence write time and entries | Every journal write (four per round trip across both engines) | Two clock reads, a timer record and a map lookup, about 100–150 ns each | Rework first |

Wired naively the total is roughly 0.5 µs per round trip. Two points matter more than that
number:

- **The iteration timer times empty spins.** In busy-spin mode almost every iteration does
  nothing, so the series is meaningless as well as costly.
- **`PersistenceMetricsBinder.recordWrite` may allocate per call.** It does
  `computeIfAbsent(streamName, name -> ...register(registry))` with a lambda that captures the
  registry. Unless the JIT removes it, that is an allocation per journal write on the event
  loop, against the no-allocation rule, and it shows up as young collections in the tail.

Independently of this work, every Prometheus scrape walks all meters on an admin thread and
allocates there. More meters mean slightly more garbage per scrape, which can reach p99.9 and
beyond through GC pauses.

## 3. Design

The principle: the event loop updates plain fields it already owns; Micrometer reads them at
scrape time. The hot path pays about a nanosecond per update and the scrape thread does the
work.

### 3.1 Counters and gauges as functions over loop-owned fields

`NetworkEventLoop` keeps single-writer `long` fields, written with an opaque or lazy set so the
scrape thread reads a recent value without a lock or a volatile write on the loop:

| Field | Updated | Exposed as |
|-------|---------|------------|
| `iterations` | Once per iteration | `FunctionCounter` `omnibridge.eventloop.select.count` |
| `bytesRead`, `bytesWritten` | After each read and write | `FunctionCounter` `omnibridge.network.bytes.*.total` |
| `connectionsAccepted` | On accept | `FunctionCounter` `omnibridge.network.connections.accepted.total` |
| `activeConnections` | On accept, connect and close | `Gauge` `omnibridge.network.connections.active` |
| task queue size | Read at scrape (`taskQueue.size()`) | `Gauge` `omnibridge.eventloop.task_queue.size` |
| busy-spin flag | Constant | `Gauge` `omnibridge.eventloop.busy_spin` |

`network` does not depend on Micrometer. The loop exposes getters; the binders in `metrics`
take the `NetworkEventLoop` in their constructor and register function meters over them. The
`record*` methods on the binders are removed. All meters carry an `event_loop` tag with the
loop's name.

### 3.2 Iteration time

- **Busy-spin mode:** not recorded per iteration. In its place, two series that mean something
  when spinning: `omnibridge.eventloop.iteration.max_nanos` (the longest iteration since the
  last scrape, a stall detector) and the iteration rate derived from `select.count`.
- **Blocking mode:** time spent outside the poll per iteration, recorded as a timer, since the
  loop is not latency-critical there and the figure is meaningful.
- **Clock reads:** the maximum needs one `nanoTime()` per iteration. If the timer service
  (`docs/TIMER_SERVICE_DESIGN.md`) is in place its per-iteration read is reused, so this adds a
  subtraction and a compare. Without it the maximum is sampled on one iteration in 1,024.

### 3.3 Persistence

- **Entries written:** a `long` in the store's per-stream object, incremented on write, exposed
  as a `FunctionCounter` tagged with the stream name and registered when the stream is created
  (off the hot path after the first write). No map lookup per write.
- **Write time:** sampled, one write in 256, into a pre-registered timer held by the store.
  Exact per-write cost remains available through `--stages` timing when it is needed.
- `persistence` does not depend on Micrometer either: the store exposes per-stream counts and
  accepts an optional `LongConsumer`-style write-time sink that the binder supplies.

### 3.4 Registration

`MetricsComponent.initialize()` already looks up `SessionManagementService`. It does the same
for `NetworkEventLoop` and `LogStore` and registers their binders when present. The `metrics`
component must then start after `network` and `persistence`; the dependency entries in
`components.conf` are updated accordingly (today `metrics` depends on `admin-server` only, and
the engines depend on `metrics`).

### 3.5 Dashboards and alerts

Check `infrastructure/docker/grafana/dashboards` and
`infrastructure/docker/prometheus/rules/omnibridge-alerts.yml` for use of the unpublished
series and for `omnibridge.eventloop.iteration.time`, which changes meaning under 3.2.

## 4. Plan

| Step | Work | Verification |
|-----:|------|--------------|
| 1 | Loop-owned fields and getters in `NetworkEventLoop`; rewrite `EventLoopMetricsBinder` and `NetworkMetricsBinder` as function meters; register from `MetricsComponent`; fix component dependencies. | Unit tests over the fake transport: counts and bytes match after a scripted exchange. Scrape a running sample acceptor and see the series. |
| 2 | Iteration maximum (sampled, or from the timer service's clock read) and the blocking-mode timer. | Unit test with a controllable clock; allocation test for the loop still passes. |
| 3 | Per-stream entry counts and sampled write time in the Chronicle and memory-mapped stores; rewrite `PersistenceMetricsBinder`. | Store unit tests; `AcceptorAllocationTest` still reports zero bytes per order. |
| 4 | Latency A/B: old and new jars alternately with `run-latency-test.sh 20000 100000 1000 --busy-spin --persistence`, plus a JFR allocation profile of the `NetworkIO-*` thread; then one AWS run. | Difference inside run-to-run noise; no new allocation sites on the loop thread. Record in `docs/latency-baseline.md` and `docs/latency-history.jsonl`. |
| 5 | Update dashboards, alert rules and `docs/PROTOCOL_ARCHITECTURE.md` section 12. | Dashboards show data on a deployed stack. |

## 5. Expected result

With this wiring the added cost per message is a handful of plain field updates, which should
be below what the latency test can resolve. If step 4 shows otherwise, the per-iteration
maximum is the first thing to sample more sparsely.
