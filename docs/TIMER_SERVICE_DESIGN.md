# Event-Loop Timer Service: Design and Plan

Status: proposal. Nothing described here is implemented yet.

## 1. Problem

Time-driven work runs today on threads other than the event loop, by polling once a second:

| Work | Where it runs now | Consequence |
|------|-------------------|-------------|
| FIX Heartbeat, TestRequest, TestRequest timeout, repeat of an unanswered ResendRequest | `FixEngine-Scheduler` thread, `checkHeartbeats()` every second | Up to 1 s late; a second thread reads and changes session state (`testRequestPending`, `lastSentTime`, state transitions) |
| FIX start/end times, end-of-day | Same thread, every second and every minute | As above |
| Named schedules | `SessionScheduler` thread, fixed interval | Listeners (connect, disconnect, reset) run off the loop |
| Reconnect | Same thread, `checkReconnects()` every second: a dropped FIX initiator is reconnected after `reconnect-interval`, at most `max-reconnect-attempts` times in a row | Up to 1 s late; decided off the loop. OUCH and SBE initiators do not reconnect |
| iLink 3 and Optiq heartbeats | `sendHeartbeats()` exists, nothing calls it | Never sent on our initiative |
| Logon, logout and connect timeouts | None | A peer that never answers leaves the session waiting |

The goal is one mechanism that runs these on the event-loop thread, so session logic is
single-threaded, deadlines are precise, and the missing timers have an obvious place to live.

## 2. Design

### 2.1 Where it sits in the loop

```
queued tasks ─► TIMERS ─► loop task ─► drain rings ─► poll (read sockets) ─► drain rings
```

Each iteration the loop reads the clock once, and if the earliest deadline has passed it runs
the expired callbacks, before the next poll. A message a callback commits is written inside the
commit (`write-on-loop-commit`) or by the drain that follows.

### 2.2 Interfaces

The interface goes in `config` (package `com.omnibridge.config.timer`) so that
`SessionScheduler`, which lives there, can use it without depending on `network`. The
implementation goes in `network`.

```java
public interface TimerService {
    long NO_TIMER = -1;

    /** One-shot timer, delayNanos from now. Loop thread only. Returns a timer id. */
    long scheduleAfter(long delayNanos, TimerHandler handler);

    /** One-shot timer at an absolute deadline on the service's monotonic clock. */
    long scheduleAt(long deadlineNanos, TimerHandler handler);

    /** True if the timer was pending and is now cancelled. Loop thread only. */
    boolean cancel(long timerId);

    /** The monotonic time read at the start of the current iteration. */
    long nowNanos();
}

@FunctionalInterface
public interface TimerHandler {
    void onTimer(long timerId, long nowNanos);
}
```

- **One-shot only.** A repeating timer is a handler that schedules itself again. This keeps
  drift policy (fixed rate or fixed delay) with the caller and the wheel simple.
- **Loop thread only.** `schedule*` and `cancel` assert `isInEventLoop()`. Other threads (admin
  API, application threads) go through `NetworkEventLoop.execute(...)`, as they do today for
  anything else that must run on the loop. No locks or concurrent structures in the service.
- **Access.** `NetworkEventLoop.timers()` returns the loop's service. Each loop has its own; a
  session's timers belong to the loop that owns its channel.

### 2.3 Implementation: `EventLoopTimerService`

- **Structure.** Agrona's `DeadlineTimerWheel` (already a dependency): O(1) schedule and
  cancel, no allocation once its spokes are sized. Tick resolution 2^20 ns (about 1 ms), 1,024
  ticks per wheel, initial spoke allocation sized for the expected timer count. Timer id to
  handler in a pre-sized `Long2ObjectHashMap`. Handlers are long-lived objects owned by
  sessions (one field per timer purpose), so arming and re-arming allocates nothing.
- **Clock.** `ClockProvider.nanoTime()`, the monotonic source, for all deadlines. Wall-clock
  time is used only by callers that need it (section 2.6). `NetworkEventLoop` obtains the
  `ClockProvider` from its `ComponentProvider` (the `network` component already depends on
  `clock-provider`) and falls back to `ClockProvider.system()` when built by hand.
- **Per-iteration cost.** One `nanoTime()` read and one comparison against the cached next
  deadline. The wheel is polled only when that deadline has passed. If no timer is armed the
  comparison is against `Long.MAX_VALUE`.
- **Bounded work.** At most `network.timers.max-expirations-per-iteration` callbacks (default
  16) per iteration; the rest run on the next one, so a burst of expirations cannot hold up
  socket reads.
- **Errors.** An exception in a callback is logged and the loop continues, as for tasks.
- **Blocking mode.** When the loop is not busy-spinning, the poll timeout becomes
  `min(select-timeout-ms, time to the next deadline)`, rounded up to a millisecond. Timers are
  only armed on the loop thread, so the timeout computed just before the poll is always
  current; no wakeup is needed.
- **F-Stack.** That transport requires busy-spin and calls `iterate()` from its own poll loop,
  so timers work unchanged.
- **Shutdown.** `stop()` discards pending timers; handlers are not called.

### 2.4 Heartbeats without per-message timer churn

Re-arming a timer on every message sent or received would put two wheel operations on the hot
path. Instead the session keeps what it has today, the two timestamps, and owns **one** timer:

```
deadline = min(lastSentNanos + heartbeatInterval,
               lastReceivedNanos + heartbeatInterval * 1.5)
```

When the timer fires the session re-checks both conditions against `nowNanos`: send a
Heartbeat if the send side is due, send a TestRequest (or disconnect on a pending one) if the
receive side is due, then re-arm at the new `deadline`. Traffic only moves the timestamps; the
timer fires, finds nothing due and re-arms. The hot path stays at one timestamp store per
message, and that store can use `timers.nowNanos()` in place of the two
`clockProvider.currentTimeMillis()` calls it makes per message today.

The timer is armed on logon and cancelled on logout or disconnect.

### 2.5 Connect, reconnect and handshake timeouts

All armed and handled on the loop, per session:

| Timer | Armed | Fires |
|-------|-------|-------|
| Connect timeout | `connect()` | Close the pending endpoint, treat as connect failure |
| Reconnect | Disconnect or connect failure of an enabled initiator inside its schedule | `connect()`; attempt count checked against `max-reconnect-attempts`, reset on logon |
| Logon timeout | Logon sent | Disconnect |
| Logout timeout | Logout sent | Disconnect |

This moves the reconnect that `FixEngine.checkReconnects` does on the scheduler today onto the
loop, with the same `reconnect-interval` and `max-reconnect-attempts` rules. An optional
backoff multiplier can be added to the session config later without changing the mechanism.

### 2.6 Session schedules and end-of-day

Schedules are wall-clock and time-zone based, so they need care on a monotonic timer:

- For each session the scheduler computes the next transition (start, end or reset) as an
  `Instant`, converts it to a delay with the wall clock, and arms a timer at
  `min(that delay, 60 s)`. On firing it re-evaluates. The 60 s cap bounds the error from
  wall-clock steps and daylight-saving changes, and keeps the `java.time` allocation to once a
  minute per session instead of once a second.
- `SessionScheduler` takes an optional `TimerService`. With one, it uses timers and its
  listeners run on the loop thread; without one (a process with no event loop) it keeps its
  executor. The `session-scheduler` component gains a dependency on `network`.
- `FixEngine`'s built-in start/end and end-of-day checks move to the same pattern, and the
  `FixEngine-Scheduler` thread is removed.

### 2.7 Other protocols

`SbeEngine` arms a per-session keep-alive timer using the lazy pattern of 2.4, which finally
drives iLink 3 `Sequence` and Optiq heartbeats. OUCH gets SoupBinTCP heartbeats the same way
once its login exchange is implemented.

### 2.8 Rules for callbacks

Callbacks run on the event loop and are held to its rules: no blocking, no allocation in
steady state, return quickly. Anything slow (a large resend, file work) must be handed to
another thread. Callbacks may schedule and cancel timers, including their own.

### 2.9 Observability

Gauges and counters through the existing event-loop metrics binder: pending timers, timers
fired, callbacks deferred by the per-iteration limit, maximum lateness (fire time minus
deadline) and maximum callback duration. Lateness above a threshold logs once per interval,
not per event.

## 3. Alternatives considered

| Option | Why not |
|--------|---------|
| Keep the scheduler thread, post each tick to the loop with `execute()` | Single-threaded session logic, but still 1 s granularity and a queue hand-off per tick |
| Binary heap of deadlines | O(log n) schedule and cancel, cancel needs a handle index; the wheel is O(1) and already on the classpath |
| Re-arm heartbeat timers on every message | Two wheel operations per message on the hot path for no gain over the lazy deadline |
| Read the clock every N iterations | Saves about 20 ns per spin at the cost of a tunable and worse precision in blocking mode; revisit only if the latency A/B shows a cost |

## 4. Plan

Each phase is one change set that builds, passes the unit, session and reference suites, and
is safe to ship on its own.

| Phase | Work | Verification |
|------:|------|--------------|
| 1 | `TimerService` and `TimerHandler` in `config`; `EventLoopTimerService` in `network`; `NetworkEventLoop.timers()`; clock from `ClockProvider`; poll timeout capped by the next deadline; metrics. No consumers yet. | Unit tests with `ControllableClock` over the fake transport: fire order, cancel, re-arm from a callback, expiration limit, exception in a callback, blocking-mode timeout, no allocation per iteration or per re-arm. Latency A/B (local and AWS) against the previous jar to confirm no change. |
| 2 | FIX heartbeat, TestRequest and its timeout on the lazy timer; the repeat of an unanswered ResendRequest; logon and logout timeouts. `fix-engine.timers = loop` (default) or `scheduler` kept for one release as a fallback. | `HeartbeatTest`, `HeartbeatTimeoutTest`, `TestRequestTest`, `ZeroHeartbeatIntervalTest`, `LogoutAcknowledgmentTest`; new unit tests that advance the clock and assert exact send times; reference suite against QuickFIX/J. |
| 3 | Connect timeout for FIX initiators; their reconnect (interval and attempt limit, on the scheduler today) moved to loop timers. | `MaxReconnectAttemptsTest`, `AutoReconnectTest`, `MultipleReconnectTest`, `ConcurrentReconnectTest`, `FixEngineReconnectTest`; new unit tests for the connect timeout. |
| 4 | `SessionScheduler` and FIX start/end/end-of-day on timers; remove `FixEngine-Scheduler`; admin enable/disable routed through `execute()`. | `SchedulerTester`, scheduler unit tests with a controllable clock including a daylight-saving transition and a wall-clock step. |
| 5 | SBE keep-alive timers (iLink 3, Optiq, Pillar); reconnect for OUCH and SBE initiators. | New unit tests per protocol; simulator sessions stay established past the keep-alive interval. |
| 6 | Remove the `scheduler` fallback; update `docs/PROTOCOL_ARCHITECTURE.md` (4.3, 5.3) and `docs/DESIGN.md` (5.1, 8, 10); record the latency run in `docs/latency-baseline.md`. | Full CI; AWS latency run appended to `docs/latency-history.jsonl`. |

## 5. Risks

- **Hot-path cost.** One clock read per busy-spin iteration. Measured in phase 1 before any
  consumer is moved; the fallback in section 3 exists if it shows.
- **A slow callback delays every session on the loop.** Mitigated by the expiration limit, the
  callback rules and the callback-duration metric.
- **Behaviour change in timing.** Heartbeats become exact where they were up to a second late;
  counterparties see no protocol difference, but tests that relied on the slack need review.
- **Listener threading.** Schedule listeners move to the loop thread. Application listeners
  that block must be changed; this is called out in the phase 4 release note.
- **Wall-clock jumps.** Bounded to 60 s by the re-evaluation cap in section 2.6.
