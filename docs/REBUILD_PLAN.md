# Rebuilding OmniBridge: module sequence and prompts

A recommended order for building this project from an empty repository with a coding agent, and
the prompt to use at each step. It is a recommendation, not the order the repository was
actually built in. Where it differs from the code as it stands, the difference is deliberate and
avoids a gap listed in `docs/DESIGN.md` section 13 (for example a real SoupBinTCP login for
OUCH, indexed resend lookups, unit tests in every protocol
module).

The plan builds bottom-up with two adjustments. The measurement tools (JMH benchmarks, the
latency test) are built before any optimisation, so every later change can be judged against a
baseline. A second protocol arrives early, so the shared core is proven reusable while it is
still cheap to change.

## Sequence

| # | Module | Why here |
|--:|--------|----------|
| 0 | Root build, `CLAUDE.md` with hot-path rules, CI | Every later prompt inherits the rules |
| 1 | `config`: component lifecycle, provider, HOCON, clock | Everything else is a component |
| 2 | `network`: event loop, ring-buffer channel, transport seam | The core that every protocol reuses |
| 3 | FIX `message` codec + JMH `benchmarks` | Codec cost is measurable in isolation from day one |
| 4 | `persistence`: journal interface, Chronicle store, log viewer | FIX recovery and resend depend on it |
| 5 | FIX `engine`: session state machine, engine | First full vertical slice |
| 6 | Sample acceptor/initiator + latency runner | Gives a baseline before anything is tuned |
| 7 | `reference-tester` (QuickFIX/J) and `session-tester` | Locks protocol correctness into CI |
| 8 | Session management, `admin`, `metrics` | Command, control and monitoring, protocol-agnostic |
| 9 | OUCH `message` + `engine` | Second protocol proves the core is reusable |
| 10 | Exchange simulator (core, then per-protocol handlers) | Realistic counterparty for all later tests |
| 11 | SBE base, then iLink 3, Optiq, Pillar | Third family; mostly repetition by now |
| 12 | OmniView | Needs the admin API and simulator to exist |
| 13 | `persistence-aeron` + remote store | Replication on top of a stable journal |
| 14 | Terraform, deploy pipeline, monitoring stack, AWS latency test | Real two-host numbers with a network baseline |
| 15 | Latency programme (repeated loop) | Only now optimise, one change per measurement |
| 16 | Optional: MCP server and chat, F-Stack/DPDK transport | Independent add-ons |

How the aspects that matter map onto the steps:

| Aspect | Steps |
|--------|-------|
| Low latency | Rules in 0, design in 2, 3 and 5, measured in 6 and 14, improved in 15 |
| Monitoring | 8 (metrics), 12 (OmniView), 14 (Prometheus, Grafana, alerts) |
| Command and control | 8 (admin API, scheduler), 10 (manual order routes), 12 (UI actions) |
| Code reusability | 1 and 2 (protocol-neutral core), 8 (`ManagedSession`), proven in 9 and 11 |
| Tests against a reference implementation | 7 |
| JMH benchmarks | 3 |
| Latency tests | 6 (one machine), 14 (two hosts with a network baseline) |

## Prompts

Run them in order, one per session, and have each end with a build and a test run. Step 0 puts
the standing rules in `CLAUDE.md` so they need not be repeated.

### 0. Skeleton and rules

```
Create a Maven multi-module project (Java 25) called connectivity with an empty root POM using
dependencyManagement, and a GitHub Actions CI that runs mvn verify. Write CLAUDE.md with these
standing rules: (1) one event-loop thread does all socket I/O and runs protocol and application
callbacks; (2) no allocation per message or per loop iteration on that thread; (3) no locks or
blocking calls on it; (4) network, config, persistence, admin and metrics must never reference a
protocol; (5) every module ships unit tests; (6) every performance change is justified by a
benchmark or latency run recorded in docs/.
```

### 1. Component framework

```
Add module config. Define a Component interface with states UNINITIALIZED, INITIALIZED, ACTIVE,
STANDBY, STOPPED; a LifeCycleComponent that starts children in order and stops them in reverse;
a ComponentFactory; and a DefaultComponentProvider that reads a HOCON `components { }` block
(name, factory class, type, dependencies, enabled), sorts topologically and creates each
component, passing itself for lookups. Add ConfigLoader (reference.conf, application.conf, named
files, system properties) and a ClockProvider with a controllable test clock. Unit-test ordering,
cycles, disabled components and lifecycle transitions.
```

### 2. Network layer

```
Add module network. NetworkEventLoop is one thread, optionally pinned to a CPU (JNA), with a
busy-spin mode. Each iteration: run queued tasks, run an optional loop task, drain every channel's
outgoing ring to its socket, poll, drain again. TcpChannel owns an Agrona ManyToOneRingBuffer;
senders use tryClaim/commit/abort and encode in place; the loop is the only reader. Provide three
drain hooks: a frame handler that may edit or consume a record before it is written, an
outgoing-message listener, and a frame-written listener. A commit on the loop thread writes
immediately; skip selector wakeups when busy-spinning or on the loop thread. Put all socket and
selector use behind Transport and Endpoint interfaces with an NIO implementation, discovered via
ServiceLoader. Handlers implement NetworkHandler (connected, data, disconnected, failures, bytes
wanted for next read). Add TLS on the NIO transport. Test the loop against an in-memory fake
transport, including partial writes, a full ring and closes from other threads, and add a test
that asserts zero allocation per iteration.
```

### 3. FIX codec and benchmarks

```
Add protocols/fix/message. Outgoing: a message class that encodes tag=value fields directly into
a claimed ring-buffer region, leaves MsgSeqNum as zero-filled digits, and fills SendingTime,
BodyLength and CheckSum on prepare, with allocation-free int and timestamp encoders. Incoming: a
FixReader that frames any number of messages per call and keeps a partial one, and a pooled
read-only message that indexes tag positions once and returns ints, doubles and CharSequences
without allocating. The pool is used by one thread; do not use a locking queue. Support FIX 4.2,
4.4 and 5.0/FIXT 1.1. Add a benchmarks module (JMH, behind -Pbenchmarks) covering reader
framing, field access, outgoing encode and SendingTime, run with -prof gc, and record the results
in docs/latency-baseline.md.
```

### 4. Persistence

```
Add module persistence. LogStore is a protocol-agnostic journal: entries are timestamp, direction,
sequence number, metadata, raw bytes, grouped into streams created on first write, single writer
per stream. Implement it on Chronicle Queue with the raw Bytes API and a background pretoucher,
plus readers for one stream and for all streams merged by timestamp, and a per-stream Decoder
interface. Lookups by sequence number must not scan the whole stream. Add a picocli LogViewer
(list, show, search, stats, tail, export). Register it as a component.
```

### 5. FIX engine

```
Add protocols/fix/engine. FixSession implements NetworkHandler: logon/logout, heartbeat and test
request, gap detection and ResendRequest (one open-ended request per gap, repeated when it
brings nothing for a heartbeat interval; a ResendRequest or Logout that arrives behind a gap is
acted on without moving the expected number), resend from the LogStore with gap fills for admin
messages (check the ordering against the FIX session spec), SequenceReset, rejects, CompID
validation, reset options, sequence recovery from the journal. Assign MsgSeqNum in the channel's
frame handler at drain time so wire order equals number order from any sending thread. Journal
both directions on the loop thread. Cap bytes per read (configurable) so replies are not delayed
behind a burst. FixEngine creates sessions from HOCON, manages initiators, reconnects them
(interval and attempt limit), runs acceptors and several acceptor sessions on one port routed by
the Logon's CompIDs, and refuses a Logon for a session that already has a connection. Add optional per-stage
nanosecond timing for send and receive.
```

### 6. Samples and latency test

```
Add apps/common with an ApplicationBase (config-driven, pre/post initialize and start hooks) and
apps/fix-samples with an acceptor and an initiator. The acceptor is a test counterparty, not an
order book: it answers by symbol (NOFILL* rests, PARTIAL* is filled in two halves, anything else
in one), rejects a non-positive quantity and a cancel or replace of an unknown order. Add a latency mode: warm up, then send
NewOrderSingles at a fixed rate from the event loop's loop task and time each to its
ExecutionReport with HdrHistogram, reporting percentiles from both the actual and the intended
send time (coordinated-omission corrected), plus the stage-timing breakdown. Add
scripts/test/run-latency-test.sh [warmup] [orders] [rate]. Run it and record the baseline in
docs/latency-baseline.md before optimising anything.
```

### 7. Reference and session tests

```
Add protocols/fix/reference-tester: QuickFIX/J as initiator and as acceptor against our engine,
with named tests for logon, heartbeat, sequence numbers, orders, cancels, modifies, rejects,
partial fills, FIX 4.2 and 5.0 logon and maximum message size, each asserting one outcome, and
session-level tests on a session of their own (resend in both directions, sequence too low,
reconnect without reset, SequenceReset, duplicate and unknown logon). Add protocols/fix/session-tester:
our engine against the sample acceptor, covering gaps, resend, resets, reconnects, validation,
backpressure and multi-session ports, with text, JSON and HTML reports. Add run scripts and run
both suites in CI.
```

### 8. Command, control and monitoring

```
In config, add SessionManagementService and a ManagedSession interface (id, protocol, state,
sequence numbers, enable, disable) and adapt FIX sessions to it. Add module admin (Javalin):
REST under /api/sessions to list, inspect, enable, disable and set sequence numbers, a WebSocket
at /ws/sessions pushing state changes, and a RouteProvider extension point. Add a SessionScheduler
with named time windows and resets. Add module metrics (Micrometer, Prometheus scrape at
/api/metrics) with binders for sessions, event loop, network and persistence; hot-path counters
must be pre-registered plain increments. Nothing here may reference FIX.
```

### 9. Second protocol

```
Add protocols/ouch (message and engine) for OUCH 4.2 and 5.0 over SoupBinTCP, including the real
login exchange and heartbeats. Reuse the network, config, persistence, session-management, admin
and metrics modules unchanged; if any needs a change to fit, make it protocol-neutral and say
why. Flyweight messages over the ring claim, version-specific classes behind a version enum.
Unit-test the codec and session, and add a latency script like the FIX one.
```

### 10. Exchange simulator

```
Add apps/exchange-simulator-core (protocol-neutral Order, pre-sized OrderBook, rule-based
FillEngine configured by symbol pattern and fill probabilities, including a rule that
acknowledges without filling) and apps/exchange-simulator with a handler, order adapter and
response sender per protocol. Add admin routes to fill, partially fill, reject or cancel an order
by hand in a demo mode that is off by default.
```

### 11. SBE family

```
Add protocols/sbe with base message classes (header, groups, var data, pool) and a base engine
and session with a negotiate/establish state machine and framing hooks. Implement iLink 3, Optiq
and Pillar on top, each with message and engine modules, unit tests, a sample app and a simulator
handler. Then write docs/PROTOCOL_ARCHITECTURE.md as the template for adding a protocol.
```

### 12. OmniView

```
Add omniview: an embedded Jetty server that stores a list of monitored applications, proxies REST
and WebSocket traffic to each one's admin API, and serves a React + TypeScript + Vite app with a
dashboard of application cards, per-application session tables with enable/disable, and order
panels for the simulator. Package it with start/stop scripts.
```

### 13. Replication

```
Add persistence-aeron: a LogStore that writes a local Chronicle store and publishes each entry
over Aeron without waiting, a remote store process that journals what it receives, catch-up by
entry count (the engine publishes live only to a store that holds its whole journal and replays
the missing entries to one that reports fewer), and recovery of an empty local store from the
remote. One thread at a time polls an Aeron subscription: recovery and catch-up share a lock. Add a validator
that compares two stores entry by entry and a script that runs the FIX suites with replication on
and then validates.
```

### 14. AWS and two-host latency

```
Add Terraform for a VPC with a bastion/monitoring host (OmniView, Prometheus, Grafana,
Alertmanager) and private hosts for the simulator, the initiator and the remote store, with core
isolation on the trading hosts. Add a deploy pipeline (build, upload, deploy, restart, validate).
Add run-aws-latency-test.sh: run the FIX latency test between two hosts next to a sockperf TCP
baseline, sample the event-loop thread for affinity, CPU share and interrupts, fail the run if it
left its core, and append commit, instance type, options and percentiles to
docs/latency-history.jsonl.
```

### 15. Latency programme (repeat)

```
Run the latency test with stage timing and a JFR allocation profile. Name the single largest
cost on the event loop, propose one change, implement it with a test, rerun old and new jars
alternately on the same machine, and append the before/after table and the conclusion to
docs/latency-baseline.md. If the change does not help, revert it and record that too.
```

### 16. Optional add-ons

The MCP server with its chat agent in OmniView, and a DPDK transport, follow the same pattern.
The transport seam from step 2 is what keeps the second one a contained change.

```
Add mcp-server: open the journals read-only and expose list_streams, query_fix_messages and
get_session_status over MCP and as POST /api/tools/* endpoints, with a background indexer that
tails the streams into a RocksDB index keyed by ClOrdID, Symbol and OrderID. Add a chat page to
OmniView that streams a Claude API conversation and lets the model call those tools.
```

```
Add network-dpdk: a Transport named fstack that runs FreeBSD TCP on DPDK through F-Stack in
library mode, with a thin C shim (one function per ff_* call) bound through the FFM API. The
stack owns the poll loop, so hand it the event loop's iteration as a callback; open sockets on
the loop thread; require busy-spin. Test the real loop over an in-memory fake of the native
layer, then measure it against the kernel transport on the same AWS stack.
```
