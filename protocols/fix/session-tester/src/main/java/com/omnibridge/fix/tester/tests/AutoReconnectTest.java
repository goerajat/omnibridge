package com.omnibridge.fix.tester.tests;

import com.omnibridge.fix.engine.session.SessionState;
import com.omnibridge.fix.tester.SessionTest;
import com.omnibridge.fix.tester.TestContext;
import com.omnibridge.fix.tester.TestResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Test that the engine brings an initiator back by itself after the counterparty drops it.
 *
 * <p>The acceptor is made to end the session (a TestRequest numbered below what it expects,
 * without PossDupFlag). The test then calls nothing: the engine must reconnect and log on
 * again after about {@code reconnect-interval} seconds, not at once, and the session must
 * work.</p>
 */
public class AutoReconnectTest implements SessionTest {

    private static final Logger log = LoggerFactory.getLogger(AutoReconnectTest.class);

    @Override
    public String getName() {
        return "AutoReconnectTest";
    }

    @Override
    public String getDescription() {
        return "Tests that the engine reconnects an initiator by itself after the counterparty drops the session";
    }

    @Override
    public TestResult execute(TestContext context) {
        long startTime = System.currentTimeMillis();

        try {
            if (!context.isLoggedOn()) {
                context.connect();
                if (!context.waitForLogon()) {
                    return TestResult.failed(getName(), "Could not establish logged on state",
                            System.currentTimeMillis() - startTime);
                }
            }
            int intervalSeconds = context.getSession().getConfig().getReconnectInterval();
            if (context.getSession().getConfig().getMaxReconnectAttempts() == 0) {
                return TestResult.skipped(getName(), "Session is configured with max-reconnect-attempts 0");
            }

            // Make sure the acceptor expects more than 1, then send 1
            context.sendTestRequest();
            context.sleep(500);
            int outgoingBefore = context.getOutgoingSeqNum();
            context.setOutgoingSeqNum(1);
            context.sendTestRequest();
            log.info("Sent a TestRequest numbered 1 (acceptor expects {}), waiting to be dropped", outgoingBefore);

            if (!context.waitForDisconnect(10000)) {
                // put the numbers back so later tests are not affected
                context.disconnect();
                context.waitForDisconnect(5000);
                context.sleep(500);
                context.connect();
                context.waitForLogon();
                return TestResult.failed(getName(),
                        "Acceptor did not end the session on a MsgSeqNum too low, so there was nothing to reconnect from",
                        System.currentTimeMillis() - startTime);
            }
            long droppedAt = System.currentTimeMillis();
            log.info("Dropped by the acceptor; not calling connect (reconnect interval {} s)", intervalSeconds);

            // Nobody calls connect from here on
            long waitMs = intervalSeconds * 1000L + 15000L;
            if (!context.waitForLogon(waitMs)) {
                SessionState state = context.getState();
                context.connect();
                context.waitForLogon();
                return TestResult.failed(getName(),
                        String.format("Engine did not reconnect within %d s of being dropped (state=%s, reconnect attempts=%d)",
                                waitMs / 1000, state, context.getSession().getReconnectAttempts()),
                        System.currentTimeMillis() - startTime);
            }
            long downMs = System.currentTimeMillis() - droppedAt;

            if (downMs < intervalSeconds * 1000L - 1500L) {
                return TestResult.failed(getName(),
                        String.format("Reconnected %d ms after the drop, sooner than the %d s reconnect interval",
                                downMs, intervalSeconds),
                        System.currentTimeMillis() - startTime);
            }

            // The session works again
            int before = context.getExpectedIncomingSeqNum();
            context.sendTestRequest();
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && context.getExpectedIncomingSeqNum() == before) {
                context.sleep(50);
            }
            if (context.getExpectedIncomingSeqNum() == before) {
                return TestResult.failed(getName(), "No Heartbeat for a TestRequest after the automatic reconnect",
                        System.currentTimeMillis() - startTime);
            }

            return TestResult.passed(getName(),
                    String.format("Reconnected and logged on by itself %d ms after being dropped (interval %d s)",
                            downMs, intervalSeconds),
                    System.currentTimeMillis() - startTime);

        } catch (Exception e) {
            return TestResult.error(getName(), "Exception during test: " + e.getMessage(),
                    System.currentTimeMillis() - startTime, e);
        }
    }
}
