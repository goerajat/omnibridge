# OmniBridge Design

A map of the code base: what each part is for, how the parts fit together, and why the main
design choices were made. It is written for someone opening the repository for the first time.

This document stays at the level of modules and data flow. For class-level detail, code
templates and the checklist for adding a protocol, read `docs/PROTOCOL_ARCHITECTURE.md`; for
measured latency, `docs/latency-baseline.md`; for AWS, `docs/AWS_FULL_STACK_DEPLOYMENT.md`.
Section 13 lists known implementation gaps and notes on the other documents.

## Contents

1. [What OmniBridge is](#1-what-omnibridge-is)
2. [System at a glance](#2-system-at-a-glance)
3. [Repository layout](#3-repository-layout)
4. [Component framework and configuration](#4-component-framework-and-configuration)
5. [Network layer](#5-network-layer)
6. [Protocol engines](#6-protocol-engines)
7. [Persistence](#7-persistence)
8. [Session management, scheduling, admin and metrics](#8-session-management-scheduling-admin-and-metrics)
9. [Applications](#9-applications)
10. [Threading model and hot-path rules](#10-threading-model-and-hot-path-rules)
11. [Testing and latency measurement](#11-testing-and-latency-measurement)
12. [Build, deployment and operations](#12-build-deployment-and-operations)
13. [Known gaps and documentation notes](#13-known-gaps-and-documentation-notes)

---

## 1. What OmniBridge is

OmniBridge is a Java connectivity engine for electronic trading. It speaks several order-entry
protocols over TCP through one shared core, and comes with the tooling needed to run and
measure it: an exchange simulator, sample initiators and acceptors, a monitoring UI, a message
store with remote replication, and scripts that provision an AWS stack and run a latency test
on it.

| Protocol | Versions | Encoding | Module |
|----------|----------|----------|--------|
| FIX | 4.2, 4.4, 5.0 (FIXT 1.1) | tag=value text | `protocols/fix` |
| OUCH | 4.2, 5.0 | fixed-layout binary, big-endian | `protocols/ouch` |
| CME iLink 3 | SBE | SBE, little-endian | `protocols/sbe/ilink3` |
| Euronext Optiq | OEG | SBE | `protocols/sbe/optiq` |
| NYSE Pillar | binary gateway | binary, little-endian | `protocols/sbe/pillar` |

The design goals, in the order they shape the code:

- **Low and predictable latency.** One event-loop thread per engine does all socket I/O and
  runs the protocol and application callbacks; nothing on that path allocates, locks or hands
  off to another thread unless it has to.
- **One core, many protocols.** Network, configuration, persistence, session management,
  admin and metrics are protocol-agnostic. A protocol adds a message codec and a session
  state machine.
- **Operable.** Every engine exposes its sessions through the same REST/WebSocket admin API
  and Prometheus metrics, so one UI (OmniView) and one monitoring stack cover all of them.
- **Measurable.** Latency tests, per-stage timing and a history file of AWS runs are part of
  the repository, so a change can be judged against earlier commits.

FIX is the most complete and most optimised path; it is the one the latency work measures.
The other protocols share the network and framework layers and are exercised mainly through
the simulator and their sample applications.

Technology: Java 25 (`maven.compiler.release`), Maven multi-module build, Agrona (ring
buffers, direct buffers), Chronicle Queue (journal), Aeron (replication), Typesafe Config
(HOCON), Javalin (admin API), Micrometer/Prometheus (metrics), JNA (CPU affinity), the FFM
API plus a small C shim (F-Stack/DPDK transport), React/Vite/Jetty (OmniView).

## 2. System at a glance

```
                        application code (listeners, order logic)
                                        │
   ┌────────────────────────────────────┼─────────────────────────────────────┐
   │ protocol engines                   │                                     │
   │   FixEngine / FixSession      OuchEngine / OuchSession     SbeEngine ... │
   │   (iLink3, Optiq, Pillar extend the SBE base engine and session)         │
   │        message codecs: flyweights over direct buffers                    │
   └───────┬──────────────────────┬──────────────────────┬────────────────────┘
           │ NetworkHandler       │ LogStore             │ ManagedSession
   ┌───────▼────────┐    ┌────────▼─────────┐   ┌────────▼─────────────────────┐
   │ network        │    │ persistence      │   │ config                       │
   │ NetworkEvent-  │    │ Chronicle /      │   │ components + lifecycle,      │
   │ Loop, TcpChan- │    │ memory-mapped /  │   │ SessionManagementService,    │
   │ nel (ring),    │    │ Aeron-replicated │   │ SessionScheduler, clock      │
   │ Transport seam │    └────────┬─────────┘   └────────┬─────────────────────┘
   └───────┬────────┘             │ Aeron UDP            │
           │                      ▼                      ▼
   kernel TCP (NIO)       aeron-remote-store      admin (REST + WebSocket),
   or F-Stack on DPDK     (second journal)        metrics (/api/metrics)
                                                         │
                                           OmniView, Prometheus/Grafana,
                                           MCP server (queries the journals)
```

A message's life on the FIX path, which the rest of the document explains piece by piece:

```
send:    tryClaimMessage ─► encode fields in the ring ─► commitMessage
            (any thread)                                     │
         event loop: drain ring ─► stamp MsgSeqNum ─► journal ─► socket write

receive: socket read (up to the read cap) ─► FixReader frames ─► IncomingFixMessage
         (event loop)        ─► journal ─► sequence checks ─► MessageListener callbacks
                                                (a reply committed here is written at once)
```

## 3. Repository layout

The Maven root is `com.omnibridge:connectivity`. Dependencies point downwards in this list:
nothing in `config`, `network` or `persistence` knows about a protocol.

| Path | Role |
|------|------|
| `config/` | HOCON loading, `Component` lifecycle, `ComponentProvider` (dependency lookup), `SessionManagementService`, `SessionScheduler`, `ClockProvider` |
| `network/` | `NetworkEventLoop`, `TcpChannel` (outgoing ring buffer), `Transport`/`Endpoint` seam with the NIO implementation, TLS (`SslTcpChannel`), CPU affinity |
| `network-dpdk/` | The `fstack` transport: FreeBSD TCP on DPDK through F-Stack, a C shim and FFM bindings |
| `persistence/` | `LogStore` interface, Chronicle Queue and memory-mapped stores, readers, `LogViewer` CLI |
| `persistence-aeron/` | `AeronLogStore` (local journal plus Aeron replication), `AeronRemoteStore` server, SBE-style codecs, replay and catch-up |
| `admin/` | Javalin server: session REST routes, session-state WebSocket, `RouteProvider` extension point |
| `metrics/` | Micrometer registry with Prometheus scrape endpoint; session binder registered, event-loop, network and persistence binders defined but not yet wired |
| `protocols/fix/` | `dictionary`, `message` (codec), `engine` (session and engine), `session-tester`, `reference-tester` (QuickFIX/J) |
| `protocols/ouch/` | `message` (v4.2 and v5.0 flyweights), `engine` |
| `protocols/sbe/` | Base `message` and `engine`; `ilink3`, `optiq`, `pillar` each with `message` and `engine` |
| `apps/common/` | `ApplicationBase`, the base `components.conf`, latency tracker, demo order tracker |
| `apps/*-samples/` | Sample initiator and acceptor per protocol; `fix-samples` also holds the latency runner |
| `apps/exchange-simulator-core/` | Order book, order model, rule-based fill engine |
| `apps/exchange-simulator/` | Multi-protocol simulator: per-protocol handler, order adapter and response sender |
| `apps/aeron-remote-store/`, `apps/log-viewer/` | Packaging only (config, scripts, assembly) for classes that live in the persistence modules |
| `omniview/` | Monitoring UI: React front end, embedded Jetty back end, WebSocket proxy, chat agent |
| `mcp-server/` | MCP server over the journals: stream listing, FIX message query, session status; RocksDB secondary index |
| `benchmarks/` | JMH micro-benchmarks for the FIX codec (`-Pbenchmarks` only) |
| `build-tools/` | `IntegrationTestRunner` used by the build |
| `scripts/test/`, `scripts/deploy/`, `scripts/dev/` | Local test runners, AWS deploy pipeline and latency tooling, OmniView dev helpers |
| `infrastructure/terraform/`, `infrastructure/docker/` | AWS stack (VPC, trading hosts, Aeron host, monitoring host); Prometheus, Grafana, Alertmanager compose stack |
| `docs/` | Architecture, AWS guides, latency baseline and history, the overview deck |

Size, for orientation: about 100,000 lines of Java under `src/main`, the largest parts being
the FIX modules (engine 6k, message 4.6k, the two testers 12k), OUCH messages (7k), `config`,
`network` and `persistence` (about 5k each).

## 4. Component framework and configuration

Everything long-lived is a `Component` (`config/Component.java`) with one lifecycle:

```
UNINITIALIZED ─► INITIALIZED ─► ACTIVE ◄─► STANDBY
                      └────────────┴──────────┴──► STOPPED
```

`STANDBY` exists for an active/standby pair: a standby component holds its resources but does
not process. `LifeCycleComponent` composes children, starting them in registration order and
stopping them in reverse.

**Wiring is configuration.** A `components { }` block names each component, its
`ComponentFactory`, its type and its dependencies. `DefaultComponentProvider`
(`config/provider/`) reads the block, drops disabled entries, sorts the rest topologically by
`dependencies`, and creates each one through its factory, passing itself so the factory can
look up what it depends on (`provider.getComponent(NetworkEventLoop.class)`). There is no
reflection-based injection beyond instantiating the factory class by name.

`apps/common/src/main/resources/components.conf` defines the standard set and its defaults:

```
clock-provider ─► network, persistence, session-scheduler
session-management ─► admin-server ─► metrics
network + clock-provider + persistence + session-management + metrics ─► fix-engine
network + clock-provider + session-management + metrics ─► ouch-engine
```

An application includes that file and switches entries off or adds its own; the simulator's
`simulator-components.conf` adds the iLink 3, Optiq and Pillar engines this way.

**Configuration loading** (`ConfigLoader`) merges, later overriding earlier: `reference.conf`,
`application.conf`, the files the application names, then system properties. Each module has a
typed config class built from its block (`NetworkConfig`, `PersistenceConfig`,
`FixEngineConfig`, `AdminServerConfig`, ...). Sessions are a list under the engine's block:

```hocon
fix-engine {
  read-cap-bytes = 2048
  sessions = [
    { session-id = "FIX-SIM-1", port = 9876, sender-comp-id = "EXCH1",
      target-comp-id = "CLIENT1", initiator = false, begin-string = "FIX.4.4",
      heartbeat-interval = 30 }
  ]
}
```

**Applications** extend `ApplicationBase` (`apps/common`). When the config has a `components`
block it runs the config-driven path: load components, `preInitialize()`, initialise,
`postInitialize()`, `preStart()`, start, `postStart()`, then wait for shutdown. Subclasses put
their wiring in those hooks; the simulator builds its order book in `preInitialize()` and
attaches its handlers to the engines' sessions in `postStart()`. A legacy path without a
`components` block (`configureFix`/`runFix`, `configureOuch`/`runOuch`) remains for older
samples.

**Time** comes from `ClockProvider`, so tests can substitute `ControllableClock` and drive the
scheduler and heartbeat logic deterministically.

## 5. Network layer

### 5.1 The event loop

`NetworkEventLoop` is a single thread, optionally pinned to a core (`network.cpu-affinity`,
through JNA). One iteration is:

```
queued tasks ─► loop task ─► drain every channel's ring to its socket
             ─► poll the transport (dispatch ready endpoints) ─► drain again
```

`network.busy-spin-mode = true` makes the poll non-blocking, so the thread never sleeps and a
message is picked up within one iteration; otherwise the poll blocks for up to
`select-timeout-ms`. Protocol sessions implement `NetworkHandler` and receive `onConnected`,
`onDataReceived`, `onDisconnected`, `onConnectFailed` and `onAcceptFailed`, all on the loop
thread. Before each read the loop asks the handler `getNumBytesToRead`, which lets a protocol
size reads to its framing.

Other threads reach the loop through `execute(Runnable)` (queued tasks) and through channel
ring buffers. `setLoopTask(Runnable)` installs one piece of work that runs every iteration;
the latency runner uses it to send paced orders from the loop thread itself.

### 5.2 TcpChannel and the outgoing ring

Each connection owns an Agrona `ManyToOneRingBuffer` (1 MB by default). Sending is a
three-step claim on that ring, the same for every protocol:

```java
int index = channel.tryClaim(length);   // reserve space; -1 means the ring is full
// encode the message directly into channel.buffer() at the claimed offset
channel.commit(index);                  // or channel.abort(index)
```

The ring is what makes sending from any thread safe without a lock, and encoding straight into
it is what avoids a copy. The event loop is the only reader: it drains records in ring order
and writes them to the socket. Three hooks run on the loop during that drain, which is how
protocol and persistence logic attach to the send path without touching the caller's thread:

| Hook | Called | Used for |
|------|--------|----------|
| `OutgoingFrameHandler` | once per record, before its first byte is written; may edit the payload or consume a control record | FIX stamps MsgSeqNum here |
| `OutgoingMessageListener` | for each sent payload | writing the outbound journal entry |
| `FrameWrittenListener` | when the record's last byte has been accepted by the socket | stage timing |
| drain listener (`setDrainListener`) | at the end of each drain by the loop, when the space of the records just written is free | FIX continues a resend that stopped on a full ring |

Two refinements came out of latency measurements and are worth knowing:

- **A commit on the loop thread is written at once** (`network.write-on-loop-commit`, default
  true). A reply built inside a read callback goes to the socket before `commit` returns,
  still in ring order, instead of waiting for the end of the iteration.
- **Selector wakeups are skipped when they cannot help**: when the loop busy-spins, or when
  the commit comes from the loop thread. A wakeup is a system call.

Backpressure is explicit: a full ring makes `tryClaim` fail, and the caller decides whether to
retry. A socket that accepts only part of a record leaves the rest for `OP_WRITE`.

### 5.3 The transport seam

The loop does not use sockets or the selector directly. It talks to two interfaces,
`Transport` (start, run, poll, connect, listen, the endpoint list) and `Endpoint` (read,
write, accept, close, interest ops), so the same loop, channels and engines run on different
TCP stacks:

| `network.transport` | Implementation | Notes |
|---------------------|----------------|-------|
| `kernel` (default) | `NioTransport` / `NioEndpoint` | One `Selector`; garbage-free `select(Consumer)` polling |
| `fstack` | `FstackTransport` in `network-dpdk` | FreeBSD TCP/IP in user space on a DPDK poll-mode driver |

Other transports are found through `ServiceLoader` (`TransportProvider`). The F-Stack
transport differs from the kernel one in ways the seam has to express: the stack owns the poll
loop, so `Transport.run` hands the loop's iteration to `ff_run` as a callback; every call into
the stack must come from its own thread, so `connect` and `listen` run as loop tasks
(`opensOnLoopThread()`); and it cannot block, so it requires busy-spin mode. The Java side
calls a thin C shim (`network-dpdk/src/main/c/omnibridge_fstack.c`, one `ob_*` function per
`ff_*` call) through the FFM API. TLS is available on the kernel transport only
(`SslTcpChannel` wraps an `SSLEngine` around the raw `SocketChannel`).

## 6. Protocol engines

Every protocol follows the same split into two modules. The **message** module holds the
codec: flyweight classes that read and write fields at fixed or indexed positions in a buffer,
with no intermediate objects. The **engine** module holds an engine (a `Component` that owns
sessions, acceptors, reconnects and timers) and a session (a `NetworkHandler` with the
protocol's state machine). Each engine also provides an adapter that presents its sessions as
`ManagedSession` to the shared services of section 8.

### 6.1 FIX

**Encoding.** `FixSession.tryClaimMessage(msgType)` claims a ring region of
`max-message-length` and returns a thread-local `RingBufferOutgoingMessage` wrapped around it
with the standard header already written. The application sets fields
(`setField(tag, value)`); `commitMessage` writes SendingTime, BodyLength and CheckSum and
commits. `FastIntEncoder` and `FastTimestampEncoder` write numbers and timestamps as ASCII
without `String` or `java.time` objects.

**Sequence numbers are assigned at drain, not at claim.** The message is committed with a
zero-filled `34=` field. When the event loop drains the record, `FixSession.onOutgoingFrame`
writes the next MsgSeqNum into those digits and adjusts the checksum by the difference. Wire
order and number order therefore always agree, however many threads send, and an aborted claim
consumes no number. Changing the next number while connected (a reset, an admin request)
travels through the same ring as a control record, so it takes effect at a defined point in
the stream.

**Decoding.** The session returns its read cap (`read-cap-bytes`, default 2048) from
`getNumBytesToRead`, so one read may bring several messages. `FixReader` finds message
boundaries (BeginString, BodyLength, CheckSum) and keeps any partial message for the next
read. Each complete message is wrapped by the session's one `IncomingFixMessage`, which indexes tag
positions once and then serves `getInt`, `getCharSequence` and the rest straight from the
buffer. The message is valid only during the callback and is reset for the next one afterwards.
The cap bounds how long the first reply waits behind a burst; reads that fill it are counted
(`getReadCapHits()`, `omnibridge.network.read_cap_reached.total`).

**Session state machine** (`session/SessionState.java`):

```
CREATED ─► DISCONNECTED ─► CONNECTING ─► CONNECTED ─► LOGON_SENT ─► LOGGED_ON ◄─► RESENDING
                 ▲                                                       │
                 └──────────────── LOGOUT_SENT ◄─────────────────────────┘        STOPPED
```

`FixSession` implements the session-level protocol: Logon and Logout, Heartbeat and
TestRequest, gap detection with ResendRequest (one open-ended request per gap; the messages
that arrive ahead of the expected number are dropped and taken from the peer's resend, except
a ResendRequest, which is answered at once, and a Logout, which ends the session, neither
moving the expected number; a request that brings nothing for a heartbeat interval is sent
again from the number then expected), replay of its own outbound messages from the
`LogStore` on a peer's ResendRequest (in MsgSeqNum order: application messages resent with
PossDupFlag and OrigSendingTime, each run of administrative messages replaced by a gap fill
whose NewSeqNo is the next number; journal entries from before the last sequence reset are
left out; resends and gap fills are not journalled; a resend that fills the ring pauses and
continues after the next drain),
SequenceReset, session-level Reject, CompID validation, and the reset options
(`reset-on-logon`, `reset-on-logout`, `reset-on-disconnect`). Sequence numbers are recovered
from the journal on start. An acceptor takes the heartbeat interval from the initiator's Logon
and confirms it in its own. A message numbered below the expected one without PossDupFlag ends
the session with a Logout that says so. A Logon for an acceptor session that already has a
connection is refused: the new connection is closed without an answer and the session keeps
the one it has (a counterparty whose old connection is dead gets in once the heartbeat timeout
has closed that one). Application code registers a `MessageListener` and a
`SessionStateListener`; the listener is also handed administrative messages, and can refuse a
message with `rejectMessage` (session-level Reject) or `businessReject` (BusinessMessageReject).

**Engine.** `FixEngine` creates sessions from config, connects initiators and reconnects them,
and starts acceptors. A one-thread scheduler checks heartbeats and reconnects every second and,
when no `SessionScheduler` component is present, session schedules and end-of-day events.
`connect(sessionId)` marks an initiator as meant to be connected: from then on, when it drops
(counterparty close or Logout, protocol error, heartbeat timeout) or a connect fails, the
scheduler reconnects it no sooner than `reconnect-interval` seconds after it went down and at
most `max-reconnect-attempts` times in a row (-1 unlimited, 0 never; the count starts again at
each logon). `disconnect` and `logout` called by the application, the end of a schedule and
engine stop take it down for good until `connect` is called again. The interval is measured on
the one-second tick, so a reconnect comes up to a second late. Several
acceptor sessions can share a port: `MultiSessionAcceptorHandler` holds a new connection as
pending until its Logon arrives, then routes it to the session whose CompIDs match.

**Dictionary.** `protocols/fix/dictionary` loads FIX data dictionaries (`FixDictionary`) and
generates simplified dictionary XML from the FIX Repository (`FixDictionaryGenerator`;
`tools/generate-fix-dictionary.py` is a companion script).

### 6.2 OUCH

`OuchMessage` is a flyweight with `wrapForReading` and `wrapForWriting`; fields are
fixed-offset, big-endian, alpha fields space-padded. Versions 4.2 and 5.0 have separate
message classes under `v42/` and `v50/` (5.0 adds optional appendages and replaces the order
token with a numeric UserRefNum), chosen through `OuchVersion` and a per-version message
factory. `OuchSession.tryClaim(EnterOrderMessage.class)` returns the right flyweight wrapped
over a ring claim, and `commit` sends it. Listener callbacks are version-specific where the
message layouts differ.

### 6.3 SBE-based protocols: iLink 3, Optiq, Pillar

`protocols/sbe/message` provides the base flyweight (`SbeMessage` with the 8-byte SBE header:
block length, template id, schema id, version), repeating groups, variable-length data, a
message pool and a factory interface. `protocols/sbe/engine` provides `SbeEngine` and
`SbeSession`, which implement connection handling, the claim/commit send path, framing hooks
and the common negotiate/establish state machine:

```
CREATED ─► CONNECTING ─► CONNECTED ─► NEGOTIATING ─► ESTABLISHING ─► ESTABLISHED
                                                        ─► TERMINATING ─► TERMINATED
```

A concrete protocol supplies its message classes, its framing
(`getExpectedMessageLength`) and its handshake: iLink 3 with Negotiate/Establish and a
2-byte length prefix, Optiq with its OEG logon, Pillar with its 4-byte header and
stream-based login. Pillar is not SBE on the wire but reuses the same base classes.

### 6.4 Adding a protocol

Create `message` and `engine` modules following the split above, implement `NetworkHandler` in
the session, send through `TcpChannel`'s claim/commit, add a `ComponentFactory` and a
`components` entry, and adapt the session to `ManagedSession`. Section 10 of
`docs/PROTOCOL_ARCHITECTURE.md` has the full checklist and code templates.

## 7. Persistence

### 7.1 The journal

`LogStore` is a protocol-agnostic journal of messages. An entry is a timestamp, a direction
(inbound or outbound), a sequence number, optional metadata and the raw message bytes. Entries
are grouped into **streams**, one per session, created on first write. `persistence.store-type`
selects the implementation:

| Store type | Class | Description |
|------------|-------|-------------|
| `chronicle` (default) | `ChronicleLogStore` | One Chronicle Queue directory per stream, entries written through the raw `Bytes` API |
| `memory-mapped` | `MemoryMappedLogStore` | One memory-mapped file per stream, no Chronicle dependency |
| `aeron` | `AeronLogStore` | A local Chronicle store plus replication to remote stores |

Persistence is not optional decoration for FIX: the journal is what a session reads to recover
its sequence numbers after a restart and to answer a ResendRequest.

**Single writer per stream.** Both directions are written on the event-loop thread: inbound in
the read callback, outbound from `OutgoingMessageListener` during the ring drain. That is why
outbound journaling hangs off the drain and not off `commitMessage`, which may run on any
thread.

**Pretouch.** Writing to a memory-mapped journal takes a page fault for each new 4 KB page,
on the event loop. `ChronicleLogStore` runs a background thread that keeps
`persistence.pretouch-ahead` bytes faulted in ahead of the write position
(`pretouch-interval-ms` sets how often).

**Lookup by sequence number.** `ChronicleLogStore` keeps a `SequenceIndex` per stream and
direction, in memory: a checkpoint (sequence number, queue index) for every 256th entry and
for the first entry after each point where the numbers go down, which is where a sequence
reset started a new numbering. It is built in the pass over the journal the store already
makes when it opens a stream, and updated by each write (a few field writes; an array store
every 256th entry). A replay of one direction's sequence range seeks to the last checkpoint
below the range in each numbering and stops at the first number past it, so a ResendRequest
reads a few hundred entries however long the journal is, and `getLatest` (sequence recovery
at start) reads one. A store that only reads a journal written by another process indexes
what was appended since its last look before each lookup. If the numbers go down so often
that the index would pass a million checkpoints, it stops and lookups read the whole stream
as before.

Per-session switches: `log-messages` turns journaling on or off; `trace-messages` (defaults to
`log-messages`) additionally prints each message to the application log, which is far more
expensive and is off in latency runs.

**Reading.** `LogReader` tails one stream; the all-streams readers merge streams by timestamp.
A `Decoder` per stream (`FIXDecoder`, `OuchDecoder`) turns raw bytes into something readable.
The `LogViewer` CLI (`persistence/CLI.md`) lists, shows, searches, tails and exports journals
offline and detects which store type a directory holds.

### 7.2 Aeron replication

```
engine host                                              store host
┌───────────────────────────────┐   Aeron UDP            ┌─────────────────────────┐
│ AeronLogStore                 │   data stream 1    ──► │ AeronRemoteStore        │
│   1. write local Chronicle    │   control stream 10 ─► │   poll data + control   │
│   2. publish entry (no wait)  │   replay stream 20 ◄── │   write Chronicle       │
│   reads: local store only     │                        │   ReplayHandler         │
└───────────────────────────────┘                        └─────────────────────────┘
```

The write path stays local and fast: the entry goes to the local Chronicle store, is encoded
and offered to Aeron if the remote store is *live*, and the call returns without waiting for
the remote side. Replication is asynchronous, so the remote store can trail the engine.

**Catch-up by entry count.** The remote store's copy of a stream is always the first *n*
entries of the engine's journal, and catch-up keeps it so. A store that may be behind (the
engine has just started, the connection came up, a publish failed on back pressure or no
connection, or the store restarted) is taken out of live: nothing is published to it. The
engine's catch-up thread sends a position request on the data stream, behind everything
published before; the store answers on the replay stream with the number of entries it holds
per stream; the engine sends each stream's journal from that entry on, stops the writer for
an instant to send the last few, and turns live back on. Counts, not sequence numbers,
because a session's two directions are at different numbers and the numbers start again at a
reset. A store takes no entries from a configured engine until that engine has asked for
positions in the store's current run, and tells it to ask (CATCH_UP_REQUEST): an engine that
did not notice the store restarting would otherwise leave a hole. Restarting either side
therefore neither repeats nor skips entries. Engine and store must run the same version of
this exchange: an engine waits, unpublished, for a store that does not answer.

The write path's part of this is two flag writes around each write (`writing`) and a read of
the subscriber's live flag; the hand-over between the writing thread and the catch-up thread
uses those flags, not a lock.

An engine that starts with an empty local store asks the remote store to replay its streams
(recovery). Streams on the remote side are prefixed with a publisher id so
several engines can share one store. `StoreValidator` compares a local and a remote store
entry by entry, and `scripts/test/run-aeron-replication-test.sh` runs that check end to end.

### 7.3 MCP server

`mcp-server` opens the journals read-only and exposes three tools over MCP and over plain
REST (`POST /api/tools/...`): `list_streams`, `query_fix_messages` and `get_session_status`
(logons, logouts, counts, sequence gaps). A `BackgroundIndexer` tails the streams into a
RocksDB `SecondaryIndex` keyed by field value (ClOrdID, Symbol, OrderID and others), so
queries on those fields do not scan the journal. OmniView's chat agent is its main client.

## 8. Session management, scheduling, admin and metrics

**SessionManagementService** (`config/session/`) is the cross-protocol registry. Each engine
registers its sessions wrapped as `ManagedSession` (id, protocol, connection state, sequence
numbers, enable/disable). Everything outside the engines works against this interface and
never against a protocol's session class, which is how one admin API and one UI serve five
protocols.

**SessionScheduler** (`config/schedule/`) holds named schedules (time windows with a time
zone, plus a reset schedule), associates sessions with them, and emits start, end and reset
events on the `ClockProvider`'s clock. Engines listen and connect, disconnect or reset
sessions.

**Admin API** (`admin/`, Javalin, default port 8080, context path `/api`):

| Endpoint | Purpose |
|----------|---------|
| `GET /api/sessions`, `/{id}`, `/stats`, `/connected`, `/logged-on`, `/protocol/{type}` | Inspect sessions |
| `POST /api/sessions/{id}/enable`, `/disable`, `/enable-all`, `/disable-all` | Control sessions |
| `PUT /api/sessions/{id}/sequence` | Set sequence numbers |
| `WS /ws/sessions` | Push of session state changes |
| `GET /api/metrics` | Prometheus scrape (registered by the metrics component) |

Modules and applications add routes through `RouteProvider`: the simulator's `/api/orders`
(inspect, fill, partial-fill, reject, cancel an order by hand in demo mode), the sample
initiator's order routes, the Aeron store's `/status`, `/publishers` and `/streams`.

**Metrics** (`metrics/`). `MetricsComponent` wraps a Micrometer `PrometheusMeterRegistry` with
the JVM binders. An aggregate session binder is registered; binders for the event loop, the network and
persistence exist but nothing registers them yet (`docs/METRICS_WIRING_DESIGN.md`). The FIX
session adds counters for messages sent and received, sequence gaps, resend requests, failed
ring claims and read-cap hits. Counters on the hot path are plain increments on pre-registered
meters.

## 9. Applications

**Exchange simulator** (`apps/exchange-simulator`). One process accepts orders on all five
protocols (FIX 9876, OUCH 9200/9201, iLink 3 9300, Optiq 9400, Pillar 9500 by default). Each
protocol has three small classes around a shared core:

```
protocol message ─► XxxProtocolHandler ─► XxxOrderAdapter ─► Order ─► OrderBook
                                                              │
                                                         FillEngine (rules)
                                                              │
                          protocol reply ◄─ XxxResponseSender ◄┘ FillDecision
```

The core (`exchange-simulator-core`) is a protocol-neutral `Order`, a `DefaultOrderBook`
sized up front so its maps never grow on the event loop, and a `RuleBasedFillEngine` whose
`SymbolFillRule`s come from `fill-engine.rules` (symbol pattern, fill probability,
partial-fill probability). The `NOFILL*` rule acknowledges without filling, which the latency
test relies on. Demo mode (`demo.enabled`) records orders in a `DemoOrderTracker` and exposes
the manual order routes for OmniView; it is switched off for latency runs because it adds work
on the event loop.

**Sample applications** (`apps/*-samples`). An initiator and an acceptor per protocol, built
on `ApplicationBase`. `fix-samples` is the fullest: interactive, auto and latency modes for
the initiator, plus the configs used by the test scripts.

**OmniView** (`omniview`). A React single-page application served by an embedded Jetty server
(`OmniViewServer`). The back end stores the list of monitored applications in a JSON file
(`AppConfigService`), proxies REST and WebSocket traffic to each engine's admin API
(`WebSocketProxySession`), and hosts a chat endpoint (`ChatService`) that streams a Claude API
conversation and lets the model call the MCP server's tools to answer questions about message
flow. The front end has a dashboard of application cards, per-application session tables with
enable/disable actions, order panels for the simulator and initiator, an Aeron stores page and
the chat page.

**Aeron remote store** and **log viewer** are distribution packages around classes in the
persistence modules.

## 10. Threading model and hot-path rules

| Thread | Does | Notes |
|--------|------|-------|
| `NetworkIO-*` event loop | All socket reads and writes, protocol decode, session logic, application listeners, journal writes | One per `NetworkEventLoop`; pinned and busy-spinning in latency setups |
| Application threads | Claim, encode, commit | Any number; the ring serialises them |
| Engine scheduler | Heartbeat checks, schedules, end-of-day | One per engine, once a second |
| `chronicle-pretouch` | Faults journal pages in ahead of the writer | Background |
| Aeron catch-up, admin (Jetty), metrics | Replication catch-up, REST/WebSocket, scrapes | Off the message path |

Because listeners run on the event loop, application code in a callback must be short and
non-blocking; anything slow belongs on another thread, which then sends through the ring.

The rules the hot path is held to, each traced to a measurement in
`docs/latency-baseline.md`:

- **No allocation per message, and none per loop iteration.** Flyweights, one reused incoming
  message per session, thread-local outgoing wrappers, interned MsgTypes, array-based listener lists,
  garbage-free selector polling. A busy-spin loop runs millions of iterations a second, so
  even one iterator per pass becomes a steady stream of young collections.
- **No hand-off between threads where one thread can do the work.** Replies committed in a
  read callback are written inside the commit; the latency sender runs as the loop task.
- **No system call that is not a read or a write.** Selector wakeups are skipped when the loop
  cannot be blocked.
- **Bounded work per read.** The FIX read cap limits how many messages are processed before
  replies are flushed.
- **Nothing on the loop that can stall.** Maps are pre-sized, buffers never grow, journal
  pages are pretouched, tracing to the log is off.

New event-loop code should be checked with JFR allocation sampling: the `NetworkIO-*` thread
should show no allocation per spin.

## 11. Testing and latency measurement

| Layer | Where | What it covers |
|-------|-------|----------------|
| Unit tests | `src/test` in most modules (`mvn test`) | Codecs, the event loop (including a fake transport and a fake F-Stack), stores, Aeron codecs and replication, fill rules, allocation per order |
| Session tests | `protocols/fix/session-tester`, `scripts/test/run-session-test.sh` | About forty scenarios run with this engine against the sample acceptor: logon/logout, gaps, resend, resets, reconnects, validation, backpressure; text, JSON or HTML report |
| Reference tests | `protocols/fix/reference-tester`, `scripts/test/run-reference-test.sh` | QuickFIX/J as the counterparty, to check interoperability with an independent implementation |
| Replication tests | `scripts/test/run-aeron-replication-test.sh` | The same suites with the Aeron store, then `StoreValidator` |
| Micro-benchmarks | `benchmarks` (JMH, `-Pbenchmarks`) | Reader, field access, outgoing encode, SendingTime |
| Latency tests | `scripts/test/run-latency-test.sh`, `run-ouch-latency-test*.sh` | Round trip on one machine |
| AWS latency test | `scripts/deploy/run-aws-latency-test.sh`, the `/aws-latency-test` skill | Round trip between two hosts, with a network baseline |

**How latency is measured.** `LatencyTestRunner` sends NewOrderSingles at a fixed rate after a
warmup and times each order to its ExecutionReport. It reports the round trip from the actual
send and from the intended send (the scheduled time, which corrects for coordinated omission),
both as HdrHistogram percentiles. `--stages` turns on `StageTimingRecorder`, which stamps each
message at claim, commit, prepared, drain, before-write and written on the send side and at
read, framed, parsed, dispatch and done on the receive side, so a regression can be located in
a stage.

On AWS the same run is put next to a `sockperf` TCP ping-pong between the same hosts, and
`scripts/deploy/dpdk/run-dpdk-floor.sh` measures a raw DPDK UDP ping-pong and an F-Stack TCP
echo without a JVM. Subtracting these separates network, TCP stack and engine time. Host
checks sample the event-loop thread during the run (affinity, busy-spin CPU share, core
isolation, interrupts) and fail the run if the thread left its core. Each run is appended to
`docs/latency-history.jsonl` with its commit, instance type and options.

Representative results, FIX round trip at 1,000 orders/s with persistence on (from
`docs/latency-baseline.md`):

| Stack | Transport | p50 | p99 |
|-------|-----------|----:|----:|
| c6in.2xlarge | kernel | 45.8 µs | 62 µs |
| c6in.2xlarge | F-Stack | 40.0 µs | 46.7 µs |
| m8azn.metal-12xl | kernel | 34–38 µs | 39–43 µs |
| m8azn.metal-12xl | F-Stack | 27.6 µs | 31 µs |

On c6in.2xlarge the split at p50 was about 22.7 µs network, 11 µs F-Stack TCP and 7.5 µs for
the two engines together.

## 12. Build, deployment and operations

**Build.** `mvn install -DskipTests` builds every module; applications are shaded into uber
jars and assembled into `-dist.tar.gz`/`.zip` packages with start scripts and config.
OmniView's Maven build also runs the front-end build (`-Pskip-frontend` reuses an existing
one). Chronicle Queue on a current JDK needs a set of `--add-opens`/`--add-exports` flags; the
scripts carry them.

**CI** (`.github/workflows/`). `ci.yml` runs `mvn verify`, then builds the uber jars and runs
the reference, session and Aeron replication suites. `release.yml` handles releases and
`claude.yml` lets Claude respond to `@claude` mentions in issues and pull requests.

**AWS** (`infrastructure/terraform`). One VPC with a public and a private subnet:

| Host | Subnet | Runs |
|------|--------|------|
| Monitoring / bastion | public | OmniView, Prometheus, Grafana, Alertmanager (Docker Compose) |
| FIX host | private | Exchange simulator |
| OUCH host | private | FIX initiator |
| Aeron host | private | Aeron remote store, MCP server (reads that store's journal) |

The trading hosts isolate one core and its hyperthread sibling for the event loop at first
boot (`scripts/deploy/latency-host-tuning.sh`). `scripts/deploy/deploy-pipeline.sh` runs
build, upload to S3, deploy, restart and validate, and each step also exists as its own
script. Services are systemd units started in dependency order: Aeron store, MCP server,
exchange simulator, FIX initiator, OmniView, monitoring.

**Monitoring.** Prometheus scrapes `/api/metrics` on each engine; Grafana dashboards and
alert rules are in `infrastructure/docker`. `docs/AWS_MONITORING_SETUP.md` covers the setup.

## 13. Known gaps and documentation notes

Found while reviewing the code against the documents. None of these change the design
described above.

**Implementation gaps**

- **OUCH has no SoupBinTCP login.** `OuchSession.sendLogin()` moves an initiator straight to
  `LOGGED_IN`, and an acceptor does the same on the first bytes it receives. The code comments
  mark this as a simplification.
- **Only the Chronicle journal looks entries up by sequence number.** `MemoryMappedLogStore`
  (the legacy `FixEngine(EngineConfig)` path) still reads a stream from its start for a
  sequence range and for the latest entry, and so does `ChronicleLogStore` for a replay of
  both directions at once, by time, or after its index overflowed.
- **The F-Stack transport is never shut down** (F-Stack's shutdown path double-frees), needs
  root, and does not support TLS. It is a measured experiment, not a default.
- **Test coverage is uneven.** FIX, network and persistence have unit tests; the OUCH and SBE
  modules have no `src/test` and are covered only through the simulator and samples.
- **Aeron replication is asynchronous.** An engine host lost before its entries were published
  loses them from the remote store.
- **Aeron catch-up assumes one journal per publisher id.** If an engine's local journal is
  wiped while the store keeps its copy, the store holds more than the engine and nothing is
  sent until the engine has written past that count; the engine logs it and should recover
  from the store first. The catch-up thread and `ReplayClient` both read the engine's
  replay subscription; `ReplayClient.pollLock()` keeps the catch-up thread off it for the
  length of a recovery, so a position response that arrives meanwhile is dropped and asked
  for again two seconds later.
- **Engine and remote store must run the same catch-up protocol.** Position request and
  response (message types 10 and 11) have no version negotiation: a new engine waits
  unpublished, warning every 10 seconds, for a store that does not answer, and a new store
  refuses a configured engine's entries until it has asked. Upgrade both together. The cost
  of the hand-over flags on the write path (two writes and one read per journal write) has
  not been measured on AWS.
- **Session fixes are FIX only.** Reconnection, duplicate-logon refusal and the resend rework
  have no counterpart in iLink 3, Optiq and Pillar, whose `sendHeartbeats()` also has no
  caller.
- **The exchange simulator ignores unsupported application message types.** The sample
  acceptor answers them with a BusinessMessageReject.
- **The sample acceptor is a test counterparty, not an order book.** What it answers is
  fixed by the order: a non-positive OrderQty is rejected, a `NOFILL*` symbol rests, a
  `PARTIAL*` symbol is filled in two halves, any other symbol in one (`--fill-rate`, 1.0 by
  default, makes that last case random), and a cancel or replace of an order it never
  received gets an OrderCancelReject. It keeps no quantities or states, so it still cancels
  an order it has filled; order-lifecycle rules belong to the exchange simulator. Its fills
  carry ExecType 1 and 2 on every FIX version, where 4.4 and later use F (Trade).

**Documentation notes**

- `incoming_buffer.md` and `read_buffer_investigation.md` in the repository root are
  investigation notes, not descriptions of the current design.
- `docs/latency-baseline.md` is a chronological record; its early sections were measured on
  JDK 17 and on a laptop, and later sections supersede them.
- `docs/deployment-diagram.md` shows the addresses and instance ids of one past deployment.
