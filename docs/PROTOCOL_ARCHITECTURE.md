# Exchange Protocol Implementation Architecture

This document describes the architecture, design patterns, and code structure used to implement FIX and OUCH protocols in this ultra-low latency trading engine. Use this as a reference guide when implementing new exchange protocols.

## Table of Contents

1. [Overview](#1-overview)
2. [Module Structure](#2-module-structure)
3. [Message Encoding and Decoding](#3-message-encoding-and-decoding)
4. [Network Layer and Ring Buffers](#4-network-layer-and-ring-buffers)
5. [Session Management](#5-session-management)
   - [5.5 Centralized Session Management Service](#55-centralized-session-management-service)
   - [5.6 Session Schedule Association](#56-session-schedule-association)
   - [5.7 Multi-Session Port Sharing](#57-multi-session-port-sharing)
6. [Configuration Framework](#6-configuration-framework)
   - [6.1 Component Lifecycle](#61-component-lifecycle)
   - [6.2 LifeCycleComponent](#62-lifecyclecomponent)
   - [6.3 ComponentFactory Interface](#63-componentfactory-interface)
   - [6.4 Creating a ComponentFactory](#64-creating-a-componentfactory)
   - [6.5 Factory Naming Convention](#65-factory-naming-convention)
   - [6.6 ComponentProvider and Registry](#66-componentprovider-and-registry)
   - [6.7 Config-Driven Component Loading](#67-config-driven-component-loading)
   - [6.8 Application Lifecycle Hooks](#68-application-lifecycle-hooks)
   - [6.9 Configuration Loading](#69-configuration-loading)
   - [6.10 Complete Configuration Example](#610-complete-configuration-example)
   - [6.11 Creating a New Component](#611-creating-a-new-component)
   - [6.12 Base Components Configuration](#612-base-components-configuration)
7. [Admin API](#7-admin-api)
   - [7.1 REST API](#71-rest-api)
   - [7.2 WebSocket API](#72-websocket-api)
   - [7.3 Configuration](#73-configuration)
8. [Testing Infrastructure](#8-testing-infrastructure)
9. [Multi-Version Protocol Support](#9-multi-version-protocol-support)
10. [Creating a New Protocol](#10-creating-a-new-protocol)
11. [Performance Considerations](#11-performance-considerations)
12. [Metrics and Monitoring](#12-metrics-and-monitoring)
    - [12.1 Architecture](#121-architecture)
    - [12.2 Base Session Metrics (SbeSession / FixSession)](#122-base-session-metrics)
    - [12.3 Protocol-Specific Metrics](#123-protocol-specific-metrics)
    - [12.4 Hot-Path Rules](#124-hot-path-rules)
    - [12.5 Adding Metrics to a New Protocol](#125-adding-metrics-to-a-new-protocol)

---

## 1. Overview

### Design Goals

- **Ultra-low latency**: Sub-millisecond message processing
- **Zero-copy operations**: Minimize memory allocation and copying
- **Lock-free concurrency**: Use ring buffers for thread-safe message passing
- **Protocol flexibility**: Support multiple protocols and versions
- **High availability**: Component lifecycle with ACTIVE/STANDBY states
- **Self-testing**: Comprehensive test frameworks for protocol compliance

### Key Technologies

| Technology | Purpose |
|------------|---------|
| Agrona | Lock-free data structures (ring buffers, direct buffers) |
| Chronicle Queue | Memory-mapped persistence |
| Typesafe Config | HOCON configuration loading |
| JNA | CPU affinity for thread pinning |
| NIO Selector | Non-blocking I/O |

---

## 2. Module Structure

### 2.1 Directory Layout

```
connectivity/
├── pom.xml                          # Root POM with dependency management
├── config/                          # Configuration framework
│   └── src/main/java/com/omnibridge/config/
│       ├── ConfigLoader.java        # HOCON configuration loading
│       ├── Component.java           # Lifecycle interface
│       ├── provider/ComponentProvider.java # Dependency injection
│       ├── session/                 # Cross-protocol session management
│       └── schedule/                # Session scheduling
├── network/                         # Network I/O layer
│   └── src/main/java/com/omnibridge/network/
│       ├── NetworkEventLoop.java    # NIO event loop
│       ├── TcpChannel.java          # Per-connection channel with ring buffer
│       ├── TcpAcceptor.java         # Server socket acceptor
│       ├── Transport.java           # Transport seam (kernel NIO or a userspace stack)
│       └── NetworkHandler.java      # Callback interface
├── network-dpdk/                    # F-Stack (DPDK) transport (4.6)
├── persistence/                     # Message logging
│   └── src/main/java/com/omnibridge/persistence/
│       ├── LogStore.java            # Persistence interface
│       ├── LogEntry.java            # Message wrapper
│       ├── chronicle/ChronicleLogStore.java  # Chronicle Queue implementation (default)
│       └── memory/MemoryMappedLogStore.java  # Plain memory-mapped file implementation
├── persistence-aeron/               # AeronLogStore (local Chronicle + Aeron replication), AeronRemoteStore
├── admin/                           # REST + WebSocket admin API (7)
├── metrics/                         # Micrometer + Prometheus metrics (12)
├── protocols/
│   ├── fix/                         # FIX protocol implementation
│   │   ├── pom.xml                  # FIX parent POM
│   │   ├── dictionary/              # FIX data dictionary
│   │   ├── message/                 # Message encoding/decoding
│   │   ├── engine/                  # Session and engine
│   │   ├── session-tester/          # Self-testing framework
│   │   └── reference-tester/        # QuickFIX/J interop testing
│   ├── ouch/                        # OUCH protocol implementation
│   │   ├── pom.xml                  # OUCH parent POM
│   │   ├── message/                 # Message encoding/decoding
│   │   │   └── src/main/java/.../
│   │   │       ├── OuchMessage.java # Base message class
│   │   │       ├── OuchVersion.java # Version enum (V42, V50)
│   │   │       ├── v42/             # OUCH 4.2 messages
│   │   │       └── v50/             # OUCH 5.0 messages with appendages
│   │   └── engine/                  # Session and engine
│   └── sbe/                         # SBE base classes and SBE-based protocols
│       ├── pom.xml                  # SBE parent POM
│       ├── message/                 # Base message classes
│       │   └── src/main/java/.../
│       │       ├── SbeMessage.java      # Abstract base for SBE messages
│       │       ├── SbeMessageType.java  # Message type interface
│       │       ├── SbeSchema.java       # Schema metadata interface
│       │       ├── SbeMessagePool.java  # Thread-local message pooling
│       │       ├── SbeMessageReader.java # Message reader base
│       │       └── SbeMessageFactory.java # Factory interface
│       ├── engine/                  # Engine and session base classes
│       │   └── src/main/java/.../
│       │       ├── SbeEngine.java   # Abstract engine base
│       │       ├── session/
│       │       │   ├── SbeSession.java      # Abstract session base
│       │       │   └── SbeSessionState.java # Session state enum
│       │       └── config/
│       │           ├── SbeEngineConfig.java  # Engine config base
│       │           └── SbeSessionConfig.java # Session config base
│       ├── ilink3/                  # CME iLink 3 protocol
│       │   ├── pom.xml              # iLink 3 parent POM
│       │   ├── message/             # iLink 3 messages (schema 8/9)
│       │   │   └── src/main/java/.../
│       │   │       ├── ILink3Message.java   # Base with 2-byte framing
│       │   │       ├── session/     # Negotiate, Establish, Sequence
│       │   │       └── order/       # NewOrderSingle, ExecutionReport
│       │   └── engine/              # Session and engine
│       ├── optiq/                   # Euronext Optiq protocol
│       │   ├── pom.xml              # Optiq parent POM
│       │   ├── message/             # Optiq OEG messages
│       │   │   └── src/main/java/.../
│       │   │       ├── OptiqMessage.java    # Base class
│       │   │       ├── session/     # Logon, Logout, Heartbeat
│       │   │       └── order/       # NewOrder, ExecutionReport
│       │   └── engine/              # Session and engine
│       └── pillar/                  # NYSE Pillar protocol
│           ├── pom.xml              # Pillar parent POM
│           ├── message/             # Pillar binary messages
│           │   └── src/main/java/.../
│           │       ├── PillarMessage.java   # Base with 4-byte header, little-endian
│           │       ├── PillarMessageType.java # Message types enum
│           │       ├── session/     # Login, StreamAvail, Open, Heartbeat
│           │       └── order/       # NewOrder, ExecutionReport
│           └── engine/              # Session and engine
│               └── src/main/java/.../
│                   ├── PillarSession.java   # Stream-based session lifecycle
│                   ├── PillarEngine.java    # Engine for multiple sessions
│                   └── config/      # Session and engine config
├── apps/                            # Applications
│   ├── common/                      # ApplicationBase, base components.conf
│   ├── fix-samples/                 # FIX acceptor/initiator
│   ├── ouch-samples/                # OUCH acceptor/initiator
│   ├── ilink3-samples/              # CME iLink 3 acceptor/initiator
│   ├── optiq-samples/               # Euronext Optiq acceptor/initiator
│   ├── pillar-samples/              # NYSE Pillar acceptor/initiator
│   ├── exchange-simulator-core/     # Order book and fill engine
│   ├── exchange-simulator/          # Multi-protocol exchange simulator
│   ├── aeron-remote-store/          # Aeron remote store distribution
│   └── log-viewer/                  # Log viewer distribution
├── omniview/                        # Monitoring UI
├── mcp-server/                      # MCP server over the message journals
├── benchmarks/                      # JMH micro-benchmarks (-Pbenchmarks only)
├── build-tools/                     # Integration test runner
└── scripts/test/run-*.bat/.sh       # Test scripts
```

`docs/DESIGN.md` gives a shorter overview of every module and how they fit together.

### 2.2 Module Dependencies

```
                              ┌─────────┐
                              │ config  │
                              └────┬────┘
                                   │
                    ┌──────────────┼──────────────┐
                    │              │              │
               ┌────▼────┐   ┌────▼────┐   ┌────▼─────┐
               │ network │   │ persist │   │ schedule │
               └────┬────┘   └────┬────┘   └────┬─────┘
                    │             │             │
                    └─────────────┼─────────────┘
                                  │
         ┌────────────────────────┼────────────────────────┐
         │              ┌─────────┴─────────┐              │
         │              │    protocols/     │              │
   ┌─────▼─────┐  ┌─────▼─────┐       ┌─────▼─────┐        │
   │   fix/    │  │   ouch/   │       │   sbe/    │        │
   │  message  │  │  message  │       │  message  │        │
   └─────┬─────┘  └─────┬─────┘       └─────┬─────┘        │
         │              │                   │              │
   ┌─────▼─────┐  ┌─────▼─────┐       ┌─────▼─────┐        │
   │   fix/    │  │   ouch/   │       │   sbe/    │        │
   │  engine   │  │  engine   │       │  engine   │        │
   └─────┬─────┘  └─────┬─────┘       └─────┬─────┘        │
         │              │        ┌──────────┼──────────┐   │
         │              │        │          │          │   │
         │              │  ┌─────▼───┐ ┌────▼────┐ ┌───▼───┤
         │              │  │ ilink3  │ │  optiq  │ │pillar │
         │              │  └─────┬───┘ └────┬────┘ └───┬───┘
         │              │        │          │          │
   ┌─────▼─────┐  ┌─────▼─────┐  │          │          │
   │fix-samples│  │ouch-samples│ ▼          ▼          ▼
   └───────────┘  └───────────┘  (sample apps for each)
```

### 2.3 Maven Module Configuration

Each protocol follows this pattern:

```xml
<!-- Protocol parent POM (e.g., fix/pom.xml) -->
<project>
    <parent>
        <groupId>com.omnibridge</groupId>
        <artifactId>connectivity</artifactId>
    </parent>
    <artifactId>fix</artifactId>
    <packaging>pom</packaging>
    <modules>
        <module>message</module>
        <module>engine</module>
        <module>session-tester</module>
        <module>reference-tester</module>
    </modules>
</project>
```

---

## 3. Message Encoding and Decoding

### 3.1 Zero-Copy Flyweight Pattern

All message classes use the flyweight pattern to wrap raw byte buffers without copying:

```java
public abstract class OuchMessage {
    protected DirectBuffer buffer;
    protected int offset;
    protected int length;

    // Wrap existing buffer for reading (no copy)
    public OuchMessage wrapForReading(DirectBuffer buffer, int offset, int length) {
        this.buffer = buffer;
        this.offset = offset;
        this.length = length;
        return this;
    }

    // Wrap buffer region for writing
    public OuchMessage wrapForWriting(MutableDirectBuffer buffer, int offset,
                                       int maxLength, int claimIndex) {
        this.buffer = buffer;
        this.offset = offset;
        this.length = maxLength;
        this.claimIndex = claimIndex;
        return this;
    }
}
```

### 3.2 Field Access Methods

For fixed-width binary protocols, define field offsets as constants:

```java
public class V42EnterOrderMessage extends OuchMessage {
    // Field offsets
    public static final int MSG_TYPE_OFFSET = 0;
    public static final int ORDER_TOKEN_OFFSET = 1;
    public static final int ORDER_TOKEN_LENGTH = 14;
    public static final int SIDE_OFFSET = 15;
    public static final int SHARES_OFFSET = 16;
    public static final int SYMBOL_OFFSET = 20;
    public static final int SYMBOL_LENGTH = 8;
    public static final int PRICE_OFFSET = 28;

    public static final int MESSAGE_LENGTH = 48;

    // Getters read directly from buffer
    public String getOrderToken() {
        return getAlpha(ORDER_TOKEN_OFFSET, ORDER_TOKEN_LENGTH);
    }

    public int getShares() {
        return buffer.getInt(offset + SHARES_OFFSET, ByteOrder.BIG_ENDIAN);
    }

    // Setters write directly to buffer
    public V42EnterOrderMessage setShares(int shares) {
        ((MutableDirectBuffer) buffer).putInt(
            offset + SHARES_OFFSET, shares, ByteOrder.BIG_ENDIAN);
        return this;
    }
}
```

### 3.3 Base Class Helper Methods

The base message class provides common encoding/decoding utilities:

```java
public abstract class OuchMessage {
    // Reading helpers
    protected int getInt(int fieldOffset) {
        return buffer.getInt(offset + fieldOffset, ByteOrder.BIG_ENDIAN);
    }

    protected long getLong(int fieldOffset) {
        return buffer.getLong(offset + fieldOffset, ByteOrder.BIG_ENDIAN);
    }

    protected char getChar(int fieldOffset) {
        return (char) buffer.getByte(offset + fieldOffset);
    }

    protected String getAlpha(int fieldOffset, int length) {
        byte[] bytes = new byte[length];
        buffer.getBytes(offset + fieldOffset, bytes);
        return new String(bytes, StandardCharsets.US_ASCII).trim();
    }

    protected long getPrice(int fieldOffset) {
        // Price in 1/10000 units
        return buffer.getInt(offset + fieldOffset, ByteOrder.BIG_ENDIAN);
    }

    // Writing helpers
    protected void putInt(int fieldOffset, int value) {
        ((MutableDirectBuffer) buffer).putInt(
            offset + fieldOffset, value, ByteOrder.BIG_ENDIAN);
    }

    protected void putAlpha(int fieldOffset, String value, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) ' ');  // Pad with spaces
        byte[] valueBytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(valueBytes, 0, bytes, 0,
            Math.min(valueBytes.length, length));
        ((MutableDirectBuffer) buffer).putBytes(offset + fieldOffset, bytes);
    }

    protected void putChar(int fieldOffset, char value) {
        ((MutableDirectBuffer) buffer).putByte(offset + fieldOffset, (byte) value);
    }
}
```

### 3.4 Message Reader (Incoming)

Create a reader class that parses incoming messages:

```java
public class V42MessageReader {
    // Flyweight instances for zero-allocation parsing
    private final V42EnterOrderMessage enterOrder = new V42EnterOrderMessage();
    private final V42OrderAcceptedMessage orderAccepted = new V42OrderAcceptedMessage();
    // ... other message types

    public OuchMessage read(DirectBuffer buffer, int offset, int length) {
        byte typeCode = buffer.getByte(offset);
        OuchMessageType type = OuchMessageType.fromCode(typeCode);

        OuchMessage message = switch (type) {
            case ENTER_ORDER -> enterOrder;
            case ORDER_ACCEPTED -> orderAccepted;
            // ... other types
            default -> null;
        };

        if (message != null) {
            message.wrapForReading(buffer, offset, length);
        }
        return message;
    }

    public OuchMessageType peekType(DirectBuffer buffer, int offset) {
        return OuchMessageType.fromCode(buffer.getByte(offset));
    }

    public int getExpectedLength(OuchMessageType type) {
        return switch (type) {
            case ENTER_ORDER -> V42EnterOrderMessage.MESSAGE_LENGTH;
            case ORDER_ACCEPTED -> V42OrderAcceptedMessage.MESSAGE_LENGTH;
            // ...
        };
    }
}
```

### 3.5 Message Pool

Use object pooling to reduce GC pressure:

```java
public class V42MessagePool {
    // Thread-local for thread safety without locks
    private static final ThreadLocal<V42MessagePool> THREAD_LOCAL =
        ThreadLocal.withInitial(V42MessagePool::new);

    // Pre-allocated instances
    private final V42EnterOrderMessage enterOrder = new V42EnterOrderMessage();
    private final V42OrderAcceptedMessage orderAccepted = new V42OrderAcceptedMessage();

    public static V42MessagePool get() {
        return THREAD_LOCAL.get();
    }

    @SuppressWarnings("unchecked")
    public <T extends OuchMessage> T getMessage(Class<T> messageClass) {
        OuchMessage msg = getMessageInstance(messageClass);
        msg.reset();
        return (T) msg;
    }

    private OuchMessage getMessageInstance(Class<?> clazz) {
        if (clazz == V42EnterOrderMessage.class) return enterOrder;
        if (clazz == V42OrderAcceptedMessage.class) return orderAccepted;
        throw new IllegalArgumentException("Unknown message class: " + clazz);
    }
}
```

### 3.6 Message Factory

Create a factory that abstracts version differences:

```java
public interface OuchMessageFactory {
    OuchVersion getVersion();
    OuchMessage getMessage(OuchMessageType type);
    <T extends OuchMessage> T getMessage(Class<T> messageClass);
    OuchMessage readMessage(DirectBuffer buffer, int offset, int length);
    int getExpectedLength(OuchMessageType type);
    void release(OuchMessage message);
}

public class V42MessageFactory implements OuchMessageFactory {
    private final V42MessagePool pool = new V42MessagePool();
    private final V42MessageReader reader = new V42MessageReader();

    @Override
    public OuchVersion getVersion() {
        return OuchVersion.V42;
    }

    @Override
    public OuchMessage readMessage(DirectBuffer buffer, int offset, int length) {
        return reader.read(buffer, offset, length);
    }
}
```

---

## 4. Network Layer and Ring Buffers

### 4.1 TCP Channel Ring Buffer

Each TCP connection has a dedicated ring buffer for outgoing messages:

```java
public class TcpChannel {
    private final ManyToOneRingBuffer ringBuffer;
    private final AtomicBuffer ringBufferBacking;
    private static final int RING_BUFFER_CAPACITY = 1024 * 1024; // 1MB

    public TcpChannel(SocketChannel socket) {
        // Allocate ring buffer backing store
        this.ringBufferBacking = new UnsafeBuffer(
            ByteBuffer.allocateDirect(RING_BUFFER_CAPACITY +
                RingBufferDescriptor.TRAILER_LENGTH));
        this.ringBuffer = new ManyToOneRingBuffer(ringBufferBacking);
    }

    /**
     * Try to claim space in the ring buffer for a message.
     * @return claim index if successful, -1 if buffer full
     */
    public int tryClaim(int length) {
        return ringBuffer.tryClaim(MSG_TYPE_ID, length);
    }

    /**
     * Get the buffer to write the message into.
     */
    public MutableDirectBuffer buffer() {
        return ringBuffer.buffer();
    }

    /**
     * Commit the claimed message for sending.
     */
    public void commit(int index) {
        ringBuffer.commit(index);
        if (eventLoop.writesOnCommit()) {
            // On the loop thread: drain now (this message and any committed ahead of it)
            writeOnCommit();
        } else {
            // Wake the selector only if the loop may be blocked in select()
            // (not busy-spinning, and not called on the loop thread)
            eventLoop.wakeup();
        }
    }

    /**
     * Abort a claim without sending.
     */
    public void abort(int index) {
        ringBuffer.abort(index);
    }
}
```

### 4.2 Draining Ring Buffer to Socket

The event loop drains ring buffers to sockets:

```java
public class TcpChannel {
    /**
     * Drain pending messages from ring buffer to socket.
     * Called by event loop on OP_WRITE or after message commit.
     */
    public int drainRingBufferToSocket() {
        int bytesWritten = 0;

        // Read all available messages
        ringBuffer.read((msgTypeId, buffer, offset, length) -> {
            try {
                // Zero-copy write directly from ring buffer
                ByteBuffer view = getDirectByteBufferView(buffer, offset, length);
                int written = socketChannel.write(view);
                return written == length;
            } catch (IOException e) {
                return false;
            }
        });

        return bytesWritten;
    }

    // Create a view into the ring buffer without copying
    private ByteBuffer getDirectByteBufferView(AtomicBuffer buffer,
                                                int offset, int length) {
        ByteBuffer bb = buffer.byteBuffer();
        bb.limit(offset + length);
        bb.position(offset);
        return bb.slice();
    }
}
```

A handler that could not claim ring space registers `TcpChannel.setDrainListener(Runnable)`:
the task runs on the event loop thread at the end of each drain by the loop, when the space
of the records just written is free again. `FixSession` uses it to continue the answer to a
ResendRequest that stopped on a full ring, and clears it when the answer is complete.

### 4.3 Network Event Loop

The event loop manages all I/O operations:

```java
public class NetworkEventLoop implements Runnable, Component {
    private final Selector selector;
    private final Map<SelectionKey, TcpChannel> channels = new ConcurrentHashMap<>();
    private volatile boolean running;
    private final boolean busySpinMode;

    @Override
    public void run() {
        while (running) {
            try {
                // Drain outgoing ring buffers first
                drainAllRingBuffers();

                // Select for I/O events
                int selected = busySpinMode ?
                    selector.selectNow() :
                    selector.select(selectTimeoutMs);

                if (selected > 0) {
                    processSelectedKeys();
                }

                // Drain again after processing
                drainAllRingBuffers();

                // Execute queued tasks
                runPendingTasks();
            } catch (IOException e) {
                handleError(e);
            }
        }
    }

    private void drainAllRingBuffers() {
        for (TcpChannel channel : channels.values()) {
            channel.drainRingBufferToSocket();
        }
    }

    private void processSelectedKeys() {
        Set<SelectionKey> keys = selector.selectedKeys();
        for (SelectionKey key : keys) {
            if (key.isReadable()) {
                handleRead(key);
            }
            if (key.isWritable()) {
                handleWrite(key);
            }
            if (key.isConnectable()) {
                handleConnect(key);
            }
            if (key.isAcceptable()) {
                handleAccept(key);
            }
        }
        keys.clear();
    }
}
```

**The busy-spin loop must not allocate.** It runs millions of times a second, so even a small
iterator per pass becomes a young GC every second or so (each pause about 1 ms, on the critical
path of whatever order is in flight). Two rules follow from what JFR found:

- Ready keys are processed with `selector.selectNow(Consumer)`, which has no selected-key set or
  iterator to allocate.
- The drain loop does not iterate `selector.keys()` (in JDK 17 an unmodifiable view of a
  `ConcurrentHashMap` key set: two iterator objects per pass, twice per spin). It walks a
  `SelectionKey[]` snapshot instead, rebuilt only after this loop registers a channel or when the
  key set's size changes (cancelled keys leave it on the next select). Keys that became invalid
  in the meantime are skipped with `isValid()`, and attachments are read from the key on every
  pass, so `key.attach(...)` after connect needs no rebuild.

Check new event-loop code with JFR (`-XX:StartFlightRecording=settings=profile`, then
`jfr print --events jdk.ObjectAllocationSample`): the `NetworkIO-*` thread should show only
per-message allocation, not allocation per spin.

**Selector wakeups only when the loop may be blocked.** `TcpChannel.commit()` and
`NetworkEventLoop.execute()` go through `NetworkEventLoop.wakeup()` (package-private; a channel
learns its loop at registration). `Selector.wakeup()` is a system call (a pipe or eventfd write
under a lock), and it makes the next select return once more just to consume it, so it is skipped:

- when the loop busy-spins: `selectNow()` never blocks, and the next spin drains the ring;
- on the loop thread: the commit writes the ring itself (below), and the loop drains every ring
  after processing ready keys and after running queued tasks.

Otherwise (normal mode, another thread) the selector is woken as before, so a commit or task
reaches a loop blocked in `select(timeout)` at once. Code that commits from inside the drain
itself (a frame handler or outgoing listener) is not covered by the post-drain pass and would
wait for the next event or the select timeout; none does today. A channel without a loop (the
SSL wrapper, channels built by hand in tests) keeps the unconditional wakeup.
`NetworkEventLoopWakeupTest` counts the wakeups.

**Commits on the loop thread are written at once** (`network.write-on-loop-commit`, default true).
A reply built in a read callback (an ExecutionReport committed in the simulator's order handler,
a Heartbeat answering a TestRequest) used to wait in the ring until the callback, the rest of the
read and the loop iteration finished: 4.2 µs p50 for the simulator's acks on AWS. Now
`TcpChannel.commit()` on the loop thread drains the ring before it returns, through the same
`controlledRead` as the loop, so the message goes out in ring order behind anything committed
ahead of it (a claim still open on another thread holds it back; MsgSeqNum is stamped at drain, so
a write that bypassed the ring would reorder). It does nothing inside a drain (a commit from a
frame handler or written-frame listener is picked up by the running drain, which re-reads the
ring), nor while a partly written message waits for OP_WRITE, and a write error is left for the
loop's next drain to report and close the channel. Channels without a loop (the SSL wrappers)
are not affected. `NetworkEventLoopLoopCommitTest` covers the immediate write, ring order,
nesting, a full socket and the switch.

**A loop task** (`NetworkEventLoop.setLoopTask(Runnable)`) runs once per iteration on the loop
thread, after queued tasks and before the ring drain, in both loop modes. It is for work that must
happen on the loop at a time of its own choosing rather than in response to a socket event: the
latency runner's paced sender (8.3), which checks `System.nanoTime()` against the next order's due
time on every iteration and, when due, claims, encodes and commits it — written inside the
commit by the rule above, so there is no thread hand-off between the schedule and the socket. A
busy-spin iteration is well under a microsecond, so the send lands within that of its due time.
The task must return quickly (it holds up every channel on the loop), an exception in it is
logged and the loop goes on, and `null` removes it. `NetworkEventLoopLoopTaskTest`.

**Read sizing.** Before each read the loop asks the handler `getNumBytesToRead(channel)` and
limits the read to `min(that, free space in the channel's read buffer)`. FIX sessions return
their read cap (below); OUCH and SBE sessions still return the exact bytes their framing needs.
FIX used to ask for the 25 header bytes and then the rest of one message: two `read()` calls and
two select returns per message, with the message waiting a loop iteration in between.
`FixReader` frames any number of messages per `addData` and keeps a partial message for the next
one, so one read may now bring several messages and part of another.

**FIX read cap.** One read that brings N messages delays the first reply by about N times the
listener time (all N are processed before the loop drains their replies), so reads are capped:

```hocon
fix-engine {
  read-cap-bytes = 2048        # default; about ten NewOrderSingles
  sessions = [
    { session-id = "BULK", ..., read-cap-bytes = 16384 }   # per-session override
  ]
}
```

A read that returns exactly the cap ("cap hit": more data was probably waiting) is counted per
connection: `FixSession.getReadCapHits()` and the `omnibridge.network.read_cap_reached.total`
counter. The first hit on a connection logs one WARN; later ones are only counted, since a log
line per hit on the event loop would cost more than the read. At Logout or disconnect the session
logs `[<session>] read cap reached N times, cap 2048` to the `com.omnibridge.fix.engine.timing`
logger. `FixReader`'s buffer is sized to `max(64 KB, cap + max-message-length)`, so it never grows
on the event loop. `FixSessionReadCapTest` covers several messages and a partial one per read,
a burst larger than the cap, and the single WARN line.

### 4.4 Message Sending Pattern

The session layer uses this pattern to send messages:

```java
public class OuchSession {
    private final TcpChannel channel;
    private final OuchMessageFactory messageFactory;

    public String sendEnterOrder(Side side, String symbol, int shares, double price) {
        // 1. Get message from pool
        EnterOrderMessage msg = messageFactory.getMessage(EnterOrderMessage.class);

        // 2. Try to claim ring buffer space
        int claimIndex = channel.tryClaim(msg.getMessageLength());
        if (claimIndex < 0) {
            return null; // Buffer full
        }

        // 3. Wrap message around claimed buffer region
        msg.wrapForWriting(channel.buffer(),
                           ringBuffer.claimedOffset(claimIndex),
                           msg.getMessageLength(),
                           claimIndex);

        // 4. Populate message fields
        String token = generateOrderToken();
        msg.setOrderToken(token)
           .setSide(side)
           .setSymbol(symbol)
           .setShares(shares)
           .setPrice(price)
           .setDefaults();

        // 5. Commit message for sending
        channel.commit(claimIndex);

        return token;
    }
}
```

### 4.5 SSL/TLS Support

The network layer supports secure connections via SSL/TLS with the following components:

#### SslConfig

Holds SSL configuration parameters:

```java
SslConfig config = SslConfig.builder()
    .keyStorePath("/path/to/keystore.jks")
    .keyStorePassword("password")
    .trustStorePath("/path/to/truststore.jks")
    .trustStorePassword("password")
    .protocol("TLSv1.3")    // TLSv1.2, TLSv1.3
    .clientAuth(false)       // Require client certificate
    .hostnameVerification(true)
    .build();
```

#### SslTcpChannel

Wraps a SocketChannel with SSLEngine for non-blocking SSL operations:

```java
// SSL channel creation (done internally by NetworkEventLoop)
SslTcpChannel sslChannel = new SslTcpChannel(
    socketChannel,
    sslConfig.getSSLContext(),
    clientMode,      // true for initiator, false for acceptor
    hostname,        // SNI hostname
    readBufferSize,
    writeBufferSize
);

// Begin handshake
sslChannel.beginHandshake();

// Process handshake (called by event loop)
boolean complete = sslChannel.processHandshake();
```

#### Session Configuration

Enable SSL for FIX sessions via HOCON config:

```hocon
fix-engine {
  sessions = [
    {
      session-id = "FIX-SECURE"
      sender-comp-id = "CLIENT"
      target-comp-id = "EXCHANGE"
      host = "exchange.example.com"
      port = 9877
      initiator = true

      ssl {
        enabled = true
        protocol = "TLSv1.3"
        key-store-path = "/path/to/client-keystore.jks"
        key-store-password = "changeit"
        key-store-type = "JKS"          # or PKCS12
        trust-store-path = "/path/to/truststore.jks"
        trust-store-password = "changeit"
        client-auth = false
        hostname-verification = true
      }
    }
  ]
}
```

#### Programmatic Configuration

```java
SessionConfig config = SessionConfig.builder()
    .sessionName("FIX-SECURE")
    .senderCompId("CLIENT")
    .targetCompId("EXCHANGE")
    .host("exchange.example.com")
    .port(9877)
    .initiator()
    .sslConfig(SslConfig.builder()
        .keyStorePath("/path/to/keystore.jks")
        .keyStorePassword("password")
        .trustStorePath("/path/to/truststore.jks")
        .trustStorePassword("password")
        .build())
    .build();
```

### 4.6 Transport Seam

The event loop does not touch sockets or the selector itself. Everything below the ring
buffer goes through two interfaces in `com.omnibridge.network`, so the same loop, channel
and protocol engines run on the kernel's TCP (through NIO) or on a userspace stack:

```java
public interface Transport extends AutoCloseable {
    String name();                                   // "kernel", "fstack"
    void start(ReadyHandler handler);                // loop thread, after CPU affinity
    void run(BooleanSupplier iteration);             // call iteration until it returns false
    void poll(long timeoutMs);                       // 0: never block; >0: up to timeout; <0: until an event
    boolean supportsBlockingPoll();                  // false: the loop must busy-spin
    boolean opensOnLoopThread();                     // true: connect/listen run on the loop thread
    Endpoint connect(InetSocketAddress address);     // non-blocking; CONNECT signalled when done
    Endpoint listen(InetSocketAddress address);
    void register(Endpoint endpoint, int interestOps);
    int endpointCount();  Endpoint endpointAt(int i); // the loop drains from this list
    void wakeup();                                   // interrupt a blocking poll (any thread)
}

public interface Endpoint {
    int READ = 1, WRITE = 4, CONNECT = 8, ACCEPT = 16; // same values as SelectionKey
    int read(ByteBuffer dst);  int write(ByteBuffer src);
    Endpoint accept();  boolean finishConnect();
    void interestOps(int ops);  void writeInterest(boolean wanted);
    void close();  boolean isOpen();  boolean isConnected();
    String remoteAddress();  String localAddress();  int localPort();
    void wakeup();                                   // a commit into a channel with no loop
    Object context();  void context(Object context); // the loop's ChannelContext / TcpAcceptor
}
```

- **`NioTransport` / `NioEndpoint`** (built in, `network.transport = kernel`, the default):
  one `Selector`; `poll(0)` is `selectNow(Consumer)` and `poll(t)` is `select(Consumer, t)`,
  both garbage-free; an endpoint is a `SocketChannel` or `ServerSocketChannel` with its
  `SelectionKey`. Registered endpoints live in an array the loop drains from; one closed from
  another thread (a session's `disconnect()`) only flips a flag and is dropped at the next
  poll on the loop thread. A `TcpChannel` built by hand over a `SocketChannel` (the SSL
  delegate, tests) wraps a `NioEndpoint` with no key: write-interest changes are no-ops there.
- **The loop** keeps its own structure: tasks, loop task, drain, poll, drain, in
  `iterate()`, which `Transport.run` calls until the loop is stopped. The kernel transport
  just loops over it; a transport whose stack owns the thread (F-Stack's `ff_run`) calls it
  from its poll callback, so one NIC poll and one engine iteration share the pinned thread.
  Readiness arrives through `ReadyHandler.onReady(endpoint, ops)` and is dispatched on the
  endpoint's context object (`TcpAcceptor`, `ConnectContext`, `ChannelContext`,
  `SslChannelContext`).
- **Where sockets are opened.** On the kernel transport `connect` and `listen` run on the
  caller's thread as before, so a bind failure is an `IOException` to `startAcceptor` and
  `TcpAcceptor.getPort()` is valid at once. A transport with `opensOnLoopThread()` (every
  call into a DPDK stack must be made from its lcore thread) has them run inside the queued
  registration task: failures come back through `onConnectFailed` / `onAcceptFailed`, and
  `getPort()` is the requested port until the bind completes. Host names are resolved on
  the caller's thread either way.
- **Choosing a transport.** `NetworkConfig.transport` names it; `Transports.create` returns
  `NioTransport` for `kernel` and otherwise looks the name up among the
  `TransportProvider`s on the class path (`ServiceLoader`), passing the loop's config and the
  `network.<name> { }` block. A transport that cannot block requires `busy-spin-mode = true`;
  one that opens on the loop thread requires `cpu-affinity >= 0`. SSL sessions need the
  kernel transport (`SslTcpChannel` reads and writes the raw `SocketChannel`).
- **Hot path.** `TcpChannel.drainRecord` writes through `endpoint.write(view)` and the loop
  reads through `endpoint.read(buffer)`; with only one `Endpoint` class loaded in a kernel-mode
  JVM these call sites stay monomorphic. `NetworkEventLoopFakeTransportTest` drives the loop
  through an in-memory transport (connect, accept, read, partial write, close, failures) to
  show it talks only to the seam.

**The F-Stack transport** (`network-dpdk`, `network.transport = fstack`): FreeBSD's TCP/IP on
DPDK, linked as a library. A C shim (`network-dpdk/src/main/c/omnibridge_fstack.c`) exposes
one `ob_*` function per `ff_*` call the transport needs, so the Java side (`FfmFstackNative`,
FFM downcalls; `critical` for read, write and `epoll_wait`) carries no struct layouts beyond
`(fd, events)` pairs. `FstackTransport.start` runs `ff_init` on the loop thread, which
`rte_eal_init` pins to the lcore in `fstack.ini` (the loop leaves the thread unpinned for it:
EAL's helper threads take the rest of that affinity). F-Stack owns the poll loop, so
`Transport.run` hands the loop's `iterate()` to `ff_run` as an upcall, one engine iteration
per NIC poll on the one thread (`idle_loop_interval = 0` in the ini, or F-Stack calls it only
every 100 µs while idle). `poll` is `ff_epoll_wait` with a zero timeout; endpoints are
`ff_` sockets in an fd table; a close from another thread is flagged and the fd released at
the next poll. The shim is preloaded into the JVM rather than dlopen'd (its 17 KB of
initial-exec thread-local storage), the JVM runs as root for vfio in no-IOMMU mode, and the
stack is never stopped (F-Stack's shutdown path double-frees), so the loop thread lives until
the process exits. `FstackTransportTest` runs the real loop over an in-memory `FakeFstackNative`.
On AWS c6in.2xlarge the FIX round trip went from 45.8 µs (kernel) to 40.0 µs at p50 and from
62 to 47 at p99 (`docs/latency-baseline.md`).

---

## 5. Session Management

### 5.1 Session State Machine

Define clear state transitions for the protocol:

```java
public enum SessionState {
    CREATED,           // Initial state
    CONNECTING,        // TCP connection in progress
    CONNECTED,         // TCP connected, not logged in
    LOGIN_SENT,        // Login message sent
    LOGGED_IN,         // Fully authenticated
    LOGOUT_SENT,       // Logout initiated
    DISCONNECTED,      // TCP disconnected
    STOPPED;           // Terminated

    public boolean canSendOrders() {
        return this == LOGGED_IN;
    }

    public boolean canReconnect() {
        return this == DISCONNECTED;
    }
}
```

An initiator session that was asked to connect is kept connected by its engine. FIX is the
reference: `FixEngine.connect` calls `FixSession.requestConnection()` and moves the session
to `CONNECTING`; a scheduler tick asks every session `takeReconnectAttempt()`, which is true
for a `DISCONNECTED` initiator that is still meant to be connected, has been down for
`reconnect-interval` and has attempts left under `max-reconnect-attempts` (counted again from
each logon). A disconnect or logout the application asked for clears the intent; a
disconnect the session decides on itself (protocol error, heartbeat timeout, the
counterparty's Logout) does not.

A session also has to recover messages it missed. FIX is the reference again
(`FixSessionGapTest`): on a MsgSeqNum above the expected one `FixSession` sends one open-ended
ResendRequest and drops what arrives ahead of the gap, since the peer's resend brings it back.
Two messages are acted on although they are ahead of the gap, without moving the expected
number: the peer's own ResendRequest is answered first (dropped, it would return only as a gap
fill and the peer would wait for ever), and a Logout ends the session. The gap is open while
the expected number has not passed the highest number seen; if it does not move for a
heartbeat interval the request is sent again from the number then expected. A new protocol
with sequenced recovery needs the same three rules: recovery requests are not queued behind
the gap, a departure is honoured, and an unanswered request is repeated.

### 5.2 Session Class Structure

```java
public class OuchSession implements NetworkHandler {
    // Identity
    private final String sessionId;
    private final OuchVersion protocolVersion;

    // Network
    private TcpChannel channel;
    private final String host;
    private final int port;
    private final boolean isInitiator;

    // State
    private final AtomicReference<SessionState> state =
        new AtomicReference<>(SessionState.CREATED);
    private final AtomicLong sequenceNumber = new AtomicLong(1);

    // Message handling
    private final OuchMessageFactory messageFactory;
    private final MutableDirectBuffer receiveBuffer;
    private int receivePosition = 0;

    // Listeners
    private final List<SessionStateListener> stateListeners =
        new CopyOnWriteArrayList<>();
    private final List<OuchMessageListener<OuchSession>> messageListeners =
        new CopyOnWriteArrayList<>();

    // NetworkHandler implementation
    @Override
    public void onConnected(TcpChannel channel) {
        this.channel = channel;
        setState(SessionState.CONNECTED);
        if (isInitiator) {
            sendLogin();
        }
    }

    @Override
    public int onDataReceived(TcpChannel channel, DirectBuffer buffer,
                               int offset, int length) {
        // Copy to receive buffer (handle partial messages)
        receiveBuffer.putBytes(receivePosition, buffer, offset, length);
        receivePosition += length;

        // Process complete messages
        int consumed = processReceivedData();

        // Compact buffer
        if (consumed > 0) {
            compactReceiveBuffer(consumed);
        }

        return consumed;
    }

    private int processReceivedData() {
        int processed = 0;

        while (processed < receivePosition) {
            // Check if we have enough for type peek
            if (receivePosition - processed < 1) break;

            OuchMessageType type = messageFactory.peekType(
                receiveBuffer, processed);
            int expectedLength = messageFactory.getExpectedLength(type);

            // Check if complete message available
            if (receivePosition - processed < expectedLength) break;

            // Parse and dispatch message
            OuchMessage msg = messageFactory.readMessage(
                receiveBuffer, processed, expectedLength);
            if (msg != null) {
                dispatchMessage(msg);
            }

            processed += expectedLength;
        }

        return processed;
    }
}
```

### 5.3 Session Scheduler

The scheduler manages session lifecycle based on time:

```java
public class SessionScheduler implements Component {
    private final Map<String, SessionSchedule> schedules = new ConcurrentHashMap<>();
    private final List<ScheduleListener> listeners = new CopyOnWriteArrayList<>();
    private final ClockProvider clockProvider;
    private ScheduledExecutorService scheduler;

    public void addSchedule(SessionSchedule schedule) {
        schedules.put(schedule.getName(), schedule);
    }

    public void addListener(ScheduleListener listener) {
        listeners.add(listener);
    }

    @Override
    public void startActive() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(
            this::checkSchedules,
            0,
            checkIntervalMs,
            TimeUnit.MILLISECONDS
        );
    }

    private void checkSchedules() {
        Instant now = clockProvider.instant();

        for (SessionSchedule schedule : schedules.values()) {
            boolean shouldBeActive = schedule.isActiveAt(now);
            boolean wasActive = schedule.wasActiveAt(lastCheck);

            if (shouldBeActive && !wasActive) {
                fireEvent(new ScheduleEvent(schedule, ScheduleEventType.START));
            } else if (!shouldBeActive && wasActive) {
                fireEvent(new ScheduleEvent(schedule, ScheduleEventType.END));
            }

            // Check for reset time
            if (schedule.isResetTime(now)) {
                fireEvent(new ScheduleEvent(schedule, ScheduleEventType.RESET));
            }
        }

        lastCheck = now;
    }
}
```

### 5.4 Session Schedule Configuration

```java
public class SessionSchedule {
    private final String name;
    private final List<TimeWindow> activeWindows;
    private final ZoneId timezone;
    private final ResetSchedule resetSchedule;

    public static Builder builder() {
        return new Builder();
    }

    public boolean isActiveAt(Instant instant) {
        ZonedDateTime zdt = instant.atZone(timezone);
        LocalTime time = zdt.toLocalTime();
        DayOfWeek day = zdt.getDayOfWeek();

        for (TimeWindow window : activeWindows) {
            if (window.contains(time) && window.isActiveOn(day)) {
                return true;
            }
        }
        return false;
    }

    public static class Builder {
        public Builder name(String name);
        public Builder timezone(ZoneId zone);
        public Builder addWindow(LocalTime start, LocalTime end, DayOfWeek... days);
        public Builder resetAt(LocalTime time);
        public SessionSchedule build();
    }
}
```

### 5.5 Centralized Session Management Service

The Session Management Service provides unified session tracking across all protocols (FIX, OUCH, etc.), enabling protocol-agnostic monitoring, control, and state change notifications.

#### Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                  SessionManagementService                        │
│  ┌─────────────────────────────────────────────────────────┐    │
│  │ sessions: Map<String, ManagedSession>                    │    │
│  │ listeners: List<SessionStateChangeListener>              │    │
│  └─────────────────────────────────────────────────────────┘    │
│         ▲                                    ▲                   │
│         │ registerSession()                  │ registerSession() │
│  ┌──────┴──────┐                      ┌──────┴──────┐           │
│  │FixSession   │                      │OuchSession  │           │
│  │  Adapter    │                      │  Adapter    │           │
│  └──────┬──────┘                      └──────┬──────┘           │
│         │ wraps                              │ wraps             │
│  ┌──────┴──────┐                      ┌──────┴──────┐           │
│  │  FixSession │                      │ OuchSession │           │
│  └─────────────┘                      └─────────────┘           │
└─────────────────────────────────────────────────────────────────┘
```

#### Common Session Interface

The `ManagedSession` interface provides a unified API for all session types:

```java
public interface ManagedSession {
    // Identity
    String getSessionId();
    String getSessionName();
    String getProtocolType();  // "FIX", "OUCH"

    // Connection State
    boolean isConnected();
    boolean isLoggedOn();
    SessionConnectionState getConnectionState();

    // Session Control
    void enable();
    void disable();
    boolean isEnabled();

    // Sequence Numbers
    long incomingSeqNum();
    long outgoingSeqNum();
    void setIncomingSeqNum(long seqNum);
    void setOutgoingSeqNum(long seqNum);

    // Connection Address
    InetSocketAddress connectionAddress();
    InetSocketAddress connectedAddress();
    void updateConnectionAddress(String host, int port);

    // Access underlying session
    <T> T unwrap();
}
```

#### Unified Connection State

The `SessionConnectionState` enum provides a common state model across protocols:

```java
public enum SessionConnectionState {
    DISCONNECTED,  // Not connected
    CONNECTING,    // Connection in progress
    CONNECTED,     // TCP connected, not logged on
    LOGGED_ON,     // Fully authenticated and operational
    STOPPED;       // Terminated

    public boolean isConnected();
    public boolean isLoggedOn();
    public boolean isTerminal();
}
```

**State Mapping:**

| FIX SessionState | SessionConnectionState |
|------------------|------------------------|
| CREATED, DISCONNECTED | DISCONNECTED |
| CONNECTING | CONNECTING |
| CONNECTED, LOGON_SENT | CONNECTED |
| LOGGED_ON, RESENDING | LOGGED_ON |
| LOGOUT_SENT, STOPPED | STOPPED |

| OUCH SessionState | SessionConnectionState |
|-------------------|------------------------|
| CREATED, DISCONNECTED | DISCONNECTED |
| CONNECTING | CONNECTING |
| CONNECTED, LOGIN_SENT | CONNECTED |
| LOGGED_IN | LOGGED_ON |
| LOGOUT_SENT, STOPPED | STOPPED |

#### Session Management Service Interface

```java
public interface SessionManagementService extends Component {
    // Registration
    void registerSession(ManagedSession session);
    ManagedSession unregisterSession(String sessionId);

    // Lookup
    Optional<ManagedSession> getSession(String sessionId);
    Collection<ManagedSession> getAllSessions();
    Collection<ManagedSession> getSessionsByProtocol(String protocolType);
    Collection<ManagedSession> getConnectedSessions();
    Collection<ManagedSession> getLoggedOnSessions();

    // Bulk Operations
    void enableAllSessions();
    void disableAllSessions();

    // Listeners
    void addStateChangeListener(SessionStateChangeListener listener);
    void removeStateChangeListener(SessionStateChangeListener listener);

    // Statistics
    int getTotalSessionCount();
    int getConnectedSessionCount();
    int getLoggedOnSessionCount();
}
```

#### State Change Notifications

```java
public interface SessionStateChangeListener {
    void onSessionStateChange(ManagedSession session,
                              SessionConnectionState oldState,
                              SessionConnectionState newState);
    default void onSessionRegistered(ManagedSession session) {}
    default void onSessionUnregistered(ManagedSession session) {}
}
```

#### Session Adapters

Each protocol provides an adapter that wraps protocol-specific sessions:

```java
// FIX adapter
public class FixSessionAdapter implements ManagedSession, SessionStateListener {
    private final FixSession session;
    private final DefaultSessionManagementService managementService;

    @Override
    public String getProtocolType() { return "FIX"; }

    @Override
    public long incomingSeqNum() {
        return session.getExpectedIncomingSeqNum();
    }

    @Override
    public long outgoingSeqNum() {
        return session.getOutgoingSeqNum();
    }

    // Maps FIX state to common state
    private static SessionConnectionState mapState(SessionState state) {
        return switch (state) {
            case CREATED, DISCONNECTED -> SessionConnectionState.DISCONNECTED;
            case CONNECTING -> SessionConnectionState.CONNECTING;
            case CONNECTED, LOGON_SENT -> SessionConnectionState.CONNECTED;
            case LOGGED_ON, RESENDING -> SessionConnectionState.LOGGED_ON;
            case LOGOUT_SENT, STOPPED -> SessionConnectionState.STOPPED;
        };
    }
}

// OUCH adapter
public class OuchSessionAdapter implements ManagedSession, OuchSession.SessionStateListener {
    private final OuchSession session;

    @Override
    public String getProtocolType() { return "OUCH"; }

    // OUCH uses single sequence number
    @Override
    public long incomingSeqNum() { return outgoingSeqNum(); }
}
```

#### Engine Integration

Engines automatically register sessions with the management service if available:

```java
public class FixEngine {
    private SessionManagementService sessionManagementService;

    // From ComponentProvider in constructor
    try {
        this.sessionManagementService = provider.getComponent(SessionManagementService.class);
    } catch (IllegalArgumentException e) {
        // Optional dependency
    }

    public FixSession createSession(SessionConfig config) {
        FixSession session = new FixSession(config, logStore);
        // ... setup listeners ...

        // Register with management service
        if (sessionManagementService != null) {
            DefaultSessionManagementService defaultService =
                (sessionManagementService instanceof DefaultSessionManagementService)
                ? (DefaultSessionManagementService) sessionManagementService : null;
            FixSessionAdapter adapter = new FixSessionAdapter(session, defaultService);
            sessionManagementService.registerSession(adapter);
        }

        return session;
    }
}
```

#### Usage Example

```java
// Create and configure service
DefaultSessionManagementService sessionService = new DefaultSessionManagementService();
sessionService.initialize();
sessionService.startActive();

// Register with engines
fixEngine.setSessionManagementService(sessionService);
ouchEngine.setSessionManagementService(sessionService);

// Listen for state changes
sessionService.addStateChangeListener((session, oldState, newState) -> {
    log.info("[{}] {} state: {} -> {}",
        session.getProtocolType(),
        session.getSessionId(),
        oldState,
        newState);
});

// Query sessions
Collection<ManagedSession> allSessions = sessionService.getAllSessions();
Collection<ManagedSession> fixSessions = sessionService.getSessionsByProtocol("FIX");
Collection<ManagedSession> loggedOn = sessionService.getLoggedOnSessions();

// Access underlying session
ManagedSession managed = sessionService.getSession("sender-target").orElseThrow();
FixSession fixSession = managed.unwrap();
```

### 5.6 Session Schedule Association

Sessions can be associated with schedules defined in `SessionScheduler`. This enables automatic session start/stop based on time windows and end-of-day sequence resets.

#### Unified Configuration Pattern

Both FIX and OUCH sessions use the same pattern: specify the schedule name directly in the session configuration.

**FIX Session Configuration:**
```hocon
fix-engine {
    sessions = [
        {
            session-name = "BROKER-EXCHANGE"
            sender-comp-id = "BROKER"
            target-comp-id = "EXCHANGE"
            role = "initiator"
            host = "exchange.example.com"
            port = 9876
            schedule = "us-equities"  # Associates with named schedule
        }
    ]
}
```

**OUCH Session Configuration:**
```hocon
ouch-engine {
    sessions = [
        {
            session-id = "OUCH-NASDAQ"
            host = "ouch.nasdaq.com"
            port = 9200
            schedule = "us-equities"  # Associates with named schedule
        }
    ]
}
```

**Schedule Definition:**
```hocon
schedulers {
    schedules {
        us-equities {
            start-time = "09:30:00"
            end-time = "16:00:00"
            time-zone = "America/New_York"
            reset-time = "17:00:00"
        }
    }
}
```

#### Automatic Association During Session Creation

When sessions are created via `createSession()`, the engine automatically associates them with the specified schedule:

```java
// In FixEngine.createSession(EngineSessionConfig)
public FixSession createSession(EngineSessionConfig config) {
    FixSession session = createSession(convertToSessionConfig(config));

    // Automatic schedule association
    config.getScheduleName().ifPresent(scheduleName -> {
        if (sessionScheduler != null) {
            sessionScheduler.associateSession(session.getConfig().getSessionId(), scheduleName);
            log.info("Associated FIX session '{}' with schedule '{}'",
                    session.getConfig().getSessionId(), scheduleName);
        }
    });

    return session;
}

// In OuchEngine.createSession(OuchSessionConfig)
public OuchSession createSession(OuchSessionConfig config) {
    OuchSession session = new OuchSession(...);
    sessions.put(sessionId, session);

    // Automatic schedule association
    if (scheduler != null && config.getScheduleName() != null) {
        scheduler.associateSession(sessionId, config.getScheduleName());
        log.info("Associated OUCH session '{}' with schedule '{}'",
                sessionId, config.getScheduleName());
    }

    return session;
}
```

#### Schedule Events

Both engines implement `ScheduleListener` to handle schedule events:

| Event | FIX Behavior | OUCH Behavior |
|-------|--------------|---------------|
| `SESSION_START` | Connect initiator sessions | Connect initiator sessions |
| `SESSION_END` | Send Logout, disconnect | Disconnect |
| `RESET_DUE` | Reset sequence numbers, trigger EOD event | Log event (OUCH has no sequence reset) |
| `WARNING_SESSION_END` | Log warning | Log warning |
| `WARNING_RESET` | Log warning | Log warning |

#### Programmatic Schedule Association

Sessions can also be associated programmatically after creation:

```java
// For FIX sessions
fixEngine.associateSessionWithSchedule("SENDER->TARGET", "us-equities");

// For OUCH sessions
ouchEngine.associateSessionWithSchedule("OUCH-NASDAQ", "us-equities");
```

#### Implementation Notes

1. **Optional Dependency**: Engines work without `SessionScheduler`. If no scheduler is configured:
   - Schedule names in session configs are ignored
   - A warning is logged if a schedule is specified but no scheduler exists

2. **Built-in vs External Scheduling**: FIX sessions also support built-in scheduling via `start-time`/`end-time` fields in `SessionConfig`. The `SessionScheduler` provides more flexibility with named schedules, multiple time windows, and centralized management.

3. **Session Creation Order**: Sessions must be created after the `SessionScheduler` is available. When using `ComponentProvider`, ensure the scheduler factory is registered before the engine factory.

### 5.7 Multi-Session Port Sharing

All protocol engines (FIX, OUCH, iLink3, Optiq, Pillar) support multi-session port sharing, where multiple sessions can share a single TCP acceptor port. Incoming connections are routed to the correct session based on protocol-specific identification in the initial handshake message.

#### How It Works

1. **Single Acceptor**: One TCP acceptor listens on the shared port
2. **Pending Connection Handler**: New connections are buffered until the handshake message arrives
3. **Session Routing**: The handshake message is parsed to extract the session identifier
4. **Connection Binding**: The connection is routed to the matching session
5. **Data Replay**: Buffered handshake data is replayed to the session

#### Protocol-Specific Routing Keys

| Protocol | Routing Key | Handshake Message |
|----------|-------------|-------------------|
| FIX | `SenderCompID:TargetCompID` | Logon (35=A) |
| OUCH | `Username` | SoupBinTCP Login Request |
| iLink3 | `SessionId` | Negotiate |
| Optiq | `SessionId` | Logon |
| Pillar | `SessionId` | Login |

#### FIX Configuration Example

```hocon
fix-engine {
    sessions = [
        # All sessions share port 9876 - routed by CompIDs
        {
            port = 9876
            sender-comp-id = "EXCH"
            target-comp-id = "CLIENT1"
            session-id = "FIX-1"
            acceptor = true
        },
        {
            port = 9876
            sender-comp-id = "EXCH"
            target-comp-id = "CLIENT2"
            session-id = "FIX-2"
            acceptor = true
        }
    ]
}
```

#### OUCH Configuration Example

```hocon
ouch-engine {
    sessions = [
        # All sessions share port 9200 - routed by username
        {
            port = 9200
            session-id = "OUCH-1"
            username = "USER01"
            acceptor = true
        },
        {
            port = 9200
            session-id = "OUCH-2"
            username = "USER02"
            acceptor = true
        }
    ]
}
```

#### SBE Protocol Configuration (iLink3, Optiq, Pillar)

```hocon
ilink3-engine {
    sessions = [
        # Sessions can share ports - routed by session ID
        { port = 9300, session-id = "ILINK-1", acceptor = true, ... },
        { port = 9300, session-id = "ILINK-2", acceptor = true, ... }
    ]
}
```

#### Implementation Architecture

**FIX Engine** (`FixEngine.java`):
```java
// Data structures for multi-session routing
private final Map<Integer, List<FixSession>> portToSessions;
private final Map<String, FixSession> compIdToSession;  // "theirSender:theirTarget:port" -> session

// Routing method
public FixSession findSessionByCompIds(String senderCompId, String targetCompId, int port) {
    String routingKey = senderCompId + ":" + targetCompId + ":" + port;
    return compIdToSession.get(routingKey);
}
```

**OUCH Engine** (`OuchEngine.java`):
```java
// Data structures for multi-session routing
private final Map<Integer, List<OuchSession>> portToSessions;
private final Map<String, OuchSession> usernameToSession;  // "username:port" -> session

// Routing method
public OuchSession findSessionByUsername(String username, int port) {
    String routingKey = username + ":" + port;
    return usernameToSession.get(routingKey);
}
```

**SBE Engine** (`SbeEngine.java`):
```java
// Data structures for multi-session routing
protected final Map<Integer, List<S>> portToSessions;
protected final Map<String, S> sessionKeyToSession;  // "routingKey:port" -> session

// Extensible routing key extraction (override in subclasses)
protected String getSessionRoutingKey(C sessionConfig) {
    return sessionConfig.getSessionId();  // Default: use session ID
}

// Extensible handshake parsing (override in subclasses for protocol-specific logic)
protected String extractRoutingKeyFromHandshake(DirectBuffer buffer, int offset, int length) {
    return null;  // Default: no routing from handshake
}
```

#### Fallback Behavior

If routing key extraction fails or no matching session is found:
1. If only one session exists on the port, the connection is routed to that session
2. If multiple sessions exist and no match is found, the connection is rejected with a protocol-specific error message

#### Benefits

- **Simplified Network Configuration**: Single port for all clients reduces firewall rules
- **Resource Efficiency**: One acceptor thread handles all sessions on a port
- **Operational Flexibility**: Add/remove sessions without changing port assignments
- **Exchange Compatibility**: Matches how real exchanges serve multiple clients on a single gateway port

---

## 6. Configuration Framework

The configuration framework provides lightweight dependency injection, component lifecycle management, and config-driven component instantiation. It supports both programmatic registration and declarative HOCON-based configuration.

### 6.1 Component Lifecycle

All major components implement the `Component` interface, which supports High Availability (HA) patterns with ACTIVE/STANDBY states:

```java
public interface Component {
    void initialize() throws Exception;   // Load resources, validate config
    void startActive() throws Exception;  // Begin processing
    void startStandby() throws Exception; // Ready but not processing (HA)
    void becomeActive() throws Exception; // Transition from standby to active
    void becomeStandby() throws Exception; // Transition from active to standby
    void stop();                           // Release all resources
    String getName();
    ComponentState getState();
}
```

**Lifecycle State Transitions:**

```
UNINITIALIZED ──► INITIALIZED ──► ACTIVE ◄──► STANDBY
                       │              │           │
                       └──────────────┴───────────┴──► STOPPED
```

### 6.2 LifeCycleComponent

`LifeCycleComponent` orchestrates the lifecycle of multiple components, ensuring proper initialization order and reverse-order shutdown:

```java
public class LifeCycleComponent implements Component {
    private final List<Component> components = new ArrayList<>();

    public LifeCycleComponent addComponent(Component component) {
        components.add(component);
        return this;
    }

    @Override
    public void initialize() throws Exception {
        // Initialize in registration order
        for (Component component : components) {
            component.initialize();
        }
    }

    @Override
    public void stop() {
        // Stop in reverse order for graceful shutdown
        for (int i = components.size() - 1; i >= 0; i--) {
            components.get(i).stop();
        }
    }
}
```

### 6.3 ComponentFactory Interface

The `ComponentFactory` interface defines how components are created:

```java
@FunctionalInterface
public interface ComponentFactory<T extends Component> {
    /**
     * Create a component instance.
     *
     * @param name the component name (may be null)
     * @param config the typesafe config
     * @param provider access to other components
     * @return the created component
     */
    T create(String name, Config config, ComponentProvider provider) throws Exception;
}
```

### 6.4 Creating a ComponentFactory

Each component module provides a factory class following a consistent pattern:

**Simple Factory (no dependencies):**

```java
public class ClockProviderFactory implements ComponentFactory<ClockProvider> {
    @Override
    public ClockProvider create(String name, Config config, ComponentProvider provider) {
        return ClockProvider.system();
    }
}
```

**Factory with Configuration:**

```java
public class NetworkEventLoopFactory implements ComponentFactory<NetworkEventLoop> {
    @Override
    public NetworkEventLoop create(String name, Config config, ComponentProvider provider)
            throws IOException {
        NetworkConfig networkConfig = NetworkConfig.fromConfig(config.getConfig("network"));
        return new NetworkEventLoop(networkConfig, provider);
    }
}
```

**Factory with Dependencies:**

```java
public class SessionSchedulerFactory implements ComponentFactory<SessionScheduler> {
    @Override
    public SessionScheduler create(String name, Config config, ComponentProvider provider) {
        // Get dependency from provider
        ClockProvider clock = provider.getComponent(ClockProvider.class);
        SessionScheduler scheduler = new SessionScheduler(clock);

        if (config.hasPath("schedulers")) {
            SchedulerConfig schedulerConfig = SchedulerConfig.fromConfig(config);
            schedulerConfig.applyTo(scheduler);
        }

        return scheduler;
    }
}
```

**Factory with Multiple Dependencies:**

```java
public class AdminServerFactory implements ComponentFactory<AdminServer> {
    @Override
    public AdminServer create(String name, Config config, ComponentProvider provider) {
        AdminServerConfig adminConfig = AdminServerConfig.fromConfig(config);
        SessionManagementService sessionService = provider.getComponent(SessionManagementService.class);

        AdminServer server = new AdminServer(name != null ? name : "admin-server", adminConfig);
        server.addRouteProvider(new SessionRoutes(sessionService));
        server.addWebSocketHandler(new SessionStateWebSocket(sessionService));

        return server;
    }
}
```

### 6.5 Factory Naming Convention

Factories follow a strict naming convention for auto-discovery:

| Component Type | Factory Class | Location |
|----------------|---------------|----------|
| `ClockProvider` | `ClockProviderFactory` | `config/factory/` |
| `NetworkEventLoop` | `NetworkEventLoopFactory` | `network/factory/` |
| `LogStore` | `LogStoreFactory` | `persistence/factory/` |
| `SessionScheduler` | `SessionSchedulerFactory` | `config/factory/` |
| `SessionManagementService` | `SessionManagementServiceFactory` | `config/factory/` |
| `FixEngine` | `FixEngineFactory` | `protocols/fix/engine/factory/` |
| `OuchEngine` | `OuchEngineFactory` | `protocols/ouch/engine/factory/` |
| `AdminServer` | `AdminServerFactory` | `admin/factory/` |

### 6.6 ComponentProvider and Registry

`DefaultComponentProvider` implements both `ComponentProvider` and `ComponentRegistry`:

```java
public class DefaultComponentProvider implements ComponentProvider, ComponentRegistry {
    private final Map<Class<? extends Component>, ComponentFactory<?>> factories;
    private final Map<String, Component> instances;
    private final LifeCycleComponent lifeCycle;

    // Register a factory for a component type
    public <T extends Component> void register(Class<T> type, ComponentFactory<T> factory);

    // Get or create a component by type
    public <T extends Component> T getComponent(Class<T> type);

    // Get or create a component by name and type
    public <T extends Component> T getComponent(String name, Class<T> type);

    // Lifecycle management
    public void initialize() throws Exception;
    public void start() throws Exception;
    public void stop();
}
```

### 6.7 Config-Driven Component Loading

Components can be defined declaratively in HOCON configuration with automatic dependency resolution:

#### ComponentDefinition

```java
public class ComponentDefinition {
    private final String name;              // Component name (key in config)
    private final boolean enabled;          // Whether to create this component
    private final String factoryClassName;  // Fully qualified factory class
    private final Class<? extends Component> componentType;
    private final List<String> dependencies; // Names of required components

    public static Map<String, ComponentDefinition> loadAll(Config rootConfig);
}
```

#### HOCON Configuration Format

```hocon
components {
    clock-provider {
        enabled = true
        factory = "com.omnibridge.config.factory.ClockProviderFactory"
        type = "com.omnibridge.config.ClockProvider"
    }

    network {
        enabled = true
        factory = "com.omnibridge.network.factory.NetworkEventLoopFactory"
        type = "com.omnibridge.network.NetworkEventLoop"
        dependencies = ["clock-provider"]
    }

    session-management {
        enabled = true
        factory = "com.omnibridge.config.factory.SessionManagementServiceFactory"
        type = "com.omnibridge.config.session.SessionManagementService"
    }

    ouch-engine {
        enabled = true
        factory = "com.omnibridge.ouch.engine.factory.OuchEngineFactory"
        type = "com.omnibridge.ouch.engine.OuchEngine"
        dependencies = ["network", "clock-provider", "session-management"]
    }

    admin-server {
        enabled = true
        factory = "com.omnibridge.admin.factory.AdminServerFactory"
        type = "com.omnibridge.admin.AdminServer"
        dependencies = ["session-management"]
    }
}
```

#### Automatic Dependency Resolution

`DefaultComponentProvider.loadComponentsFromConfig()` performs:

1. **Parse definitions** - Load all component definitions from config
2. **Filter enabled** - Only process enabled components
3. **Topological sort** - Order by dependencies (Kahn's algorithm)
4. **Register factories** - Instantiate factory classes via reflection
5. **Create components** - Create all components in dependency order

```java
DefaultComponentProvider provider = DefaultComponentProvider.create(configFiles);
provider.loadComponentsFromConfig();  // Parse, sort, register, create
provider.initialize();                 // Initialize all components
provider.start();                      // Start all components
```

### 6.8 Application Lifecycle Hooks

`ApplicationBase` provides lifecycle hooks for applications using config-driven mode:

```java
public abstract class ApplicationBase {

    /**
     * Called before components are initialized.
     * Register additional factories or customize configuration.
     */
    protected void preInitialize() throws Exception { }

    /**
     * Called after all components are initialized but before starting.
     * Components are created but not yet active.
     */
    protected void postInitialize() throws Exception { }

    /**
     * Called before components are started.
     * ADD LISTENERS HERE - before components begin processing.
     */
    protected void preStart() throws Exception { }

    /**
     * Called after all components are started and active.
     * SEND MESSAGES HERE - components are now operational.
     */
    protected void postStart() throws Exception { }
}
```

**Important: Listener vs Message Sending Pattern**

| Hook | Purpose | Example Actions |
|------|---------|-----------------|
| `preStart()` | Configure components before they start | Add `SessionStateListener`, add `MessageListener` |
| `postStart()` | Application logic after components are running | Connect sessions, send orders, run tests |

**Example Implementation:**

```java
public class MyAcceptor extends ApplicationBase {

    @Override
    protected void preStart() throws Exception {
        // Add listeners BEFORE components start
        FixEngine engine = provider.getComponent(FixEngine.class);
        engine.addStateListener(new MyStateListener());
        engine.addMessageListener(new MyMessageListener());
    }

    @Override
    protected void postStart() throws Exception {
        // Send messages AFTER components are running
        FixEngine engine = provider.getComponent(FixEngine.class);
        log.info("Acceptor ready, listening for connections...");
    }
}
```

### 6.9 Configuration Loading

```java
public class ConfigLoader {
    public static Config load(List<String> configFiles) {
        Config config = ConfigFactory.empty();

        // Load reference.conf from classpath
        config = config.withFallback(ConfigFactory.defaultReference());

        // Load each config file
        for (String file : configFiles) {
            Config fileConfig = loadFile(file);
            config = fileConfig.withFallback(config);
        }

        // Override with system properties
        config = ConfigFactory.systemProperties().withFallback(config);

        return config.resolve();
    }
}
```

### 6.10 Complete Configuration Example

```hocon
# Component definitions - processed in dependency order
components {
    clock-provider {
        enabled = true
        factory = "com.omnibridge.config.factory.ClockProviderFactory"
        type = "com.omnibridge.config.ClockProvider"
    }

    network {
        enabled = true
        factory = "com.omnibridge.network.factory.NetworkEventLoopFactory"
        type = "com.omnibridge.network.NetworkEventLoop"
        dependencies = ["clock-provider"]
    }

    session-management {
        enabled = true
        factory = "com.omnibridge.config.factory.SessionManagementServiceFactory"
        type = "com.omnibridge.config.session.SessionManagementService"
    }

    ouch-engine {
        enabled = true
        factory = "com.omnibridge.ouch.engine.factory.OuchEngineFactory"
        type = "com.omnibridge.ouch.engine.OuchEngine"
        dependencies = ["network", "clock-provider", "session-management"]
    }

    admin-server {
        enabled = true
        factory = "com.omnibridge.admin.factory.AdminServerFactory"
        type = "com.omnibridge.admin.AdminServer"
        dependencies = ["session-management"]
    }
}

# Network configuration
network {
    name = "my-network"
    cpu-affinity = -1
    read-buffer-size = 65536
    write-buffer-size = 65536
    select-timeout-ms = 100
    busy-spin-mode = false
}

# Admin API configuration
admin {
    enabled = true
    host = "0.0.0.0"
    port = 8080
    context-path = "/api"
}

# Engine-specific configuration
ouch-engine {
    sessions = [
        {
            session-id = "CLIENT"
            host = "localhost"
            port = 9200
            initiator = true
            protocol-version = "4.2"
            heartbeat-interval = 30
        }
    ]
}

# Persistence (optional)
persistence {
    enabled = false
    path = "data/messages"
}

# Scheduler (optional)
schedulers {
    schedules {
        us-equities {
            start-time = "09:30:00"
            end-time = "16:00:00"
            time-zone = "America/New_York"
            reset-time = "17:00:00"
        }
    }
}
```

### 6.11 Creating a New Component

Follow these steps when adding a new component to the framework:

1. **Implement the Component interface:**

```java
public class MyComponent extends AbstractComponent {
    private final MyConfig config;

    public MyComponent(String name, MyConfig config, ComponentProvider provider) {
        super(name);
        this.config = config;
    }

    @Override
    protected void doInitialize() throws Exception {
        // Load resources
    }

    @Override
    protected void doStartActive() throws Exception {
        // Start processing
    }

    @Override
    protected void doStop() {
        // Release resources
    }
}
```

2. **Create the factory class:**

```java
public class MyComponentFactory implements ComponentFactory<MyComponent> {
    @Override
    public MyComponent create(String name, Config config, ComponentProvider provider) {
        MyConfig myConfig = MyConfig.fromConfig(config.getConfig("my-component"));
        return new MyComponent(name, myConfig, provider);
    }
}
```

3. **Add to configuration:**

```hocon
components {
    my-component {
        enabled = true
        factory = "com.mycompany.MyComponentFactory"
        type = "com.mycompany.MyComponent"
        dependencies = ["network"]  # if any
    }
}

my-component {
    # Component-specific config
    setting1 = "value"
}
```

### 6.12 Base Components Configuration

The framework provides a base `components.conf` file that defines all available components. Application configs include this file and override only what they need.

**Location:** `apps/common/src/main/resources/components.conf`

#### Available Components

| Component | Factory | Type | Dependencies |
|-----------|---------|------|--------------|
| `clock-provider` | `ClockProviderFactory` | `ClockProvider` | none |
| `network` | `NetworkEventLoopFactory` | `NetworkEventLoop` | clock-provider |
| `persistence` | `LogStoreFactory` | `LogStore` | clock-provider |
| `session-scheduler` | `SessionSchedulerFactory` | `SessionScheduler` | clock-provider |
| `session-management` | `SessionManagementServiceFactory` | `SessionManagementService` | none |
| `fix-engine` | `FixEngineFactory` | `FixEngine` | network, clock-provider, persistence, session-management |
| `ouch-engine` | `OuchEngineFactory` | `OuchEngine` | network, clock-provider, session-management |
| `admin-server` | `AdminServerFactory` | `AdminServer` | session-management |

#### Usage Pattern

Application configs include the base config and override enabled flags:

```hocon
# Include base component definitions
include "components.conf"

# Override: disable components not needed for this application
components {
    fix-engine.enabled = false      # OUCH-only application
    persistence.enabled = false     # No message logging needed
    session-scheduler.enabled = false
}

# Application-specific configuration
network {
    name = "my-app-network"
}

admin {
    port = 8081
}

ouch-engine {
    sessions = [
        {
            session-id = "CLIENT"
            host = "localhost"
            port = 9200
            # ...
        }
    ]
}
```

#### Example: Minimal Latency Test Config

For latency-sensitive applications, disable all non-essential components:

```hocon
include "components.conf"

components {
    # Keep only essential components
    persistence.enabled = false
    session-scheduler.enabled = false
    session-management.enabled = false
    admin-server.enabled = false
    ouch-engine.enabled = false  # FIX-only test
}

# Optimized network settings
network {
    name = "latency-test-loop"
    read-buffer-size = 131072
    write-buffer-size = 131072
    select-timeout-ms = 1
}
```

#### Benefits

- **Centralized definitions**: Factory classes, types, and dependencies defined once
- **Reduced duplication**: Application configs are shorter and cleaner
- **Consistency**: All apps use the same component definitions
- **Easy onboarding**: New apps just include and override

---

## 7. Admin API

The admin module exposes `SessionManagementService` through REST and WebSocket APIs using Javalin as the HTTP server. This enables external monitoring and control of all protocol sessions.

### Architecture

```
SessionManagementService
         │
         ├──► SessionRoutes (REST API)
         │         │
         │         └──► /api/sessions/*
         │
         └──► SessionStateWebSocket (WebSocket)
                   │
                   ├──► /ws/sessions
                   │
                   └──► implements SessionStateChangeListener
                              │
                              └──► Real-time state change broadcasts
```

### 7.1 REST API

**Base path**: `/api/sessions` (configurable via `admin.context-path`)

#### Endpoints

| Method | Endpoint | Description |
|--------|----------|-------------|
| `GET` | `/sessions` | List all sessions |
| `GET` | `/sessions/stats` | Get statistics (total, connected, loggedOn, byProtocol) |
| `GET` | `/sessions/{id}` | Get session details (includes sequence numbers, addresses) |
| `POST` | `/sessions/{id}/enable` | Enable a session |
| `POST` | `/sessions/{id}/disable` | Disable a session |
| `PUT` | `/sessions/{id}/sequence` | Set sequence numbers |
| `POST` | `/sessions/enable-all` | Enable all sessions |
| `POST` | `/sessions/disable-all` | Disable all sessions |
| `GET` | `/sessions/protocol/{type}` | Filter by protocol (FIX, OUCH) |
| `GET` | `/sessions/connected` | Get connected sessions |
| `GET` | `/sessions/logged-on` | Get logged-on sessions |
| `GET` | `/health` | Health check endpoint |

#### Example Responses

**List Sessions** (`GET /api/sessions`):
```json
[
  {
    "sessionId": "CLIENT->EXCHANGE",
    "sessionName": "Trading Client",
    "protocolType": "FIX",
    "state": "LOGGED_ON",
    "connected": true,
    "loggedOn": true,
    "enabled": true
  }
]
```

**Session Statistics** (`GET /api/sessions/stats`):
```json
{
  "total": 4,
  "connected": 2,
  "loggedOn": 2,
  "byProtocol": {
    "FIX": 2,
    "OUCH": 2
  }
}
```

**Session Details** (`GET /api/sessions/{id}`):
```json
{
  "sessionId": "CLIENT->EXCHANGE",
  "sessionName": "Trading Client",
  "protocolType": "FIX",
  "state": "LOGGED_ON",
  "connected": true,
  "loggedOn": true,
  "enabled": true,
  "incomingSeqNum": 42,
  "outgoingSeqNum": 38,
  "connectionAddress": "/192.168.1.100:9876",
  "connectedAddress": "/192.168.1.50:54321"
}
```

**Set Sequence Numbers** (`PUT /api/sessions/{id}/sequence`):
```json
// Request
{ "incomingSeqNum": 100, "outgoingSeqNum": 100 }

// Response
{
  "success": true,
  "sessionId": "CLIENT->EXCHANGE",
  "incomingSeqNum": 100,
  "outgoingSeqNum": 100
}
```

### 7.2 WebSocket API

**Endpoint**: `/ws/sessions` (configurable via `admin.websocket.path`)

The WebSocket API provides real-time session state updates. `SessionStateWebSocket` implements `SessionStateChangeListener` to receive notifications from `SessionManagementService`.

#### Connection Flow

1. **Client connects** → Receives `INITIAL_STATE` with all current sessions
2. **State changes** → Server broadcasts `STATE_CHANGE` to all clients
3. **Session registered** → Server broadcasts `SESSION_REGISTERED`
4. **Session unregistered** → Server broadcasts `SESSION_UNREGISTERED`
5. **Client sends "ping"** → Server responds with `{"type":"PONG"}`

#### Message Types

**INITIAL_STATE** (sent immediately on connection):
```json
{
  "type": "INITIAL_STATE",
  "timestamp": "2026-01-24T10:30:00Z",
  "sessions": [
    {
      "sessionId": "CLIENT->EXCHANGE",
      "sessionName": "Trading Client",
      "protocolType": "FIX",
      "state": "LOGGED_ON",
      "connected": true,
      "loggedOn": true,
      "enabled": true
    }
  ],
  "stats": {
    "total": 2,
    "connected": 1,
    "loggedOn": 1
  }
}
```

**STATE_CHANGE** (broadcast on state transitions):
```json
{
  "type": "STATE_CHANGE",
  "timestamp": "2026-01-24T10:30:05Z",
  "sessionId": "CLIENT->EXCHANGE",
  "sessionName": "Trading Client",
  "protocolType": "FIX",
  "oldState": "CONNECTING",
  "newState": "LOGGED_ON",
  "connected": true,
  "loggedOn": true
}
```

**SESSION_REGISTERED** (broadcast when session is added):
```json
{
  "type": "SESSION_REGISTERED",
  "timestamp": "2026-01-24T10:30:00Z",
  "sessionId": "NEW-SESSION",
  "sessionName": "New Trading Session",
  "protocolType": "OUCH",
  "state": "DISCONNECTED",
  "enabled": true
}
```

**SESSION_UNREGISTERED** (broadcast when session is removed):
```json
{
  "type": "SESSION_UNREGISTERED",
  "timestamp": "2026-01-24T10:35:00Z",
  "sessionId": "OLD-SESSION",
  "sessionName": "Removed Session",
  "protocolType": "FIX"
}
```

#### Real-Time Update Mechanism

```java
// SessionStateWebSocket registers as a listener when server starts
@Override
public void onServerStart() {
    sessionService.addStateChangeListener(this);
}

// Called by SessionManagementService on any state change
@Override
public void onSessionStateChange(ManagedSession session,
                                  SessionConnectionState oldState,
                                  SessionConnectionState newState) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", "STATE_CHANGE");
    event.put("sessionId", session.getSessionId());
    event.put("oldState", oldState.toString());
    event.put("newState", newState.toString());
    // ... additional fields

    broadcast(event);  // Send to all connected WebSocket clients
}
```

### 7.3 Configuration

```hocon
# Component definition (required for config-driven mode)
components {
    admin-server {
        enabled = true
        factory = "com.omnibridge.admin.factory.AdminServerFactory"
        type = "com.omnibridge.admin.AdminServer"
        dependencies = ["session-management"]
    }
}

# Admin server settings
admin {
    host = "0.0.0.0"
    port = 8080
    context-path = "/api"
    cors {
        enabled = true
        allowed-origins = ["*"]
    }
    websocket {
        enabled = true
        path = "/ws"
    }
}
```

#### Configuration Options

| Setting | Default | Description |
|---------|---------|-------------|
| `host` | `0.0.0.0` | Bind address |
| `port` | `8080` | HTTP port |
| `context-path` | `/api` | Base path for REST endpoints |
| `cors.enabled` | `false` | Enable CORS |
| `cors.allowed-origins` | `[]` | Allowed origins (`*` for any) |
| `websocket.enabled` | `true` | Enable WebSocket support |
| `websocket.path` | `/ws` | WebSocket base path |

#### Disabling Admin API

For latency-sensitive deployments, disable the admin server by omitting it from the components section:

```hocon
components {
    # admin-server not included - disabled
    clock-provider { ... }
    network { ... }
    fix-engine { ... }
}
```

---

## 8. Testing Infrastructure

### 8.1 Test Script Structure

Create scripts for each test type:

```
connectivity/
└── scripts/test/
    ├── run-latency-test.bat          # FIX latency
    ├── run-latency-test.sh
    ├── run-ouch-latency-test.bat     # OUCH 4.2 latency
    ├── run-ouch-latency-test.sh
    ├── run-ouch-latency-test-v50.bat # OUCH 5.0 latency
    ├── run-ouch-latency-test-v50.sh
    ├── run-reference-test.bat        # QuickFIX/J interop
    ├── run-reference-test.sh
    ├── run-session-test.bat          # Protocol compliance
    └── run-session-test.sh
```

### 8.2 Latency Test Script Template

```bash
#!/bin/bash
# Protocol Latency Test Script

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

UBER_JAR="apps/protocol-samples/target/protocol-samples-1.0.0-SNAPSHOT-all.jar"
PORT=9200

# Default parameters
WARMUP_ORDERS=${1:-10000}
TEST_ORDERS=${2:-1000}
RATE=${3:-100}

# JVM options for low latency
JVM_OPTS="-Xms256m -Xmx512m -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:+AlwaysPreTouch"

# Start acceptor in background
echo "Starting acceptor..."
java $JVM_OPTS -jar "$UBER_JAR" --acceptor --latency > acceptor.log 2>&1 &
ACCEPTOR_PID=$!

# Wait for acceptor to start
sleep 3

# Run initiator in latency mode
echo "Running latency test..."
java $JVM_OPTS -cp "$UBER_JAR" com.example.initiator.SampleInitiator \
    --latency \
    --warmup-orders $WARMUP_ORDERS \
    --test-orders $TEST_ORDERS \
    --rate $RATE

# Cleanup
kill $ACCEPTOR_PID 2>/dev/null
```

### 8.3 Latency Measurement

`LatencyTestRunner` (FIX, `apps/fix-samples`) sends orders on a fixed-rate schedule and times
each round trip to the first ExecutionReport. The rules a new protocol's runner should follow:

- **Pace by spinning, on a schedule that never drifts.** Order `i` is due at
  `start + i * interval` (`RatePacer`); the sender spins (`Thread.onSpinWait()`) until then.
  `Thread.sleep` overshoots by tens of microseconds to milliseconds and is not used.
- **Send from the event loop thread** (`--sender loop`, the default). The runner's `PhaseSender`
  is the loop task (`NetworkEventLoop.setLoopTask`): each iteration sends the next order once
  it is due (timed phase) or as soon as flow control allows (warmup), so the schedule, the claim,
  the encode and the socket write all happen on the one busy-spinning thread, with no hand-off
  and no second thread to be descheduled. The warmup runs the same way, so the JIT warms the
  path that is measured. `--sender main` keeps the older form, below, where the calling thread
  spins on the schedule and commits to the ring for the loop to write: on a 4-vCPU host that
  thread shares a core with housekeeping and its send slip reached milliseconds at p99.99.
- **Measure from the intended send time.** A response's latency from its *scheduled* send time
  includes any wait a slow earlier order caused, so a stall cannot hide its effect on the orders
  queued behind it (coordinated omission). The latency from the *actual* send time is kept as a
  second column, and the gap between the two (send slip) is reported separately.
- **Record into HdrHistogram** (1 ns to 60 s, 3 significant digits), so 100,000+ samples give
  meaningful p99.9/p99.99 and recording allocates nothing.
- **No per-order allocation or map.** The ClOrdID carries the order index as a numeric suffix
  (`TEST123`); send times live in arrays indexed by it (`ArrayLatencyTracker`), and the response
  path parses the suffix straight from the incoming `CharSequence`. Responses with another run's
  prefix (late warmup acks), unknown or repeated indices are ignored.
- **Only the ack comes back.** Orders carry `Symbol=NOFILL`; the exchange simulator's `NOFILL*`
  fill rule (fill probability 0) acks them without a fill, and the sample acceptor sends no fills
  in latency mode. Orders stay in the simulator's order book either way (it never removes them).

```java
// --sender loop: one tick per loop iteration (PhaseSender.tick), on the loop thread
RatePacer pacer = new RatePacer(System.nanoTime() + leadNanos, ordersPerSecond);
void tick() {
    if (tracker.getPendingOrderCount() >= maxPending) return;   // flow control, never waits
    long intended = pacer.intendedSendTime(next), now = System.nanoTime();
    if (now - intended < 0) return;                             // not due yet
    tracker.recordSend(next, intended, now);
    sendOrder("TEST", next++);                                  // ClOrdID = TEST<i>, reused StringBuilder;
}                                                               // written inside commitMessage
// --sender main: the calling thread spins on the same tick (PhaseSender.sendAll)
// event loop, on ExecutionReport (New):
tracker.recordResponse(execReport.getCharSequence(FixTags.ClOrdID), System.nanoTime());
```

**Output contract.** The original summary (`  Sent: N orders, Received: N acks in T ms` and the
`| p50         |       183.45 |` table under `Latency Statistics`) is printed unchanged: the AWS
latency script (`scripts/deploy/run-aws-latency-test.sh`) parses it by taking the *last* line whose
first column is `|`, and its host check marks the measured window with `Phase 2` and
`Latency Statistics`. Everything new is printed afterwards as `key=value` lines that cannot be
mistaken for table rows:

```
  RTT from intended send (CO-corrected), us: count=100000 min=… p50=… p90=… p99=… p99.9=… p99.99=… max=… mean=…
  RTT from actual send, us: count=100000 min=… p50=… …
  Send slip (actual - intended), us: count=100000 …
```

`apps/common` `LatencyTracker` (used by the OUCH initiators) also records both histograms
(`recordSend(long intendedSendNanos)`) and prints the same two `RTT …` lines after its existing
output.

**Local runs:**

```bash
scripts\test\run-latency-test.bat 20000 100000 1000 --busy-spin --stages [--persistence]
./scripts/test/run-latency-test.sh 20000 100000 1000 --busy-spin --stages [--persistence]
```

| Flag | Effect (both JVMs) |
|------|--------------------|
| `--busy-spin` | `-Dnetwork.busy-spin-mode=true` |
| `--stages` | `-Dfix-engine.stage-timing.enabled=true`; the acceptor's stage report is printed from `acceptor.log` after the run |
| `--persistence` | adds `latency-{acceptor,initiator}-persistence.conf`: `log-messages = true`, `trace-messages = false` (as the AWS test's `--persistence`) |
| `--gc` | jstat heap monitoring of the acceptor |

The runner also prints, after the warmup, `  Warmup burst: acks=… first-ack=… p50=… p99=… max=… us,
read-cap hits initiator=N` (the warmup is unpaced, so this shows the read cap's head-of-line cost),
and after the RTT lines `  Read cap hits: initiator=N` for the timed phase. The scripts then print
the acceptor's `read cap reached N times, cap …` line from `acceptor.log` (whole connection,
warmup included).

Baseline numbers for this machine and the AWS runs they compare with are kept in
`docs/latency-baseline.md`; AWS runs are appended to `docs/latency-history.jsonl`.

### 8.4 Engine Stage Timing

Per-message stage timestamps inside `FixSession` show which part of the engine owns how much of
a round trip. Off by default; enabled engine-wide:

```hocon
fix-engine {
  stage-timing {
    enabled = true       # or -Dfix-engine.stage-timing.enabled=true
    capacity = 131072    # rows kept per session and direction (power of two)
  }
}
```

When off, each hook costs one `null` check (and `FixReader` one boolean). When on, every hook is a
`System.nanoTime()` into preallocated rings (`StageTimingRecorder`); nothing allocates.

| Row | Stamp | Where |
|-----|-------|-------|
| send | claim | `tryClaimMessage`, sending thread |
| send | commit | `commitMessage` entry (application has encoded its fields) |
| send | prepared | after `prepareForSend` (SendingTime, BodyLength, CheckSum), before the ring commit |
| send | drain | `onOutgoingFrame` on the event loop |
| send | before write | after MsgSeqNum stamping, tracing and the outbound `LogStore` write |
| send | written | `TcpChannel.FrameWrittenListener`: last byte accepted by the socket |
| receive | read | `onDataReceived` entry, after the socket read |
| receive | framed | `FixReader` found a complete message with a valid checksum (before `parseFields`) |
| receive | parsed | field index built |
| receive | dispatch | inbound persistence, CompID and sequence checks done; listeners about to run |
| receive | done | listeners returned |

The three stamps taken on the sending thread travel in 24 extra bytes at the end of the claimed
ring record, past the message's own `max-message-length` (the claim is enlarged only when timing
is on), so each message carries its own stamps whatever thread sent it; they are never written
to the socket. The event loop writes each completed row. The time the sending thread spends in
the ring commit itself (commit, plus `selector.wakeup()` when the loop may be blocked) is
recorded separately as `send.commit_call`.

**Report** (`StageTimingReport`): deltas between consecutive stamps go into HdrHistograms, one
line per stage, `stage <name> mean=… p50=… p90=… p99=… p99.9=… max=…` (µs). Means add up along
each chain to `send.total` / `recv.total`; percentiles do not.

**Scoping a run.** `FixSession.requestStageTimingReset()` clears the local rings and sends a
TestRequest with TestReqID `OMNI-STAGE-RESET`; a counterparty with stage timing on clears its own
rings when it receives it (one without just answers with a Heartbeat). `LatencyTestRunner` does
this just before `Phase 2`, prints the initiator's report after the RTT lines, and the far side —
`SampleAcceptor` locally, the exchange simulator on AWS — logs its report to the
`com.omnibridge.fix.engine.timing` logger (INFO, whitelisted in the `logback.xml` files) when the
initiator's Logout arrives.

### 8.5 JMH Micro-Benchmarks

`benchmarks/` holds JMH benchmarks of the FIX hot path. It is a module only under the
`benchmarks` profile, so default builds and `mvn verify` skip it:

```bash
mvn -Pbenchmarks -pl benchmarks -am package -DskipTests
java -jar benchmarks/target/benchmarks.jar -prof gc            # all, with allocation rates
java -jar benchmarks/target/benchmarks.jar FixReader -prof gc  # one class
```

| Benchmark | Measures |
|-----------|----------|
| `OutgoingEncodeBenchmark` | `RingBufferOutgoingMessage` wrap (header template) and a full NewOrderSingle encode + `prepareForSend`, MsgType `D` and `AE` (1- and 2-character template paths) |
| `FixReaderBenchmark` | framing, checksum and field indexing of ExecutionReports, one per read and ten per read (per message) |
| `IncomingFieldAccessBenchmark` | numeric getters on a parsed message; wrap alone; wrap + the fields a listener reads |
| `SendingTimeBenchmark` | SendingTime encoding alone (private method through a constant `MethodHandle`) |

`-prof gc` reports `gc.alloc.rate.norm` (bytes per operation); anything above 0 on these paths
is per-message garbage.

### 8.6 Session Test Framework

```java
public abstract class SessionTest {
    protected final TestContext context;

    public abstract String getName();
    public abstract void run() throws Exception;

    protected void send(OuchMessage message) {
        context.getSession().send(message);
    }

    protected OuchMessage waitForResponse(long timeoutMs) throws Exception {
        return context.getResponseQueue().poll(timeoutMs, TimeUnit.MILLISECONDS);
    }

    protected void assertMessageType(OuchMessage msg, OuchMessageType expected) {
        if (msg.getMessageType() != expected) {
            throw new AssertionError("Expected " + expected + " but got " + msg.getMessageType());
        }
    }
}

public class HeartbeatTest extends SessionTest {
    @Override
    public String getName() {
        return "HeartbeatTest";
    }

    @Override
    public void run() throws Exception {
        // Wait for heartbeat interval
        Thread.sleep(heartbeatIntervalMs + 1000);

        // Should receive heartbeat or test request
        OuchMessage msg = waitForResponse(5000);
        assertNotNull(msg, "No heartbeat received");
    }
}
```

### 8.7 Reference Testing (QuickFIX/J)

For FIX protocol, test against QuickFIX/J (`protocols/fix/reference-tester`,
`scripts/test/run-reference-test.sh`; the suite runs once per FIX version). Two conventions
keep its tests exact:

- **The counterparty answers by symbol.** The sample acceptor leaves a `NOFILL*` order
  resting, fills a `PARTIAL*` order in two halves and any other in one, rejects a
  non-positive OrderQty and answers a cancel or replace of an unknown order with an
  OrderCancelReject. A test picks the symbol for the outcome it asserts, so it never has to
  accept two outcomes.
- **Session-level tests use a session of their own** (SenderCompID + "R"), so they can
  change sequence numbers and disconnect without disturbing the shared session.

The shape of a test:

```java
public class ReferenceTest {
    private quickfix.Application quickfixApp;
    private FixEngine ourEngine;

    @Test
    public void testHeartbeat() throws Exception {
        // Start our engine as initiator
        ourEngine.connect("TEST", "localhost", 9876);

        // Wait for session
        waitForLogon(5000);

        // QuickFIX/J should receive heartbeat
        verify(quickfixApp).fromAdmin(any(Heartbeat.class), any());
    }
}
```

---

## 9. Multi-Version Protocol Support

### 9.1 Version Enum

Define protocol versions with their characteristics:

```java
public enum OuchVersion {
    V42("4.2", false, 14, "OrderToken"),
    V50("5.0", true, 4, "UserRefNum");

    private final String displayName;
    private final boolean supportsAppendages;
    private final int orderIdLength;
    private final String orderIdFieldName;

    public boolean supportsAppendages() {
        return supportsAppendages;
    }

    public int getOrderIdLength() {
        return orderIdLength;
    }
}
```

### 9.2 Version-Specific Message Classes

Organize by version in separate packages:

```
protocols/ouch/message/
├── OuchMessage.java           # Abstract base
├── OuchVersion.java           # Version enum
├── OuchMessageType.java       # Message type enum
├── EnterOrderMessage.java     # Base class (V42 layout)
├── v42/
│   ├── V42EnterOrderMessage.java    # Extends EnterOrderMessage
│   ├── V42OrderAcceptedMessage.java
│   ├── V42MessageReader.java
│   ├── V42MessageFactory.java
│   └── V42MessagePool.java
└── v50/
    ├── V50OuchMessage.java          # Base with appendage support
    ├── V50EnterOrderMessage.java    # Different layout (UserRefNum)
    ├── V50OrderAcceptedMessage.java
    ├── V50MessageReader.java
    ├── V50MessageFactory.java
    ├── V50MessagePool.java
    └── appendage/
        ├── Appendage.java
        ├── AppendageType.java
        └── PegAppendage.java
```

### 9.3 V50 Base Class with Appendages

```java
public abstract class V50OuchMessage extends OuchMessage {
    protected List<Appendage> appendages;
    protected int appendageCount;
    protected int appendagesLength;

    @Override
    public OuchVersion getVersion() {
        return OuchVersion.V50;
    }

    public abstract int getBaseMessageLength();
    public abstract int getAppendageCountOffset();

    @Override
    public int getMessageLength() {
        return getBaseMessageLength() + appendagesLength;
    }

    public int getAppendageCount() {
        if (getAppendageCountOffset() < 0) return 0;
        return getUnsignedByte(getAppendageCountOffset());
    }

    public <T extends Appendage> T getAppendage(AppendageType type) {
        for (Appendage appendage : getAppendages()) {
            if (appendage.getType() == type) {
                return (T) appendage;
            }
        }
        return null;
    }

    public V50OuchMessage addAppendage(Appendage appendage) {
        if (appendages == null) {
            appendages = new ArrayList<>();
        }
        appendages.add(appendage);
        appendageCount++;
        appendagesLength += appendage.getTotalLength();
        return this;
    }

    @Override
    public int complete() {
        // Write appendage count
        if (getAppendageCountOffset() >= 0) {
            putByte(getAppendageCountOffset(), (byte) appendageCount);
        }
        // Write appendages
        // ...
        return getBaseMessageLength() + appendagesLength;
    }
}
```

### 9.4 Version-Specific Listener Callbacks

```java
public interface OuchMessageListener<S> {
    // V42 callbacks (base types)
    default void onOrderAccepted(S session, OrderAcceptedMessage msg) {}
    default void onOrderExecuted(S session, OrderExecutedMessage msg) {}
    default void onEnterOrder(S session, EnterOrderMessage msg) {}

    // V50 callbacks (version-specific types)
    default void onOrderAcceptedV50(S session, V50OrderAcceptedMessage msg) {}
    default void onOrderExecutedV50(S session, V50OrderExecutedMessage msg) {}
    default void onEnterOrderV50(S session, V50EnterOrderMessage msg) {}

    // Generic callback for all messages
    default void onMessage(S session, OuchMessage msg) {}
}
```

### 9.5 Version-Aware Dispatching

```java
private void processIncomingMessage(OuchMessage msg) {
    boolean isV50 = msg.getVersion() == OuchVersion.V50;

    switch (msg.getMessageType()) {
        case ORDER_ACCEPTED -> {
            if (isV50) {
                var m = (V50OrderAcceptedMessage) msg;
                notifyListeners(l -> l.onOrderAcceptedV50(this, m));
            } else {
                var m = (OrderAcceptedMessage) msg;
                notifyListeners(l -> l.onOrderAccepted(this, m));
            }
        }
        // ... other message types
    }

    // Always call generic handler
    notifyListeners(l -> l.onMessage(this, msg));
}
```

---

## 10. Creating a New Protocol

### 10.1 Checklist

Follow these steps to implement a new exchange protocol:

1. **Create Module Structure**
   ```
   new-protocol/
   ├── pom.xml                    # Parent POM
   ├── message/
   │   ├── pom.xml
   │   └── src/main/java/.../
   │       ├── NewProtocolMessage.java
   │       ├── MessageType.java
   │       ├── MessageReader.java
   │       ├── MessageFactory.java
   │       └── MessagePool.java
   └── engine/
       ├── pom.xml
       └── src/main/java/.../
           ├── NewProtocolEngine.java
           ├── NewProtocolSession.java
           └── SessionState.java
   ```

2. **Define Message Classes**
   - Create base message class extending appropriate parent
   - Define field offsets as static constants
   - Implement getters/setters using buffer operations
   - Create message reader with flyweight instances
   - Create message pool for object reuse
   - Create factory for version abstraction

3. **Implement Session Layer**
   - Define state machine
   - Implement NetworkHandler interface
   - Handle login/logout/heartbeat
   - Manage sequence numbers
   - Implement message dispatching

4. **Create Engine**
   - Manage multiple sessions
   - Integrate network event loop
   - Integrate persistence
   - Integrate scheduler

5. **Create Sample Apps**
   - Acceptor application
   - Initiator application
   - Configuration files
   - Launch scripts

6. **Create Test Infrastructure**
   - Latency test script
   - Session tests
   - Reference tests (if available)

### 10.2 Example: New Binary Protocol

```java
// 1. Define message type enum
public enum NewProtocolMessageType {
    LOGIN('L'),
    LOGIN_ACK('A'),
    ORDER('O'),
    ORDER_ACK('K'),
    HEARTBEAT('H');

    private final char code;

    public static NewProtocolMessageType fromCode(byte code) {
        for (var type : values()) {
            if (type.code == (char) code) return type;
        }
        return null;
    }
}

// 2. Create base message class
public abstract class NewProtocolMessage {
    protected DirectBuffer buffer;
    protected int offset;
    protected int length;

    public abstract NewProtocolMessageType getMessageType();
    public abstract int getMessageLength();

    // Standard helper methods...
}

// 3. Create specific message class
public class OrderMessage extends NewProtocolMessage {
    public static final int MSG_TYPE_OFFSET = 0;
    public static final int ORDER_ID_OFFSET = 1;
    public static final int SYMBOL_OFFSET = 9;
    public static final int QUANTITY_OFFSET = 17;
    public static final int PRICE_OFFSET = 21;
    public static final int MESSAGE_LENGTH = 29;

    @Override
    public NewProtocolMessageType getMessageType() {
        return NewProtocolMessageType.ORDER;
    }

    public long getOrderId() {
        return buffer.getLong(offset + ORDER_ID_OFFSET, ByteOrder.BIG_ENDIAN);
    }

    public OrderMessage setOrderId(long orderId) {
        ((MutableDirectBuffer) buffer).putLong(
            offset + ORDER_ID_OFFSET, orderId, ByteOrder.BIG_ENDIAN);
        return this;
    }

    // ... other fields
}

// 4. Create session class
public class NewProtocolSession implements NetworkHandler {
    private final AtomicReference<SessionState> state =
        new AtomicReference<>(SessionState.CREATED);

    @Override
    public int onDataReceived(TcpChannel channel, DirectBuffer buffer,
                               int offset, int length) {
        // Parse and dispatch messages
        return processData(buffer, offset, length);
    }
}
```

---

## 11. Performance Considerations

### 11.1 Zero-Copy Techniques

1. **Flyweight Messages**: Wrap buffers, don't copy
2. **Ring Buffer Direct View**: ByteBuffer.slice() for socket writes
3. **Avoid String Operations**: Use byte comparisons where possible
4. **Pre-allocated Buffers**: Reuse buffers across messages

### 11.2 Lock-Free Data Structures

1. **ManyToOneRingBuffer**: Multi-producer, single-consumer
2. **AtomicReference**: State machine transitions
3. **AtomicInteger/Long**: Sequence numbers, counters
4. **Copy-on-write listeners**: `FixSession` keeps its message listeners in a volatile array
   replaced on add/remove (iterating a `CopyOnWriteArrayList` allocates an iterator per
   message); state listeners, called only on state changes, stay in a `CopyOnWriteArrayList`

### 11.3 Memory Layout

1. **Direct Buffers**: Use ByteBuffer.allocateDirect()
2. **Off-Heap**: Agrona's UnsafeBuffer
3. **Cache Alignment**: Consider field ordering
4. **Minimize Allocations**: Object pools, ThreadLocal

### 11.4 No Allocation Per Message

The event loop's work for one order (frame, parse, listener, encode the reply, write it) allocates
nothing, so a long run causes no young GCs from message traffic. The places that used to allocate,
and what they do now:

| Path | Was | Now |
|------|-----|-----|
| `IncomingFixMessage.getMsgType()` | `new String` per call | interned constant for 1- and 2-character MsgTypes; `toString()` only for longer ones |
| `IncomingFixMessage.getDouble()` | `toString()` + `Double.parseDouble` | parsed from the buffer: mantissa < 2^53 divided by an exact power of ten (up to 10^22), the same result as `Double.parseDouble`; anything else (exponent, more digits) falls back to it |
| `RingBufferOutgoingMessage.encodeSendingTime()` | `Instant` + `ZonedDateTime` per message | year/month/day from the epoch day by integer arithmetic (civil-from-days), cached per message instance until the day changes |
| `SessionConfig.getSessionId()` | `sender + "->" + target` per call (a log argument on every message) | built once |
| `FixSession` message listeners | `CopyOnWriteArrayList` iterator per message | volatile array |
| `AcceptorMessageListener` | `"ORD" + n`, `"EXEC" + n` | `setField(tag, prefix, number)` writes prefix and digits into the message |
| `FixResponseSender` (exchange simulator) | `String.valueOf(orderId)`, `"EXEC" + n` | `setField(tag, long)`, `setField(tag, prefix, number)` |
| `FixOrderAdapter` | `symbol.toString()` per order, `Order.builder()` | symbols cached by their characters (a repeat costs no String); the `Order` constructor |
| `Order` | `AtomicReference` for the state | volatile field with an `AtomicReferenceFieldUpdater` |
| `OrderType.fromFixValue()` | `values()` (clones the array) per call | lookup table by FIX character |
| `SymbolFillRule.matches()` | a regex `Matcher` per rule per order | prefix/suffix comparison for `ABC`, `ABC*`, `*ABC`, `AB*C`; the regex only for `?` or several `*` |
| `SymbolFillRule.evaluate()` | a `FillDecision` for every no-fill | one shared no-fill decision |
| `RuleBasedFillEngine.evaluate()` | list iterator | indexed loop |
| `DefaultOrderBook.addOrder()` | `sessionId + ":" + clOrdId` key String | a ClOrdID map per session (allocated at the session's first order, sized like the book) |
| `FixProtocolHandler` debug logs | varargs array and boxed qty/price per order, debug off or on | behind `isDebugEnabled()` |
| Persistence, both directions (`FixSession`) | a `byte[]` copy of the message, a `LogEntry` and its builder, `Instant.now()`; for outbound the MsgSeqNum parsed from the copy | `LogStore.write(timestamp, direction, seqNum, stream, buffer, offset, length)`: the message goes from the read buffer or the outgoing ring straight into the store; `System.currentTimeMillis()`; MsgSeqNum read from the ring |
| `ChronicleLogStore` | `computeIfAbsent` lambda per write, the message copied from the entry's array | `get` first; the bytes copied once, from off-heap memory through a reusable pointer store or from a heap array in place |
| `ChronicleLogStore` page faults | the writer takes a first-touch page fault every 4 KB of journal (1–3 µs, ~1 write in 20) and maps each new 64 MB chunk itself | a `chronicle-pretouch` daemon thread keeps `persistence.pretouch-ahead` (1 MB) faulted in past every stream's write position through the queue's own mapping (`MappedFile.acquireByteStore` + a CAS of 0 for 0 per page), every `pretouch-interval-ms`; `0` turns it off |
| `AeronLogStore` | `streamName.getBytes()` per publish | encoded once per stream; the frame encoded from the buffer |
| `DefaultOrderBook.addOrder` | `containsKey` + `put` (two hash lookups), the session's ClOrdID map found by hashing the session id | `putIfAbsent`; the last session's map remembered (one volatile read and a reference compare) |
| `SymbolFillRule.evaluate` | a `Random.nextDouble()` (a CAS on the shared seed) even for probability 0 or 1 | no draw when the outcome is fixed; `ThreadLocalRandom` otherwise |
| `RuleBasedFillEngine.evaluate`, handler counters | three-argument `log.debug` (a varargs array), `AtomicLong.incrementAndGet` (a locked add) per order | behind `isDebugEnabled()`; `lazySet(get() + 1)`, the counters having one writer |

`AcceptorAllocationTest` (`apps/fix-samples`) guards this in `mvn test`: it feeds NewOrderSingles
to a `FixSession` with the acceptor's listener in latency mode, drains the ExecutionReports to a
socket, and asserts at most 8 bytes per order on the thread
(`ThreadMXBean.getCurrentThreadAllocatedBytes`, after a JIT warm-up; it measures 0), with and
without a Chronicle store (`log-messages = true`, `trace-messages = false`). The test JVMs run
with `-da:net.openhft...`: Chronicle records a stack trace on every queue write when assertions
are enabled, which only a test JVM has. A listener
that needs a String for a field still pays for it; read fields as `CharSequence`, `int`, `long`,
`char` or `double` to stay allocation-free.

The exchange simulator keeps every order in its book, so its order path cannot be allocation-free:
`SimulatorAllocationTest` (`apps/exchange-simulator`) runs the same feed through
`FixProtocolHandler` with the real fill rules and asserts at most 320 bytes per order, which is
the retained order itself (the `Order`, its ClOrdID `String` and the byte copies `String` makes
from the off-heap field, the boxed `Long` key and two `ConcurrentHashMap` nodes; measured 312 B,
down from 1,076 B before the table above).

### 11.5 JVM Tuning

```bash
JVM_OPTS="-Xms256m -Xmx512m \
          -XX:+UseG1GC \
          -XX:MaxGCPauseMillis=10 \
          -XX:+AlwaysPreTouch \
          -Dagrona.disable.bounds.checks=true"
```

### 11.6 Latency Targets

| Percentile | Target |
|------------|--------|
| P50 | < 100 microseconds |
| P90 | < 200 microseconds |
| P99 | < 500 microseconds |
| P99.9 | < 1 millisecond |
| Max | < 5 milliseconds |

---

## 12. Metrics and Monitoring

OmniBridge uses [Micrometer](https://micrometer.io/) for application metrics, exposed in Prometheus format via the Admin API at `/api/metrics`.

### 12.1 Architecture

```
┌─────────────────────────────────────────────────────────┐
│  MetricsComponent (metrics module)                      │
│  - Wraps PrometheusMeterRegistry                        │
│  - Registers JVM binders (memory, GC, threads, CPU)     │
│  - Exposes /api/metrics via MetricsRouteProvider         │
└───────────────┬─────────────────────────────────────────┘
                │ MeterRegistry injected via
                │ ComponentProvider + reflection
    ┌───────────┼───────────┐
    │           │           │
┌───▼───┐  ┌───▼───┐  ┌───▼───┐
│  FIX  │  │ OUCH  │  │  SBE  │  Engine factories call
│Engine │  │Engine │  │Engine │  engine.setMeterRegistry()
└───┬───┘  └───┬───┘  └───┬───┘
    │          │          │
    │  session.bindMetrics(registry)
    │          │          │
┌───▼───┐  ┌──▼────┐  ┌─▼──────────────────────┐
│FixSes │  │OuchSes│  │SbeSession (base)        │
│sion   │  │sion   │  │  ├─ ILink3Session        │
│       │  │       │  │  ├─ OptiqSession         │
│       │  │       │  │  └─ PillarSession        │
└───────┘  └───────┘  └────────────────────────────┘
```

The `MetricsComponent` is created early in the component lifecycle (no dependencies). Engine factories access it via reflection to avoid a hard compile-time dependency:

```java
// In SbeEngineFactory.create() / FixEngineFactory.create()
Class<?> metricsClass = Class.forName("com.omnibridge.metrics.MetricsComponent");
Object metricsComponent = provider.getComponent(metricsClass.asSubclass(Component.class));
MeterRegistry registry = (MeterRegistry) metricsComponent.getClass()
    .getMethod("getMeterRegistry").invoke(metricsComponent);
engine.setMeterRegistry(registry);
```

When sessions are added to an engine, `SbeEngine.addSession()` / `FixEngine.addSession()` calls `session.bindMetrics(meterRegistry)` to pre-resolve all meters.

### 12.2 Base Session Metrics

The base session classes (`SbeSession`, `FixSession`) register common metrics in `bindMetrics(MeterRegistry)`:

| Metric | Type | Description |
|--------|------|-------------|
| `omnibridge.session.state` | Gauge | Session state ordinal |
| `omnibridge.session.connected` | Gauge (0/1) | TCP connected |
| `omnibridge.session.logged_on` | Gauge (0/1) | Fully authenticated |
| `omnibridge.messages.received.total` | Counter | Messages received |
| `omnibridge.messages.sent.total` | Counter | Messages sent |
| `omnibridge.session.disconnect.total` | Counter | Disconnections |
| `omnibridge.session.connect_failed.total` | Counter | Connection failures |
| `omnibridge.message.processing.time` | DistributionSummary (ns) | Processing latency (p50/p90/p95/p99/p99.9) |
| `omnibridge.sequence.outgoing` | Gauge | Current outgoing sequence number |
| `omnibridge.sequence.incoming_expected` | Gauge | Expected incoming sequence number |

All metrics are tagged with `session_id`, `protocol`, and `role` (initiator/acceptor).

### 12.3 Protocol-Specific Metrics

Protocol subclasses override `bindMetrics()` to add protocol-specific counters:

**FIX Protocol:**
| Metric | Description |
|--------|-------------|
| `omnibridge.session.logon.total` | Logon count |
| `omnibridge.session.logout.total` | Logout count |
| `omnibridge.heartbeat.sent.total` | Heartbeats sent |
| `omnibridge.heartbeat.received.total` | Heartbeats received |
| `omnibridge.heartbeat.test_request.sent.total` | Test requests sent |
| `omnibridge.messages.rejected.total` | Session-level rejects |
| `omnibridge.heartbeat.interval.seconds` | Configured heartbeat interval |

**CME iLink 3:**
| Metric | Description |
|--------|-------------|
| `omnibridge.ilink3.negotiation.total` | Negotiation attempts |
| `omnibridge.ilink3.establishment.total` | Establishment attempts |
| `omnibridge.ilink3.termination.total` | Termination count |
| `omnibridge.heartbeat.sent.total` | Sequence messages sent |
| `omnibridge.heartbeat.received.total` | Sequence messages received |
| `omnibridge.heartbeat.interval.seconds` | Keep alive interval |

**Euronext Optiq:**
| Metric | Description |
|--------|-------------|
| `omnibridge.session.logon.total` | Logon count |
| `omnibridge.session.logout.total` | Logout count |
| `omnibridge.heartbeat.sent.total` | Heartbeats sent |
| `omnibridge.heartbeat.received.total` | Heartbeats received |
| `omnibridge.messages.rejected.total` | Reject messages |
| `omnibridge.heartbeat.interval.seconds` | Heartbeat interval |

**NYSE Pillar:**
| Metric | Description |
|--------|-------------|
| `omnibridge.session.logon.total` | Login count |
| `omnibridge.pillar.stream.open.total` | Stream open count |
| `omnibridge.heartbeat.sent.total` | Heartbeats sent |
| `omnibridge.heartbeat.received.total` | Heartbeats received |
| `omnibridge.messages.rejected.total` | Order/cancel/replace rejects |
| `omnibridge.heartbeat.interval.seconds` | Heartbeat interval |

### 12.4 Hot-Path Rules

Metrics instrumentation in a low-latency engine must follow these rules:

1. **Pre-resolve all meters** in `bindMetrics()` during session initialization. Store as instance fields. Never call `registry.counter()` on the hot path.

2. **Use `Counter.increment()`** — same cost as `AtomicLong.incrementAndGet()`. No allocations.

3. **Use `DistributionSummary.record(nanos)`** for latency — not `Timer.record(Runnable)` which creates wrapper objects.

4. **Use `Gauge.builder().register()` with lambda** — supplier is captured once, evaluated only during Prometheus scrape (off the hot path).

5. **Never create `Tag` objects on the hot path** — use `Tags.of()` during init.

6. **Null-check before increment** — `if (counter != null) counter.increment()`. This keeps metrics optional and avoids NPE when no registry is bound.

```java
// GOOD: Pre-resolved in bindMetrics(), null-safe increment on hot path
private Counter messagesReceivedCounter;

public void bindMetrics(MeterRegistry registry) {
    messagesReceivedCounter = Counter.builder("omnibridge.messages.received.total")
            .tags(sessionTags).register(registry);
}

protected void processMessage(SbeMessage msg) {
    if (messagesReceivedCounter != null) {
        messagesReceivedCounter.increment();  // ~20ns, no allocation
    }
}

// BAD: Creates Tag objects on every message — allocations on hot path
protected void processMessage(SbeMessage msg) {
    registry.counter("messages.received", "type", msg.getType()).increment();
}
```

### 12.5 Adding Metrics to a New Protocol

When implementing a new protocol, follow these steps to add metrics:

1. **Add `getProtocolName()`** — return a string identifier (e.g., `"MyProtocol"`):

```java
@Override
protected String getProtocolName() {
    return "MyProtocol";
}
```

2. **Declare counter fields** — add private `Counter` fields for protocol-specific events:

```java
private Counter handshakeCounter;
private Counter heartbeatSentCounter;
private Counter heartbeatReceivedCounter;
private Counter rejectCounter;
```

3. **Override `bindMetrics()`** — call `super.bindMetrics()` first, then register protocol-specific meters:

```java
@Override
public void bindMetrics(MeterRegistry registry) {
    super.bindMetrics(registry);  // registers base session metrics
    if (registry == null) return;

    Tags sessionTags = Tags.of(
            "session_id", sessionId,
            "protocol", "MyProtocol",
            "role", isInitiator ? "initiator" : "acceptor"
    );

    handshakeCounter = Counter.builder("omnibridge.myprotocol.handshake.total")
            .tags(sessionTags).description("Handshake count").register(registry);
    // ... more counters
}
```

4. **Increment counters** — add null-safe increments at the appropriate points in message handlers:

```java
private void handleHandshakeAck(HandshakeAckMessage msg) {
    if (handshakeCounter != null) {
        handshakeCounter.increment();
    }
    // ... rest of handler
}
```

5. **Engine factory injection** — if using `SbeEngineFactory`, MeterRegistry injection is automatic. For custom factories, follow the reflection pattern in `FixEngineFactory`.

---

## Appendix A: Key Classes Reference

### Core Framework

| Module | Class | Purpose |
|--------|-------|---------|
| Config | Component | Lifecycle interface with HA support |
| Config | ComponentState | Lifecycle state enum (UNINITIALIZED, INITIALIZED, ACTIVE, STANDBY, STOPPED) |
| Config | ComponentFactory | Factory interface for creating components |
| Config | ComponentProvider | Interface for accessing components |
| Config | ComponentRegistry | Interface for registering factories |
| Config | ComponentDefinition | Parses component definitions from HOCON |
| Config | DefaultComponentProvider | Full implementation with config-driven loading |
| Config | LifeCycleComponent | Orchestrates multiple component lifecycles |
| Config | AbstractComponent | Base class for components |
| Config | ConfigLoader | HOCON configuration loading |

### Factory Classes

| Module | Factory Class | Creates |
|--------|---------------|---------|
| Config | ClockProviderFactory | ClockProvider |
| Config | SessionSchedulerFactory | SessionScheduler |
| Config | SessionManagementServiceFactory | SessionManagementService |
| Network | NetworkEventLoopFactory | NetworkEventLoop |
| Persistence | LogStoreFactory | LogStore (MemoryMappedLogStore) |
| FIX Engine | FixEngineFactory | FixEngine |
| OUCH Engine | OuchEngineFactory | OuchEngine |
| Admin | AdminServerFactory | AdminServer |
| Metrics | MetricsFactory | MetricsComponent |

### Session Management

| Module | Class | Purpose |
|--------|-------|---------|
| Config | SessionScheduler | Session timing and scheduling |
| Config | SessionManagementService | Unified session registry interface |
| Config | DefaultSessionManagementService | Thread-safe session management impl |
| Config | ManagedSession | Protocol-agnostic session interface |
| Config | SessionConnectionState | Common session state enum |
| Config | SessionStateChangeListener | State change notifications |

### Network Layer

| Module | Class | Purpose |
|--------|-------|---------|
| Network | NetworkEventLoop | NIO event loop |
| Network | TcpChannel | Per-connection ring buffer (FrameWrittenListener for stage timing) |
| Network | NetworkHandler | I/O callbacks |

### Protocol Engines

| Module | Class | Purpose |
|--------|-------|---------|
| FIX Message | IncomingFixMessage | Flyweight parser |
| FIX Message | RingBufferOutgoingMessage | Zero-copy encoder |
| FIX Engine | FixSession | Session state machine |
| FIX Engine | FixSessionAdapter | ManagedSession wrapper for FIX |
| FIX Engine | FixEngine | Multi-session manager |
| FIX Engine | StageTimingRecorder | Per-message stage timestamp rings (stage timing) |
| FIX Engine | StageTimingReport | Per-stage HdrHistograms and report text |
| OUCH Message | OuchMessage | Base flyweight |
| OUCH Message | V42*/V50* | Version-specific messages |
| OUCH Engine | OuchSession | Session state machine |
| OUCH Engine | OuchSessionAdapter | ManagedSession wrapper for OUCH |
| OUCH Engine | OuchEngine | Multi-session manager |
| SBE Message | SbeMessage | Abstract base flyweight for SBE protocols |
| SBE Message | SbeMessageHeader | 8-byte SBE header encoding |
| SBE Message | SbeMessageFactory | Message creation/reading interface |
| SBE Message | SbeGroup | Repeating groups support |
| SBE Message | SbeVarData | Variable-length data support |
| SBE Engine | SbeSession | Abstract session base class |
| SBE Engine | SbeSessionState | Session state enum |
| SBE Engine | SbeSessionAdapter | ManagedSession wrapper for SBE |
| SBE Engine | SbeEngine | Abstract multi-session manager |

### Admin API

| Module | Class | Purpose |
|--------|-------|---------|
| Admin | AdminServer | Javalin-based HTTP/WebSocket server |
| Admin | AdminServerConfig | Server configuration (host, port, CORS, etc.) |
| Admin | RouteProvider | Interface for REST route registration |
| Admin | SessionRoutes | REST endpoints for session management |
| Admin | WebSocketHandler | Interface for WebSocket handlers |
| Admin | SessionStateWebSocket | Real-time session state updates via WebSocket |

### Applications

| Module | Class | Purpose |
|--------|-------|---------|
| Apps Common | ApplicationBase | Base class with lifecycle hooks |
| Apps Common | LatencyTracker | Latency measurement utility (HdrHistogram, intended-send column) |
| FIX Samples | LatencyTestRunner | FIX latency run: paced orders, summary, stage report |
| FIX Samples | ArrayLatencyTracker | Index-keyed send times, CO-corrected HdrHistograms |
| FIX Samples | RatePacer | Fixed-rate, spin-wait send schedule |
| Benchmarks | *Benchmark | JMH micro-benchmarks of encode, parse, field access, SendingTime |
| Metrics | MetricsComponent | PrometheusMeterRegistry wrapper component |
| Metrics | MetricsConfig | HOCON config parsing for metrics |
| Metrics | MetricsFactory | ComponentFactory for MetricsComponent |
| Metrics | MetricsRouteProvider | `/api/metrics` Prometheus endpoint |

---

## Appendix B: File Paths Quick Reference

```
/config/src/main/java/com/omnibridge/config/
    Component.java              # Lifecycle interface
    ComponentState.java         # State enum
    ComponentFactory.java       # Factory interface
    ComponentDefinition.java    # Config-driven component definition
    AbstractComponent.java      # Base component implementation
    LifeCycleComponent.java     # Multi-component orchestrator
    ConfigLoader.java           # HOCON loading

/config/src/main/java/com/omnibridge/config/provider/
    ComponentProvider.java      # Component access interface
    ComponentRegistry.java      # Factory registration interface
    DefaultComponentProvider.java # Full implementation

/config/src/main/java/com/omnibridge/config/factory/
    ClockProviderFactory.java
    SessionSchedulerFactory.java
    SessionManagementServiceFactory.java

/config/src/main/java/com/omnibridge/config/session/
    SessionManagementService.java
    DefaultSessionManagementService.java
    ManagedSession.java
    SessionConnectionState.java
    SessionStateChangeListener.java

/network/src/main/java/com/omnibridge/network/
    NetworkEventLoop.java, TcpChannel.java, NetworkHandler.java

/network/src/main/java/com/omnibridge/network/factory/
    NetworkEventLoopFactory.java

/persistence/src/main/java/com/omnibridge/persistence/
    LogStore.java, MemoryMappedLogStore.java

/persistence/src/main/java/com/omnibridge/persistence/factory/
    LogStoreFactory.java

/admin/src/main/java/com/omnibridge/admin/
    AdminServer.java             # HTTP/WebSocket server component
    config/AdminServerConfig.java

/admin/src/main/java/com/omnibridge/admin/factory/
    AdminServerFactory.java

/admin/src/main/java/com/omnibridge/admin/routes/
    RouteProvider.java           # Interface for REST route providers
    SessionRoutes.java           # Session management REST endpoints

/admin/src/main/java/com/omnibridge/admin/websocket/
    WebSocketHandler.java        # Interface for WebSocket handlers
    SessionStateWebSocket.java   # Real-time session state updates

/protocols/fix/message/src/main/java/com/omnibridge/fix/message/
    IncomingFixMessage.java, RingBufferOutgoingMessage.java, FixReader.java

/protocols/fix/engine/src/main/java/com/omnibridge/fix/engine/
    FixEngine.java
    session/FixSession.java
    session/FixSessionAdapter.java
    timing/StageTimingRecorder.java, timing/StageTimingReport.java

/protocols/fix/engine/src/main/java/com/omnibridge/fix/engine/factory/
    FixEngineFactory.java

/protocols/ouch/message/src/main/java/com/omnibridge/ouch/message/
    OuchMessage.java, OuchVersion.java
    v42/*.java, v50/*.java

/protocols/ouch/engine/src/main/java/com/omnibridge/ouch/engine/
    OuchEngine.java
    session/OuchSession.java
    session/OuchSessionAdapter.java

/protocols/ouch/engine/src/main/java/com/omnibridge/ouch/engine/factory/
    OuchEngineFactory.java

/protocols/sbe/message/src/main/java/com/omnibridge/sbe/message/
    SbeMessage.java             # Abstract base flyweight for SBE protocols
    SbeMessageHeader.java       # 8-byte SBE message header
    SbeMessageType.java         # Message type interface
    SbeSchema.java              # Schema definition interface
    SbeMessageReader.java       # Abstract message reader
    SbeMessagePool.java         # Thread-local message pooling
    SbeMessageFactory.java      # Factory interface
    SbeGroup.java               # Repeating groups base class
    SbeVarData.java             # Variable-length data utilities

/protocols/sbe/engine/src/main/java/com/omnibridge/sbe/engine/
    SbeEngine.java              # Abstract base engine
    session/SbeSession.java     # Abstract base session
    session/SbeSessionState.java # Session state enum
    session/SbeSessionAdapter.java # ManagedSession wrapper
    config/SbeSessionConfig.java # Session configuration base
    config/SbeEngineConfig.java # Engine configuration base
    factory/SbeEngineFactory.java # Abstract component factory

/metrics/src/main/java/com/omnibridge/metrics/
    MetricsComponent.java       # PrometheusMeterRegistry wrapper
    MetricsConfig.java          # HOCON metrics configuration
    MetricsFactory.java         # ComponentFactory for MetricsComponent
    MetricsRouteProvider.java   # /api/metrics Prometheus endpoint

/apps/common/src/main/java/com/omnibridge/apps/common/
    ApplicationBase.java        # Application lifecycle hooks
    LatencyTracker.java

/apps/fix-samples/src/main/java/com/omnibridge/apps/fix/initiator/
    LatencyTestRunner.java, ArrayLatencyTracker.java, RatePacer.java

/apps/fix-samples/src/main/resources/
    latency-acceptor.conf, latency-initiator.conf
    latency-acceptor-persistence.conf, latency-initiator-persistence.conf

/benchmarks/src/main/java/com/omnibridge/benchmarks/
    OutgoingEncodeBenchmark.java, FixReaderBenchmark.java,
    IncomingFieldAccessBenchmark.java, SendingTimeBenchmark.java

/apps/common/src/main/resources/
    components.conf             # Base component definitions for all apps
```

---

*Document Version: 1.10*
*Last Updated: October 2026*
*Changes:
- Section 4.3: the busy-spin loop must not allocate; drain loop walks a key snapshot instead of
  iterating `selector.keys()`
- Section 8: latency measurement rules (spin pacing, coordinated-omission-corrected HdrHistograms,
  index-keyed tracker, output contract), engine stage timing (8.4), JMH benchmarks module (8.5)
- Added Section 12: Metrics and Monitoring with Micrometer bindMetrics() pattern
- Documented hot-path instrumentation rules for zero-allocation metrics
- Added protocol-specific metrics catalog (FIX, iLink 3, Optiq, Pillar)
- Added MetricsComponent, MetricsFactory, MetricsRouteProvider to appendices
- Restructured module hierarchy: all protocols now under protocols/ directory
  - protocols/fix/, protocols/ouch/, protocols/sbe/
  - SBE-based protocols (ilink3, optiq, pillar) under protocols/sbe/
- Added NYSE Pillar binary protocol implementation
- Added SBE (Simple Binary Encoding) base module for iLink 3, Optiq, and Pillar support
- Added SBE message base classes (SbeMessage, SbeMessageHeader, SbeGroup, SbeVarData)
- Added SBE engine base classes (SbeSession, SbeEngine, SbeSessionState)
- Updated Appendices A and B with SBE classes and file paths
- Added Section 6.12: Base Components Configuration (components.conf)
- Added Section 7: Admin API with REST and WebSocket documentation
- Expanded Section 6 with comprehensive ComponentFactory framework documentation
- Added config-driven component loading with dependency resolution
- Added application lifecycle hooks (preStart/postStart) pattern*
