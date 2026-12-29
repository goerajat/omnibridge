package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.field.MsgType;

/**
 * A message numbered below what the engine expects, without PossDupFlag, is a serious error:
 * the engine must end the session rather than process it.
 */
public class SequenceTooLowTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "SequenceTooLowTest";
    }

    @Override
    public String getDescription() {
        return "Engine ends the session on a MsgSeqNum lower than expected without PossDupFlag";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> config.reconnectInterval(30), initiator -> {
            sendOrders(initiator, context, 2);
            int next = initiator.getExpectedSenderNum();
            context.assertTrue(next > 2, "Sender number should have advanced: " + next);

            initiator.clearCaptured();
            initiator.setNextSenderSeqNum(1);
            initiator.sendTestRequest();

            boolean ended = context.waitForCondition(() -> !initiator.isSessionLoggedOn(), 5_000);
            boolean logout = !ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.LOGOUT).isEmpty();
            boolean answered = !ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.HEARTBEAT).isEmpty();
            context.assertFalse(answered, "The engine answered a TestRequest numbered 1 when it expected " + next);
            context.assertTrue(ended, "The engine kept the session after MsgSeqNum 1 when it expected " + next);
            return "Session ended on MsgSeqNum 1 (expected " + next + "), "
                    + (logout ? "with a Logout" : "by disconnect without a Logout");
        });
    }
}
