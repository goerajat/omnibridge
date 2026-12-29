package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.ResetSeqNumFlag;

import java.util.List;

/**
 * The connection drops and comes back without a sequence reset. Both sides must carry on from
 * where they were, and the two ExecutionReports QuickFIX/J "lost" (its expected number is
 * moved back while it is down) must be recovered at logon.
 */
public class ReconnectWithoutResetTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "ReconnectWithoutResetTest";
    }

    @Override
    public String getDescription() {
        return "Reconnect without ResetSeqNumFlag: numbers continue and missed messages are recovered at logon";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> config.resetOnLogon(false), initiator -> {
            List<Message> reports = sendOrders(initiator, context, 2);
            List<Message> lost = reports.subList(reports.size() - 2, reports.size());
            int senderBefore = initiator.getExpectedSenderNum();
            int targetBefore = initiator.getExpectedTargetNum();

            initiator.clearCaptured();
            initiator.dropConnection();
            initiator.setNextTargetSeqNum(seqNum(lost.get(0)));

            context.assertTrue(context.waitForCondition(initiator::isSessionLoggedOn, 15_000),
                    "No logon after the reconnect");
            boolean caughtUp = context.waitForCondition(() -> initiator.getExpectedTargetNum() > targetBefore, 10_000);
            Thread.sleep(300);

            List<Message> logonsSent = ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.LOGON);
            List<Message> logonsReceived = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.LOGON);
            context.assertEquals(1, logonsSent.size(), "Logons sent for one reconnect");
            context.assertEquals(1, logonsReceived.size(), "Logons received for one reconnect");
            Message sent = logonsSent.get(0);
            context.assertFalse(sent.isSetField(ResetSeqNumFlag.FIELD) && sent.getBoolean(ResetSeqNumFlag.FIELD),
                    "The reconnect should not reset sequence numbers");
            context.assertEquals(senderBefore, seqNum(sent), "MsgSeqNum of QuickFIX/J's Logon");
            context.assertEquals(targetBefore, seqNum(logonsReceived.get(0)), "MsgSeqNum of the engine's Logon");

            context.assertTrue(caughtUp, "QuickFIX/J did not recover what it missed: it expects "
                    + initiator.getExpectedTargetNum() + ", the engine's Logon was " + targetBefore);
            assertResent(initiator, context, lost);

            List<Message> after = sendOrders(initiator, context, 1);
            return "Numbers continued (Logon " + senderBefore + " / " + targetBefore + "), " + lost.size()
                    + " reports recovered at logon, next order answered with " + after.size() + " reports";
        });
    }
}
