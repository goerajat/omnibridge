# Session Command and Control: Design and Plan

Status: proposal. Nothing described here is implemented yet.

## 1. Where things stand

Sessions of every protocol are exposed through `ManagedSession` and the admin REST API
(`admin/`, `SessionRoutes`). The control surface today:

| Available | Missing |
|-----------|---------|
| Inspect sessions, counts, sequence numbers | Connect, logon, logout |
| Enable, disable (one or all) | Sequence reset, TestRequest, ResendRequest, end-of-day |
| Set incoming/outgoing sequence numbers | Changing an initiator's address (`updateConnectionAddress` exists, no route) |
| WebSocket push of state changes | Authentication, authorisation, audit |

Three defects in what exists shape the design:

- **`enabled` is not enforced.** Each adapter (`FixSessionAdapter`, `OuchSessionAdapter`,
  `SbeSessionAdapter`) keeps its own boolean. `disable()` disconnects once; nothing in the
  engines consults the flag before connecting or accepting, so a schedule check or a peer's
  reconnect brings the session straight back.
- **Commands run on the HTTP thread.** `disable()` and the sequence setters call into the
  session from a Jetty thread while the event loop is using it.
- **No access control.** No authentication, CORS open to all origins, bound to `0.0.0.0`.
  Anyone who can reach the port can disconnect sessions and rewrite sequence numbers.

## 2. Goals

- One command model for all protocols, with protocol-specific commands discoverable per session.
- Every command executes on the session's event-loop thread.
- An operator's intent ("keep this session down") is held as state and enforced by the engine.
- Every command is authenticated, authorised, validated against the session's state, and audited.
- The existing endpoints keep working.

Not in scope: order-level control (the simulator's `/api/orders` routes), configuration editing
beyond an initiator's address, and user management for OmniView itself.

## 3. Design

### 3.1 Administrative state

Each session gains an administrative state, separate from its connection state and owned by
the engine's session object (not the adapter):

| Admin state | Meaning | Enforced where |
|-------------|---------|----------------|
| `ENABLED` | The session may connect and log on | (default) |
| `DISABLED` | The session must stay down | `connect()` refuses; an acceptor rejects the Logon (FIX: Logout with text, then disconnect); schedule start events and reconnect timers skip it |

Disabling a logged-on FIX session sends a Logout and waits for the reply before disconnecting
(bounded by the logout timeout), instead of dropping the connection as today. `?force=true`
disconnects at once.

The state survives a restart when `admin.state-file` is set: the engine writes a small JSON
file of non-default admin states on each change and applies it on start. Without the setting,
sessions start `ENABLED` as now.

### 3.2 Command model

Commands are a protocol-neutral enum in `config` (`com.omnibridge.config.session`), with the
few arguments they need:

| Command | Arguments | Applies to |
|---------|-----------|------------|
| `ENABLE`, `DISABLE` | `force` (disable only) | all |
| `CONNECT` | — | initiators |
| `DISCONNECT` | `reason` | all |
| `LOGOUT` | `reason` | all (FIX Logout, OUCH logout, SBE Terminate) |
| `SET_SEQUENCE` | `incoming`, `outgoing` (either or both) | all |
| `RESET_SEQUENCE` | — | all (both numbers to 1) |
| `SEND_TEST_REQUEST` | — | FIX; heartbeat/Sequence probe on the others |
| `REQUEST_RESEND` | `begin`, `end` | FIX |
| `TRIGGER_EOD` | — | FIX (and any protocol with a reset schedule) |
| `UPDATE_ADDRESS` | `host`, `port` | initiators, while disconnected |

`ManagedSession` gains three methods, with defaults so existing adapters compile:

```java
/** Commands this session supports; the UI and API use it for discovery. */
default Set<SessionCommandType> supportedCommands() { return BASIC; }   // enable, disable, set sequence

/** Admin state held by the engine's session. */
default AdminState adminState() { return isEnabled() ? AdminState.ENABLED : AdminState.DISABLED; }

/** Validate and run a command on the session's event loop; completes when it has been applied. */
default CompletableFuture<CommandResult> execute(SessionCommand command) { ... }
```

`CommandResult` carries an outcome (`APPLIED`, `REJECTED`, `UNSUPPORTED`, `FAILED`), a message,
and the session's state and sequence numbers before and after. The existing `enable()`,
`disable()` and sequence setters become thin wrappers over `execute` and are deprecated.

### 3.3 Execution

```
HTTP thread: authenticate ─► authorise ─► parse ─► session.execute(command)
                                                        │ eventLoop.execute(...)
event loop:                              check precondition ─► act ─► complete future
HTTP thread: wait up to admin.command-timeout-ms (default 2000) ─► respond ─► audit
```

- The adapter submits the command with `NetworkEventLoop.execute`, so the precondition check
  and the action see consistent state and nothing on the session is touched off the loop.
- "Applied" means the action was issued (Logout sent, connect started), not that the final
  state was reached. The outcome arrives as state-change events on the WebSocket, tagged with
  the command id (3.6).
- If the loop does not run the command within the timeout the API answers `504` and the
  command is cancelled if it has not started.

Preconditions for FIX (the other protocols follow the same shape with their own states):

| Command | Allowed when | Action |
|---------|--------------|--------|
| `CONNECT` | Initiator, `ENABLED`, `DISCONNECTED` | `FixEngine.connect` |
| `DISCONNECT` | Connected | `disconnect(reason)` |
| `LOGOUT` | `LOGGED_ON` | `logout(reason)` |
| `SET_SEQUENCE` | Not logged on, or `force=true` | Outgoing through the ring control record (as now), incoming directly on the loop |
| `RESET_SEQUENCE` | Not logged on, or `force=true` | `resetSequenceNumbers()` |
| `SEND_TEST_REQUEST` | `LOGGED_ON` | `sendTestRequest()` |
| `REQUEST_RESEND` | `LOGGED_ON`, `begin <= end` or `end = 0` | ResendRequest |
| `TRIGGER_EOD` | Any | `FixEngine.triggerEod` |
| `UPDATE_ADDRESS` | Initiator, `DISCONNECTED` | Replace host and port for the next connect |

Changing sequence numbers on a live session is the most dangerous operation here, which is why
it needs `force`. A precondition failure is `REJECTED` with the reason, never an exception.

### 3.4 REST API

All under `/api`. Existing routes are unchanged; new ones are marked.

| Method | Path | Role | Notes |
|--------|------|------|-------|
| GET | `/sessions`, `/sessions/{id}`, `/sessions/stats`, ... | viewer | As today; the session DTO gains `adminState` and `supportedCommands` |
| POST | `/sessions/{id}/enable`, `/disable` | operator | As today; `disable` accepts `?force=true` |
| POST | `/sessions/enable-all`, `/disable-all` | admin | Now require `?confirm=true`; optional `?protocol=FIX` |
| PUT | `/sessions/{id}/sequence` | operator | As today; `force` in the body for a logged-on session |
| POST | `/sessions/{id}/connect` | operator | new |
| POST | `/sessions/{id}/disconnect` | operator | new; body `{"reason": "..."}` |
| POST | `/sessions/{id}/logout` | operator | new; body `{"reason": "..."}` |
| POST | `/sessions/{id}/reset-sequence` | operator | new; `force` as above |
| POST | `/sessions/{id}/test-request` | operator | new |
| POST | `/sessions/{id}/resend-request` | operator | new; body `{"begin": n, "end": n}` |
| POST | `/sessions/{id}/eod` | operator | new |
| PUT | `/sessions/{id}/address` | admin | new; body `{"host": "...", "port": n}` |
| POST | `/sessions/{id}/commands` | by command | new; generic form `{"type": "LOGOUT", "args": {...}}` for clients that drive off `supportedCommands` |
| GET | `/audit` | admin | new; `?limit=&session=&since=` |

Responses for commands:

```json
{ "commandId": "c-7f3a", "sessionId": "FIX-SIM-1", "type": "LOGOUT", "outcome": "APPLIED",
  "message": "Logout sent", "user": "ops-alice",
  "before": {"state": "LOGGED_ON", "adminState": "ENABLED", "incomingSeqNum": 812, "outgoingSeqNum": 640},
  "after":  {"state": "LOGOUT_SENT", "adminState": "ENABLED", "incomingSeqNum": 812, "outgoingSeqNum": 641} }
```

| Status | When |
|--------|------|
| 200 | `APPLIED` |
| 400 | Malformed body or arguments |
| 401 / 403 | Not authenticated / role too low |
| 404 | Unknown session |
| 409 | `REJECTED`: precondition not met for the current state |
| 422 | `UNSUPPORTED` for this session's protocol or role |
| 504 | Event loop did not run the command in time |

An `Idempotency-Key` header makes a retried POST return the first result instead of acting
twice (kept for five minutes).

### 3.5 Authentication, authorisation and transport

```hocon
admin {
  host = "0.0.0.0"
  auth {
    enabled = true
    tokens = [
      { name = "omniview",  role = "operator", token-file = "/etc/omnibridge/omniview.token" }
      { name = "ops-admin", role = "admin",    token-env  = "OMNIBRIDGE_ADMIN_TOKEN" }
      { name = "grafana",   role = "viewer",   token-file = "/etc/omnibridge/viewer.token" }
    ]
  }
  tls { enabled = false, key-store-path = "...", key-store-password-env = "..." }
  command-timeout-ms = 2000
  state-file = "./data/admin-state.json"
}
```

- **Bearer tokens** checked in a Javalin `beforeMatched` handler with a constant-time compare.
  Tokens come from files or environment variables, never from the config text.
- **Roles:** `viewer` (all GETs and the WebSocket), `operator` (session commands), `admin`
  (bulk commands, address changes, audit log). Each role includes the ones before it.
- **Health and metrics** (`/api/health`, `/api/metrics`) stay open by default so Prometheus
  needs no token; `admin.auth.protect-metrics = true` closes them.
- **WebSocket:** the token is sent as the first message after connect; the socket is closed if
  none arrives within five seconds.
- **Rollout:** `auth.enabled` defaults to `false` for one release so existing deployments keep
  working, with a startup warning when it is off and the host is not loopback. The default
  then flips to `true`.
- **CORS** defaults change from `*` to no cross-origin access; OmniView reaches the API
  server-side through its proxy and does not need it.
- **OmniView** stores a token per monitored application in its server-side config, adds it
  when proxying, and never sends it to the browser.

### 3.6 Audit and events

Every command, applied or not, produces one audit record: time, command id, user (token
name), role, source address, session, command and arguments, outcome, message, and the
before/after snapshot.

- Written as one JSON line to the `omnibridge.audit` logger, which the applications'
  `logback.xml` routes to a dedicated rolling file.
- The last `admin.audit.memory-entries` (default 1,000) are kept in memory for `GET /api/audit`.
- Broadcast on the WebSocket as a `COMMAND` event, and state-change events caused by a command
  carry its `commandId`, so a UI can show "Logout by ops-alice → LOGOUT_SENT → DISCONNECTED".
- Counted in `omnibridge.admin.commands.total{type,outcome,protocol}`.

Authentication failures are logged and counted (`omnibridge.admin.auth_failures.total`), and
repeated failures from one address are rate-limited.

### 3.7 Module changes

| Module | Change |
|--------|--------|
| `config` | `SessionCommandType`, `SessionCommand`, `CommandResult`, `AdminState`; new default methods on `ManagedSession`; bulk commands on `SessionManagementService` take a protocol filter |
| `protocols/fix/engine` | Admin state on `FixSession`, enforced in `FixEngine.connect`, the acceptor Logon path, schedule handling and reconnect; `FixSessionAdapter.execute` with the precondition table; graceful disable |
| `protocols/ouch/engine`, `protocols/sbe/engine` | Same pattern with their command subsets |
| `admin` | New routes, auth filter, role checks, idempotency cache, audit log, state file, command events on the WebSocket |
| `metrics` | Command and auth-failure counters |
| `omniview` | Token per application; buttons driven by `supportedCommands`; confirmation dialogs for forced and bulk actions; audit view |

### 3.8 Relation to the timer service

`docs/TIMER_SERVICE_DESIGN.md` moves heartbeats, reconnects and schedules onto the event loop.
The two designs are independent but meet in two places: reconnect timers and schedule start
events must check the admin state, and both rely on session logic running only on the loop.
Either can be built first; whichever lands second adopts the other's hook.

## 4. Plan

| Phase | Work | Verification |
|------:|------|--------------|
| 1 | Command model in `config`; `execute` on the three adapters, running on the event loop; existing routes re-implemented over it. No new behaviour. | Unit tests per adapter for each existing command; a test that asserts commands run on the loop thread; session and reference suites unchanged. |
| 2 | Admin state on the engines' sessions and its enforcement (connect, acceptor logon, schedule, reconnect); graceful disable; optional state file. | Unit tests: a disabled initiator does not connect on a schedule start; a disabled acceptor rejects a Logon; state restored after restart. New session-tester case `DisabledSessionTest`. |
| 3 | New FIX commands and routes (connect, disconnect, logout, reset, test request, resend request, end-of-day, address); precondition table; `supportedCommands` in the DTO; idempotency keys. | Route tests against a running engine for every command in each state (applied and rejected); `force` semantics for sequence changes. |
| 4 | Authentication, roles, TLS option, CORS default, WebSocket token; OmniView proxy sends tokens. Auth default off with a warning. | Tests for 401/403 per role and route, token from file and environment, WebSocket without a token closed; OmniView against a protected engine. |
| 5 | Audit log, `GET /api/audit`, `COMMAND` events with command ids on state changes, metrics. | Tests that every outcome is recorded once with the right user; event ordering on the WebSocket. |
| 6 | OUCH and SBE command subsets; OmniView buttons, confirmations and audit view. | Per-protocol route tests; UI checked against the simulator. |
| 7 | Flip `auth.enabled` to default `true`; deploy scripts generate and distribute tokens; update `ui.md`, `docs/PROTOCOL_ARCHITECTURE.md` section 7, `docs/DESIGN.md` section 8 and `CLAUDE.md`. | Full CI; AWS deploy pipeline validate step passes with auth on. |

## 5. Risks and open questions

- **Forced sequence changes on a live session** can desynchronise it from the counterparty.
  Kept behind `force`, the operator role and the audit record; consider requiring `admin`.
- **Admin state in a file** is local to one host. An active/standby pair needs the standby to
  see the same state; replicating it is left open until HA is exercised.
- **Token distribution** is left to deployment (files on the hosts). Integration with a secrets
  manager or OIDC is a later step and fits behind the same filter.
- **Bulk commands** stay possible but need `confirm=true` and the `admin` role; whether they
  should exist at all in production is a policy question for the owner.
- **Flipping the auth default** will break unauthenticated clients. Phase 7 is separate so
  that it can be scheduled.
