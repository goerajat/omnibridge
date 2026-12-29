# TODO for the next session

Written 2026-12-28 at the end of a review and design session. No engine code was changed in
that session: it produced documents only, plus one Javadoc edit and two CI step renames.

## What the last session produced

| Document | Content |
|----------|---------|
| `docs/DESIGN.md` | Design overview of the code base; section 13 lists known gaps |
| `docs/REBUILD_PLAN.md` | Module sequence and prompts for rebuilding the project |
| `docs/TIMER_SERVICE_DESIGN.md` | Proposal: timers run on the event loop (heartbeats, timeouts, reconnect, schedules) |
| `docs/COMMAND_CONTROL_DESIGN.md` | Proposal: fuller session command and control, with auth and audit |
| `docs/METRICS_WIRING_DESIGN.md` | Proposal: wire the event-loop, network and persistence metrics without hot-path cost |
| `README.md`, `ui.md`, `docs/PROTOCOL_ARCHITECTURE.md` 2.1, AWS guides | Brought in line with the code |

## 1. Decisions needed from the owner

- [ ] **Build order** of the three proposals. Recommended: timer service phase 1, then metrics
      wiring (it reuses the timer service's per-iteration clock read), then command and control.
- [ ] **Admin API authentication default**: off for one release with a startup warning, then
      on (as proposed), or on immediately (safer; breaks the current OmniView proxy and deploy
      validation until they send tokens).
- [ ] **Forced sequence-number changes on a logged-on session**: operator role (as proposed) or
      admin only.
- [ ] **Bulk enable/disable**: keep behind admin role and `confirm=true`, or remove.
- [ ] **Schedule listeners on the event-loop thread** (timer service phase 4): acceptable for
      existing application listeners?

## 2. Environment

- [x] **Maven picked up JDK 17 on the development machine** (a user-level `JAVA_HOME`
      overrides the machine-level one, which is Corretto 25). `mavenrc_pre.cmd` and `.mavenrc`
      in the user's home directory now set `JAVA_HOME` to Corretto 25 for Maven only.
- [ ] **The Windows Aeron replication script needs port 8080**, the remote store's admin port.
      Another program on the development machine holds it, so
      `run-aeron-replication-test.bat` fails validation there; give the script a port option
      or a test conf with another port.
- [ ] Confirm CI is green on the latest `master` commit before starting code changes. It
      passed on every commit up to `7441ff8` (2026-12-29).

## 3. Leads to confirm before building on them

Each was found by reading the code and not by running it.

- [x] **FIX reconnect settings were unused.** Confirmed, and implemented on the engine's
      one-second scheduler (`FixEngine.checkReconnects`, `FixEngineReconnectTest`,
      `AutoReconnectTest`; `MaxReconnectAttemptsTest` now asserts the exact attempt count).
- [ ] **iLink 3 and Optiq heartbeats are never driven.** `ILink3Engine.sendHeartbeats()` and
      `OptiqEngine.sendHeartbeats()` have no callers. Confirm by leaving a simulator session
      idle past its keep-alive interval.
- [x] **FIX resend ordering.** Confirmed and fixed with `FixSessionResendTest`: the answer
      now goes out in MsgSeqNum order with correct gap fills, PossDupFlag and OrigSendingTime,
      is not journalled, and survives a full ring; one gap sends one ResendRequest.
- [ ] **The `enabled` flag is not enforced.** Confirmed by search: nothing in the engines reads
      it. Reproduce: disable a scheduled session and watch whether it reconnects.
- [ ] **Possible allocation in `PersistenceMetricsBinder.recordWrite`** (capturing lambda in
      `computeIfAbsent`). Only matters once the binder is wired; check with JFR.
- [ ] **Dashboards and alert rules** in `infrastructure/docker` may reference the
      `omnibridge.eventloop.*`, `omnibridge.network.bytes.*`, `omnibridge.network.connections.*`
      and `omnibridge.persistence.*` series, which are not published.

## 4. Implementation backlog

In recommended order. Each item is one change set with tests; the phase numbers refer to the
plan tables in the design documents.

- [ ] **Timer service phase 1**: `TimerService` in `config`, `EventLoopTimerService` in
      `network`, no consumers; unit tests with `ControllableClock`; latency A/B.
- [ ] **Metrics wiring steps 1–4**: loop-owned fields exposed as function meters, iteration
      maximum, per-stream persistence counts, latency A/B and JFR check.
- [ ] **Timer service phase 2**: FIX heartbeat, TestRequest, logon and logout timeouts on the
      loop.
- [ ] **Timer service phase 3**: connect timeout; move reconnect (now on the one-second
      scheduler, with the attempt limit) onto loop timers.
- [ ] **Command and control phases 1–2**: command model, commands executed on the event loop,
      enforced admin state, graceful disable.
- [ ] **Command and control phase 3**: new FIX commands and routes.
- [ ] **Timer service phase 4**: schedules and end-of-day on timers; remove
      `FixEngine-Scheduler`.
- [ ] **Command and control phases 4–5**: authentication, roles, audit.
- [ ] **Timer service phase 5 and command and control phase 6**: other protocols; OmniView.
- [ ] **Closing phases**: remove fallbacks, flip the auth default, update the documents.

## 5. Known gaps not yet covered by a design

From `docs/DESIGN.md` section 13.

- [ ] OUCH has no SoupBinTCP login or heartbeats; sessions jump straight to logged-in.
- [x] `ChronicleLogStore` looks entries up by sequence number (`SequenceIndex`); a resend and
      `getLatest` no longer read the queue from its start. `MemoryMappedLogStore` still does.
- [ ] OUCH, SBE, admin and metrics modules have no unit tests.
- [x] Sequence gap handling (`FixSessionGapTest`): a ResendRequest the peer does not answer,
      or answers only part of, is sent again after a heartbeat interval; a ResendRequest that
      arrives behind a gap is answered and a Logout ends the session, the gap staying open.
      Other messages behind a gap are still dropped and taken from the resend, by design.
- [x] The three lenient QuickFIX/J reference tests now assert: `OrderRejectTest` a rejected
      ExecutionReport for a zero-quantity order, `CancelRejectTest` an OrderCancelReject for a
      cancel and a replace of an unknown order, `MaxMessageSizeTest` the acknowledgement of
      the large order and of the one after it. The sample acceptor gained the two rejections.
- [x] The sample acceptor's fills depend on the symbol, not on a random draw (`NOFILL*`
      rests, `PARTIAL*` is filled in two halves, anything else in one), and `OrderCancelTest`,
      `OrderModifyTest` and `PartialFillTest` each assert one outcome.
- [ ] The sample acceptor sends ExecType 1 and 2 for fills on every FIX version; 4.4 and
      later use F (Trade) with OrdStatus 1 or 2. QuickFIX/J accepts both.
- [ ] The exchange simulator ignores application message types it does not support; the
      sample acceptor answers them with a BusinessMessageReject.
- [ ] Session fixes made for FIX (reconnection, duplicate logon) have no counterpart in
      iLink 3, Optiq and Pillar.
- [ ] Aeron catch-up by entry count: the engine and the remote store must be upgraded
      together (message types 10 and 11); a new engine waits unpublished for a store that
      does not answer. Its write-path cost (two flag writes and one read per journal write)
      has no AWS latency measurement: run the standard m8azn.metal-12xl setup.
- [ ] Aeron catch-up: a wiped engine journal with an intact store sends nothing until the
      engine has written past the store's count.

## 6. Documentation follow-ups

- [ ] Audit the appendices of `docs/PROTOCOL_ARCHITECTURE.md` (Appendix B lists
      `AbstractComponent.java`, which is not in `config/`). Only section 2.1 was corrected.
- [ ] Decide whether `incoming_buffer.md` and `read_buffer_investigation.md` in the repository
      root should move under `docs/` or be removed.
- [ ] Refresh `docs/deck/` if any of the three proposals changes what the deck says.
