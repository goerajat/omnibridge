# Claude Code Project Notes

## Code Navigation

Use the index MCP (IDE integration) tools for code navigation and refactoring instead of raw text search when possible:

- **`ide_find_definition`** — go to where a symbol is defined
- **`ide_find_references`** — find all usages of a symbol before modifying or removing it
- **`ide_find_implementations`** — find concrete implementations of interfaces/abstract classes
- **`ide_find_class`** / **`ide_find_file`** — fast lookup by name (supports camelCase and substring matching)
- **`ide_search_text`** — word index search (faster than file scanning for exact matches)
- **`ide_call_hierarchy`** — trace callers/callees of a method
- **`ide_type_hierarchy`** — view inheritance chains
- **`ide_diagnostics`** — check for compilation errors and available quick fixes
- **`ide_refactor_rename`** — safe rename across the entire project
- **`ide_refactor_safe_delete`** — delete with usage check to avoid breaking references

Prefer these over Grep/Glob for navigating Java code (finding definitions, tracing usage, understanding inheritance). Use `ide_sync_files` after creating or modifying files outside the IDE to keep the index current.

## Build

Always use Maven for builds:

```bash
mvn install -DskipTests    # Build all modules
mvn test                   # Run tests
mvn compile                # Compile only
```

## Latency Testing

Run latency tests using the script in `scripts/test/`:

```bash
# Windows
scripts\test\run-latency-test.bat [warmup-orders] [test-orders] [rate]

# Linux/Mac
./scripts/test/run-latency-test.sh [warmup-orders] [test-orders] [rate]
```

Default parameters:
- warmup-orders: 10000
- test-orders: 1000
- rate: 100 orders/sec

Example:
```bash
scripts\test\run-latency-test.bat 5000 1000 100
```

The script:
1. Starts the FIX acceptor in background
2. Runs the initiator in latency mode
3. Displays latency statistics (min, max, avg, p50, p90, p95, p99, p99.9)
4. Cleans up processes when complete

Prerequisites: Run `mvn install -DskipTests` first to build the uber jar.

## Reference Testing

Run reference tests using QuickFIX/J against the sample acceptor:

```bash
# Windows
scripts\test\run-reference-test.bat [test-names]

# Linux/Mac
./scripts/test/run-reference-test.sh [test-names]
```

Available tests: HeartbeatTest, SequenceNumberTest, NewOrderTest, MarketOrderTest, SellOrderTest, OrderCancelTest, OrderModifyTest, OrderRejectTest, OrderStatusRequestTest, CancelRejectTest, TimeInForceTest, PartialFillTest, FillDelayTest, MultipleOrdersTest, Fix42LogonTest, Fix50LogonTest, MaxMessageSizeTest, TestRequestEchoTest, RequiredTagMissingTest, UnsupportedMsgTypeTest, ResendFromEngineTest, ResendAcrossAdminMessagesTest, LargeResendTest, EngineRequestsResendTest, SequenceTooLowTest, ReconnectWithoutResetTest, SequenceResetTest, IdleHeartbeatTest, LogoutHandshakeTest, UnknownCompIdLogonTest, DuplicateLogonTest, LogonLogoutTest

The sample acceptor answers by symbol, so each order test gets one outcome: `NOFILL*` is acknowledged and rests, `PARTIAL*` is filled in two halves, any other symbol in one fill (`--fill-rate`, default 1.0); a non-positive OrderQty is rejected and a cancel or replace of an unknown order gets an OrderCancelReject.

The script runs the suite once per FIX version (4.4, 4.2, 5.0 SP2). The session-level tests from ResendFromEngineTest to DuplicateLogonTest each log on a session of their own, SenderCompID + "R" (CLIENTR, CLIENT42R, CLIENT50R in `acceptor.conf`), so they can change sequence numbers and disconnect without disturbing the shared session.

Example:
```bash
scripts\test\run-reference-test.bat all
scripts\test\run-reference-test.bat HeartbeatTest,NewOrderTest
```

## Session Testing

Run session tests using our FIX engine against the sample acceptor:

```bash
# Windows
scripts\test\run-session-test.bat [test-names] [report-format]

# Linux/Mac
./scripts/test/run-session-test.sh [test-names] [report-format]
```

Available tests: LogonLogoutTest, SequenceNumberTest, TestRequestTest, HeartbeatTest, HeartbeatTimeoutTest, ResendRequestTest, ConcurrentOrderTest, DuplicateLogonTest, ResetSeqNumOnLogonTest, ResetOnLogoutTest, ResetOnDisconnectTest, MultipleReconnectTest, SendInWrongStateTest, GapDetectionTest, DuplicateMessageTest, PossDupFlagTest, ResendReplayTest, SequenceResetNonGapFillTest, SequenceGapBothDirectionsTest, BackpressureTest, LargeMessageTest, ConcurrentReconnectTest, CompIdValidationTest, LogonWhileConnectedTest, MessageLoggingTest, MaxReconnectAttemptsTest, AutoReconnectTest, SessionStateListenerTest, LogoutAcknowledgmentTest, RejectNotificationTest, ChecksumValidationTest, BodyLengthValidationTest, LogonValidationTest, MessageAbortTest, RapidLogonLogoutTest, OutgoingMessageCountTest, MetricsValidationTest, GracefulShutdownTest, MultiSessionSamePortTest, ZeroHeartbeatIntervalTest, Fix50LogonTest

Report formats: text (default), json, html

Example:
```bash
scripts\test\run-session-test.bat all text
scripts\test\run-session-test.bat HeartbeatTest json
```

The same tests with QuickFIX/J as the counterparty (our engine as initiator against the reference acceptor on port 9880), so session behaviour is checked against a third-party engine:

```bash
scripts\test\run-session-test-quickfix.bat [test-names] [report-format]
./scripts/test/run-session-test-quickfix.sh [test-names] [report-format]
```

## OUCH Latency Testing

Run OUCH latency tests:

```bash
# OUCH 4.2
scripts\test\run-ouch-latency-test.bat [warmup-orders] [test-orders] [rate]

# OUCH 5.0
scripts\test\run-ouch-latency-test-v50.bat [warmup-orders] [test-orders] [rate]
```

## OmniView - Protocol Engine Monitor

OmniView is a web-based monitoring application for FIX/OUCH protocol engine applications.

### Building OmniView

```bash
# Build with Maven (includes frontend build and distribution package)
cd omniview
mvn package

# Build with pre-built frontend (faster)
cd omniview
npm run build
mvn package -Pskip-frontend
```

Build outputs:
- `omniview/target/omniview-1.0.0-SNAPSHOT.jar` - Executable JAR
- `omniview/target/omniview-1.0.0-SNAPSHOT-dist.tar.gz` - Distribution package (Linux)
- `omniview/target/omniview-1.0.0-SNAPSHOT-dist.zip` - Distribution package (Windows)

### Distribution Package

The distribution package contains:
```
omniview-{version}/
├── bin/
│   ├── omniview.sh      # Linux/Mac management script
│   └── omniview.bat     # Windows management script
├── lib/
│   └── omniview.jar     # Executable JAR
├── conf/
│   └── omniview.conf    # Configuration file
└── logs/                # Log directory (created at runtime)
```

### Running OmniView (from distribution)

```bash
# Linux/Mac
bin/omniview.sh start [port]    # Start (default port: 3000)
bin/omniview.sh stop            # Stop
bin/omniview.sh status          # Check status
bin/omniview.sh restart [port]  # Restart

# Windows
bin\omniview.bat start [port]
bin\omniview.bat stop
bin\omniview.bat status
bin\omniview.bat restart [port]
```

### Deploying to Remote Server

Deploy OmniView to a remote Linux server:

```bash
# Windows
scripts\deploy\deploy-omniview.bat -i <pem-file> -u <username> -h <hostname> [-p <port>] [-d <deploy-dir>]

# Linux/Mac
./scripts/deploy/deploy-omniview.sh -i <pem-file> -u <username> -h <hostname> [-p <port>] [-d <deploy-dir>]
```

Options:
- `-i, --identity` - Path to PEM file for SSH authentication (required)
- `-u, --user` - SSH username (required)
- `-h, --host` - Remote hostname or IP (required)
- `-p, --port` - OmniView server port (default: 3000)
- `-d, --deploy-dir` - Deployment directory (default: /opt/omniview)
- `-s, --ssh-port` - SSH port (default: 22)

Example:
```bash
./scripts/deploy/deploy-omniview.sh -i ~/.ssh/mykey.pem -u ubuntu -h 192.168.1.100 -p 8080
```

### Development Mode

```bash
cd omniview
npm install
npm run dev    # Starts dev server on http://localhost:3000
```

### Features

- Dashboard with app cards showing session health
- Real-time session monitoring via WebSocket
- Enable/disable session actions
- Protocol filtering (FIX/OUCH)
- Multi-app support with automatic reconnection

## Sample Applications Deployment

Deploy FIX and OUCH sample acceptors to a remote Linux server.

### Building Sample Applications

```bash
mvn package -DskipTests   # Build all modules including sample apps
```

Distribution packages:
- `apps/fix-samples/target/fix-samples-*-dist.tar.gz`
- `apps/ouch-samples/target/ouch-samples-*-dist.tar.gz`

### Deploying to Remote Server

```bash
# Windows
scripts\deploy\deploy-samples.bat -i <pem-file> -u <username> -h <hostname> [options]

# Linux/Mac
./scripts/deploy/deploy-samples.sh -i <pem-file> -u <username> -h <hostname> [options]
```

Options:
- `-i, --identity` - Path to PEM file for SSH authentication (required)
- `-u, --user` - SSH username (required)
- `-h, --host` - Remote hostname or IP (required)
- `-d, --deploy-dir` - Deployment directory (default: /opt/samples)
- `--fix-only` - Deploy only FIX acceptor
- `--ouch-only` - Deploy only OUCH acceptor

Example:
```bash
./scripts/deploy/deploy-samples.sh -i ~/.ssh/mykey.pem -u ubuntu -h 192.168.1.100
```

### Port Assignments

| Application    | Protocol Port | Admin Port |
|----------------|---------------|------------|
| FIX Acceptor   | 9876          | 8081       |
| OUCH Acceptor  | 9200          | 8082       |

### Remote Management

After deployment, manage acceptors via the samples.sh script:

```bash
ssh user@host '/opt/samples/samples.sh status'      # Check status
ssh user@host '/opt/samples/samples.sh restart all' # Restart both
ssh user@host '/opt/samples/samples.sh stop fix'    # Stop FIX only
ssh user@host '/opt/samples/samples.sh start ouch'  # Start OUCH only
```

## Architecture Documentation

**IMPORTANT**: The protocol architecture is documented in `docs/PROTOCOL_ARCHITECTURE.md`. This document serves as a template for implementing new exchange protocols.

### When to Update Architecture Documentation

Update `docs/PROTOCOL_ARCHITECTURE.md` when making changes to:

1. **Module Structure**
   - Adding/removing Maven modules
   - Changing module dependencies
   - Restructuring package layout

2. **Message Encoding/Decoding**
   - Changing flyweight patterns
   - Adding new base message classes
   - Modifying buffer handling

3. **Network Layer**
   - Changes to TcpChannel ring buffer mechanism
   - NetworkEventLoop modifications
   - New network handler patterns

4. **Session Management**
   - State machine changes
   - New session types
   - Scheduler modifications

5. **Configuration Framework**
   - Component lifecycle changes
   - ComponentProvider modifications
   - New configuration patterns

6. **Multi-Version Support**
   - Adding new protocol versions
   - Changing version-specific dispatch patterns
   - New appendage types

7. **Testing Infrastructure**
   - New test script patterns
   - Test framework changes
   - New latency tracking methods

### Documentation Review Checklist

When modifying the architecture, verify:
- [ ] All new classes are documented with their purpose
- [ ] File paths in appendices are accurate
- [ ] Code examples reflect current implementation
- [ ] New patterns are added to relevant sections
- [ ] Multi-version handling is documented if applicable
- [ ] Test procedures are updated if changed

## AWS Deployment

### Credentials & Config Files

- **PEM file**: `omnibridge-key.pem` in project root (default for all deploy scripts)
- **Terraform outputs**: `tf-outputs.json` in project root (generated by `terraform-deploy.sh`)
- **AWS CLI**: Required on local machine for `upload-artifacts.sh`; auto-installed on remote hosts by `setup-remote.sh`

### Infrastructure Layout

| Host | Subnet | IP Source (tf-outputs.json key) | Services |
|------|--------|---------------------------------|----------|
| Monitoring | Public | `monitoring_public_ip` | OmniView (:3000), Prometheus (:9090), Grafana (:3001), Alertmanager (:9093) |
| FIX host | Private | `fix_acceptor_private_ip` | Exchange Simulator (FIX :9876, admin :8080) |
| OUCH host | Private | `ouch_acceptor_private_ip` | FIX Initiator (admin :8082) |
| Aeron host | Private | `aeron_persistence_private_ip` | Aeron Remote Store (:40456) |

Private hosts are reached via SSH bastion through the monitoring instance.

### Deploy Pipeline (Recommended)

```bash
# Full pipeline: build → upload → deploy → restart → validate
./scripts/deploy/deploy-pipeline.sh

# Already built locally
./scripts/deploy/deploy-pipeline.sh --skip-build

# Redeploy from existing S3 artifacts
./scripts/deploy/deploy-pipeline.sh --skip-build --skip-upload

# Single component redeploy
./scripts/deploy/deploy-pipeline.sh --skip-build --component exchange-simulator

# Restart + validate only (no deploy)
./scripts/deploy/deploy-pipeline.sh --skip-build --skip-upload --skip-deploy --component fix-initiator

# Just check health of all services
./scripts/deploy/deploy-pipeline.sh --validate-only
```

### Manual Step-by-Step (when pipeline isn't suitable)

```bash
# 1. Build
mvn install -DskipTests

# 2. Upload to S3
./scripts/deploy/upload-artifacts.sh

# 3. Wait until the hosts have booted and mounted their data volumes
./scripts/deploy/wait-for-hosts.sh

# 4. Deploy to remote hosts
./scripts/deploy/setup-remote.sh -f tf-outputs.json -i omnibridge-key.pem

# 5. Restart services
./scripts/deploy/manage-services.sh -f tf-outputs.json -i omnibridge-key.pem restart

# 6. Check status
./scripts/deploy/manage-services.sh -f tf-outputs.json -i omnibridge-key.pem status
```

### AWS Latency Test

Measures the FIX round trip (initiator on the OUCH host → simulator on the FIX host) next to the raw TCP round trip from `sockperf pp --full-rtt` between the same hosts:

```bash
./scripts/deploy/run-aws-latency-test.sh                       # warmup 10000, test 1000 at 100/s (lightweight, not the baseline)
./scripts/deploy/run-aws-latency-test.sh -w 20000 -n 100000 -r 1000   # the standard baseline load
./scripts/deploy/run-aws-latency-test.sh -w 20000 -n 100000 -r 1000
./scripts/deploy/run-aws-latency-test.sh --no-tune-simulator   # simulator as deployed
./scripts/deploy/run-aws-latency-test.sh --no-persistence      # measured sessions store nothing
./scripts/deploy/run-aws-latency-test.sh --skip-baseline       # FIX run only
./scripts/deploy/run-aws-latency-test.sh --nic-tuning          # ENA moderation off, busy polling on
./scripts/deploy/run-aws-latency-test.sh --sender main         # orders sent from the main thread (default: the event loop)
./scripts/deploy/run-aws-latency-test.sh --no-pretouch         # Chronicle pretouch off on both sides (A/B)
./scripts/deploy/run-aws-latency-test.sh --transport fstack    # both engines on F-Stack (DPDK) over the second ENIs
```

- Stops `fix-initiator` and runs `SampleInitiator --latency` with an override conf (busy-spin, `--initiator-cpu`, `log-messages = true, trace-messages = false`, `reset-on-logon = true`, separate persistence path). The service is always restarted on exit.
- The sockperf baseline uses port 11111, which Terraform opens between the trading hosts (`trading_sockperf_from_trading`). On a stack without that rule, `--sockperf-port 9876` borrows the FIX port and stops `exchange-simulator` while sockperf runs.
- By default the simulator is tuned like the initiator: busy-spin, `--simulator-cpu`, `demo.enabled = false` (the demo order tracker records every order on the event loop) and FIX-SIM-1's message settings are appended to `/opt/exchange-simulator/exchange-simulator.conf`, which is backed up and restored afterwards. `--no-tune-simulator` leaves it as deployed.
- Persistence is on by default: both measured sessions run with `log-messages = true, trace-messages = false`, so every message is written to the session store (Chronicle on the initiator, Aeron on the simulator) but not traced to the application log. `--no-persistence` sets `log-messages = false` (nothing stored); `--persistence` is still accepted. `trace-messages` is a session setting that defaults to `log-messages`. Compare only history lines with `options.persistence: true`.
- The summary prints and records the FIX round trip from the actual send (`fix_rtt_us`, the `| p50 |` table) and from the intended send (`fix_rtt_intended_us`, corrected for coordinated omission; compare these from now on), plus `fix_rtt_actual_us` and `send_slip_us` from the initiator's HdrHistogram lines.
- Latency orders are sent with `Symbol=NOFILL`; the simulator's `NOFILL*` fill rule acks them without a fill, so only the measured ack comes back (history lines before this change had ack + fill).
- Before the demo initiator restarts, FIX-SIM-1's sequence numbers are reset through the simulator admin API (incoming 1, outgoing `--outgoing-seq`, default 1000000), so the demo initiator doesn't disconnect.
- Host checks: `latency-host-check.sh` samples each engine's `NetworkIO-*` event-loop thread during the measured phase and the summary reports affinity (thread stayed on its core), busy-spin CPU %, isolation of the core and its hyperthread sibling, NIC IRQ placement/irqbalance, preemptions and IRQs/s on the core. Affinity or busy-spin FAIL fails the run; isolation problems only warn unless `--require-isolation`. `--no-host-check` skips it.
- Core isolation: the FIX and OUCH hosts isolate the event-loop cpu (Terraform `latency_cpu`, default 3, matching `--initiator-cpu`/`--simulator-cpu`; 0 disables) and its hyperthread sibling at first boot and reboot once (`scripts/deploy/latency-host-tuning.sh`: `isolcpus`, `nohz_full`, `rcu_nocbs`, IRQs to the other cpus, irqbalance off). On a host, `sudo /usr/local/sbin/latency-host-tuning.sh status|remove|apply <cpu>` plus a reboot shows or toggles it (for a before/after on one stack). With it in place, pass `--require-isolation`.
- `--nic-tuning` sets, on both trading hosts for the whole run, `ethtool -C <iface> adaptive-rx off rx-usecs 0` and `net.core.busy_read = busy_poll = 50`, restoring the values found afterwards; recorded as `options.nic_tuning`. Busy polling also speeds up sockperf's blocking receive, so in such a run FIX − TCP is not engine time; compare `nic_tuning: true` lines with each other.
- `--sender loop` (default) sends the latency orders from the initiator's event-loop thread (`NetworkEventLoop.setLoopTask`: the paced send, the encode and the socket write on the one busy-spinning thread); `--sender main` is the older form, the main thread spinning on the schedule and committing to the ring. Recorded as `options.sender`; history lines without it were `main`.
- `--no-pretouch` sets `persistence.pretouch-ahead = 0` on both sides, so the Chronicle writer takes its own page faults (one per 4 KB written) and chunk mappings; the default keeps 1 MB faulted in ahead of the write position from a background thread. Recorded as `options.pretouch`; history lines without it had no pretoucher.
- `--stages` turns on per-stage engine timestamps on both sides; the simulator's report is taken from its journal into `simulator-stages.txt` and printed in the summary. Costs a few µs per message, so leave it off for headline numbers.
- The summary and `summary.json` (`read_cap_hits`) show how many reads filled the FIX read cap: initiator during the timed phase, simulator over the whole connection.
- Logs, `summary.txt` and `summary.json` go to `logs/aws-latency/<time>/`; each run is also appended to `docs/latency-history.jsonl` (commit, instance type, options, percentiles) for comparison across commits.

- DPDK network floor: `scripts/deploy/dpdk/run-dpdk-floor.sh enis|setup|baseline|dpdk|fstack|fstack-echo|cleanup` on a provisioned stack attaches a second ENI per trading host, binds it to the ENA poll-mode driver and runs `pingpong.c` (reflector on the FIX host, paced sender on the OUCH host, isolated cpu) next to sockperf. Measured 2026-10-26 on c6in.2xlarge: DPDK UDP round trip p50 22.5 µs against sockperf 46–49; `fstack-echo` (TCP echo over F-Stack without a JVM, `fstack-echo.c`) 33.9, so F-Stack's TCP is 11 µs of the FIX round trip and the engines 7.5 (`docs/latency-baseline.md`). Run `cleanup` before `terraform destroy`.
- `--transport fstack`: both engines run FreeBSD TCP on DPDK (F-Stack in library mode, `network.transport = fstack`, module `network-dpdk`, the shim in `network-dpdk/src/main/c`) over the second ENIs. Needs `run-dpdk-floor.sh enis` then `run-dpdk-floor.sh fstack` (builds F-Stack's bundled DPDK and F-Stack, links the shim with DPDK static, writes `fstack.ini` with `pkt_tx_delay = 0` and `idle_loop_interval = 0`, binds the ENI) and the simulator tuning. The measured session connects to the simulator's second-ENI address; sockperf, the admin ports and Aeron stay on the kernel ENI. Recorded as `options.transport` (history lines without it were `kernel`). Measured 2026-10-26 on one c6in.2xlarge stack: FIX p50 40.0 µs against 45.8 on the kernel path, p99 46.7 against 62.1 (`docs/latency-baseline.md`).
- How the F-Stack JVMs run (all in `run-aws-latency-test.sh`): as root (vfio no-IOMMU needs `CAP_SYS_RAWIO`; a systemd drop-in for the simulator, `sudo` for the initiator), with the shim in `LD_PRELOAD` (a JVM that dlopen'd its 17 KB of initial-exec TLS crashed) together with `libjsig`, the event-loop thread unpinned until `rte_eal_init` pins it (so EAL's control threads stay off the core), and the stack never stopped (`ob_stop` is a no-op: F-Stack's shutdown path double-frees), so the loop's `stop()` waits out its 5 s join and the process exit releases the NIC. The initiator then reports one involuntary context switch per second (nothing else runnable on the core; the closing kernel run on the same stack showed the same), which `--require-isolation` counts as a failure: read the numbers anyway.

**Standard latency baseline setup:** m8azn.metal-12xl trading hosts (`terraform-deploy.sh -t m8azn.metal-12xl`; AMD at up to 5 GHz, $4.96 per host-hour each), 20,000 warmup orders and 100,000 test orders at 1,000/s, persistence on. Compare a run only with `docs/latency-history.jsonl` lines of that instance type, load and `options.transport`. The `terraform.tfvars` default (c6in.2xlarge) and the script's default load are for ordinary deployments and quick checks.

End to end (provision → build → deploy → test → report → destroy): run the `/aws-latency-test [warmup test rate] [--no-tune-simulator] [--keep]` skill in `.claude/skills/aws-latency-test/`; with no arguments it runs the standard setup. It is pre-approved for `terraform apply`/`destroy` and always destroys the stack after the run unless `--keep` is passed; it stops and asks if a stack already exists.

### SSH Access & Log Checking

```bash
# Direct SSH to monitoring/bastion (public)
ssh -i omnibridge-key.pem ubuntu@<MONITORING_IP>

# SSH to private hosts via bastion
ssh -i omnibridge-key.pem -o "ProxyCommand=ssh -i omnibridge-key.pem -W %h:%p ubuntu@<MONITORING_IP>" ubuntu@<PRIVATE_IP>

# Check service logs
ssh ... "journalctl -u exchange-simulator -f"
ssh ... "journalctl -u fix-initiator --since '10 min ago'"
ssh ... "journalctl -u aeron-remote-store -p err --no-pager"

# Docker monitoring logs
ssh -i omnibridge-key.pem ubuntu@<MONITORING_IP> "cd /opt/monitoring && sudo docker compose logs -f prometheus"
```

### Clean Persistence Data

| Host | Directory | Purpose |
|------|-----------|---------|
| FIX host | `/opt/exchange-simulator/data/` | Simulator state + Aeron local cache |
| OUCH host | `/opt/fix-initiator/data/` | FIX session logs + sequence numbers |
| Aeron host | `/opt/aeron-store/data/` | Aeron remote store + Chronicle data |
| Aeron host | `/dev/shm/aeron-remote-store/` | Aeron shared memory |
| FIX host | `/dev/shm/aeron-simulator/` | Aeron shared memory |

### Service Start Order

Services have dependencies and must start in this order:

1. `aeron-store` — no dependencies
2. `mcp-server` — needs Aeron store data directory
3. `exchange-simulator` — needs Aeron store
4. `fix-initiator` — needs exchange simulator
5. `omniview` — needs admin ports of simulator + initiator
6. `monitoring` — needs metrics endpoints of simulator + initiator

## Claude GitHub Actions

A GitHub Actions workflow (`.github/workflows/claude.yml`) enables Claude to automatically respond to issues and PR comments.

### Prerequisites

1. **Install the Claude GitHub App**: Visit [github.com/apps/claude](https://github.com/apps/claude) and grant access to this repository. Alternatively, run `/install-github-app` from Claude Code CLI.
2. **Add API key secret**: Go to repo **Settings → Secrets → Actions** and create `ANTHROPIC_API_KEY` with your key from [console.anthropic.com](https://console.anthropic.com).

### Usage

Tag `@claude` in any issue or PR comment:

```
@claude fix the NPE in FixProtocolHandler when session disconnects
@claude implement a new fill rule that delays execution by 500ms for DELAY* symbols
@claude review this PR for thread safety issues
@claude run the session tests and fix any failures
```

Claude will:
1. Read the issue/PR context and explore the codebase
2. Implement the fix or feature
3. Run `mvn install -DskipTests` and `mvn test` to verify
4. Create a PR with the changes for review

### Configuration

- **Model**: Sonnet (default, fast/cheap). Change to `claude-opus-4-6` in the workflow for complex tasks.
- **Max turns**: 25 (enough for build/test cycles)
- **Timeout**: 30 minutes
- **JDK**: 25 (Temurin) with Maven cache pre-configured
- **Project context**: Claude reads this `CLAUDE.md` file for build commands, test scripts, and architecture guidelines.
