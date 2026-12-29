package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.InitiatorConfig;
import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.*;

import java.util.List;

/**
 * SequenceReset without GapFillFlag (reset mode) moves the number the engine expects next,
 * whatever number the SequenceReset itself carries.
 */
public class SequenceResetTest extends SessionLevelTest {

    private static final int JUMP = 10;

    @Override
    public String getName() {
        return "SequenceResetTest";
    }

    @Override
    public String getDescription() {
        return "Engine takes NewSeqNo from a SequenceReset without GapFillFlag as the next expected number";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            sendOrders(initiator, context, 1);
            int newSeqNo = initiator.getExpectedSenderNum() + JUMP;

            Message reset = new Message();
            reset.getHeader().setString(MsgType.FIELD, MsgType.SEQUENCE_RESET);
            reset.setInt(NewSeqNo.FIELD, newSeqNo);
            reset.setBoolean(GapFillFlag.FIELD, false);
            context.assertTrue(initiator.send(reset), "SequenceReset was not sent");
            initiator.setNextSenderSeqNum(newSeqNo);

            initiator.clearCaptured();
            String testReqId = initiator.sendTestRequest();
            boolean echoed = context.waitForCondition(() -> TestRequestEchoTest.hasEcho(initiator, testReqId), 5_000);
            List<Message> requests = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.RESEND_REQUEST);
            context.assertTrue(requests.isEmpty(), "The engine asked for a resend after SequenceReset to " + newSeqNo
                    + ": " + requests);
            context.assertTrue(echoed, "TestRequest numbered " + newSeqNo + " was not answered after the SequenceReset");
            context.assertTrue(initiator.isSessionLoggedOn(), "Session should still be logged on");
            return "Engine expected " + newSeqNo + " after SequenceReset";
        });
    }
}
