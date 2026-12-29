package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.Message;

import java.util.List;

/**
 * QuickFIX/J asks the engine to resend ExecutionReports it has already received, and must get
 * each of them again, once, in order, marked PossDup, and end on the right sequence number.
 */
public class ResendFromEngineTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "ResendFromEngineTest";
    }

    @Override
    public String getDescription() {
        return "Engine answers a ResendRequest: every ExecutionReport again with PossDupFlag, in order";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            List<Message> originals = sendOrders(initiator, context, 3);
            int expectedAfter = initiator.getExpectedTargetNum() + 1;

            requestResendFrom(initiator, context, seqNum(originals.get(0)), 10_000);

            assertResent(initiator, context, originals);
            context.assertEquals(expectedAfter, initiator.getExpectedTargetNum(),
                    "Number QuickFIX/J expects next (the resent range, then the Heartbeat)");
            return originals.size() + " ExecutionReports resent with PossDupFlag, MsgSeqNum "
                    + brief(seqNums(originals));
        });
    }
}
