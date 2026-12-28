# Admin API & OmniView Architecture

How session monitoring and control work. The admin API is part of every engine process;
OmniView is a separate process that talks to any number of them. `docs/DESIGN.md` (sections 8
and 9) places both in the overall design, and `docs/PROTOCOL_ARCHITECTURE.md` section 7 has
the full REST and WebSocket reference.

## Overview

```
┌──────────────┐  REST /api/apps, /api/proxy/*   ┌──────────────────┐  REST /api/sessions/*   ┌──────────────────────┐
│  React UI    │────────────────────────────────►│  OmniViewServer  │────────────────────────►│  engine process      │
│  (browser)   │◄────────────────────────────────│  (Jetty, :3000)  │◄────────────────────────│  AdminServer (:8080) │
└──────────────┘  WebSocket /ws/proxy/{appId}    └──────────────────┘  WebSocket /ws/sessions │  Javalin             │
                                                                                              └──────────┬───────────┘
                                                                                                         │
                                                                                         SessionManagementService
                                                                                         (ManagedSession per session,
                                                                                          FIX, OUCH, iLink 3, Optiq, Pillar)
```

## Backend: the admin module (`admin/`)

`AdminServer` is a `Component` built on Javalin, created from the `admin-server` entry in
`components.conf` and configured by the `admin { }` block (default port 8080, context path
`/api`, WebSocket path `/ws`). It works against `SessionManagementService`, so the same
endpoints serve every protocol.

### REST endpoints

**Base path:** `/api/sessions` (`SessionRoutes`)

| Method | Endpoint | Purpose |
|--------|----------|---------|
| GET | `/` | List all sessions |
| GET | `/stats` | Session statistics |
| GET | `/{id}` | Get one session |
| GET | `/protocol/{type}` | Sessions of one protocol |
| GET | `/connected` | Connected sessions |
| GET | `/logged-on` | Logged-on sessions |
| POST | `/{id}/enable` | Enable a session |
| POST | `/{id}/disable` | Disable a session |
| POST | `/enable-all` | Enable all sessions |
| POST | `/disable-all` | Disable all sessions |
| PUT | `/{id}/sequence` | Set sequence numbers |

Other modules add routes through `RouteProvider`: `/api/metrics` (Prometheus scrape, from
`metrics/`), `/api/orders` (the exchange simulator in demo mode and the sample FIX initiator),
and the Aeron remote store's `/status`, `/publishers` and `/streams`.

### WebSocket

**Endpoint:** `ws://<host>:8080/ws/sessions` (`SessionStateWebSocket`)

Pushes a JSON event to every connected client when a session changes state or is registered
or unregistered:

```json
{ "type": "STATE_CHANGE", "timestamp": "2024-01-20T10:30:00Z", "sessionId": "SENDER-TARGET",
  "protocolType": "FIX", "oldState": "DISCONNECTED", "newState": "CONNECTING" }
```

### Key files

```
admin/src/main/java/com/omnibridge/admin/
├── AdminServer.java                 # Javalin server, Component lifecycle
├── config/AdminServerConfig.java    # admin { } block
├── factory/AdminServerFactory.java  # ComponentFactory
├── routes/
│   ├── RouteProvider.java           # Extension point for REST routes
│   └── SessionRoutes.java           # /api/sessions
└── websocket/
    ├── WebSocketHandler.java        # Extension point for WebSocket endpoints
    └── SessionStateWebSocket.java   # /ws/sessions
```

## Frontend: OmniView (`omniview/`)

### Server side

`OmniViewServer` is an embedded Jetty server (default port 3000) that serves the built React
application and keeps the browser away from the engines' admin ports:

- `/api/apps`: the list of monitored applications, stored in a JSON file by `AppConfigService`
- `/api/proxy/*`: REST calls forwarded to the chosen application's admin API
- `/ws/proxy/{appId}`: a WebSocket bridged to that application's `/ws/sessions`
  (`WebSocketProxySession`)
- `/api/chat`: a chat agent (`ChatService`) that streams a Claude API conversation and calls the
  MCP server's tools; enabled when an API key is configured (`ANTHROPIC_API_KEY`)

### Technology stack

- **React 18** + TypeScript, **React Router**
- **TanStack React Query** for data fetching, **Zustand** for client state
- **Tailwind CSS**
- **Vite** (dev server on port 3000)

### Pages

| Route | Component | Purpose |
|-------|-----------|---------|
| `/` | `Dashboard` | Application cards with session health |
| `/app/:appId` | `AppDetail` | Sessions of one application with enable/disable actions, order panels |
| `/stores` | `AeronStores` | Aeron remote stores |
| `/chat` | `Chat` | Chat agent over the message journals |
| `/settings` | `Settings` | Monitored applications |

## Data flow

1. **User action** → React mutation → `/api/proxy/...` on OmniView → the engine's `/api/sessions/...`
2. `SessionRoutes` → `SessionManagementService` → `ManagedSession` → the protocol session
3. **Session state change** → `SessionStateWebSocket` broadcast → OmniView WebSocket proxy → UI update

## Running

```bash
# An engine with the admin API (any application; the simulator here)
java -jar apps/exchange-simulator/target/exchange-simulator-*-all.jar

# OmniView in development mode
cd omniview
npm install
npm run dev          # http://localhost:3000
```

For the packaged OmniView (`bin/omniview.sh start [port]`) and remote deployment, see
`CLAUDE.md` and `README.md`.
