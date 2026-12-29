package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.Message;

import java.util.List;

/**
 * A resend of a couple of thousand ExecutionReports: more than the engine can hand to the
 * socket in one go. None may be dropped.
 */
public class LargeResendTest extends SessionLevelTest {

    private static final int ORDERS = 1000;

    @Override
    public String getName() {
        return "LargeResendTest";
    }

    @Override
    public String getDescription() {
        return "Engine resends the ExecutionReports of " + ORDERS + " orders without dropping any";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            List<Message> originals = sendOrders(initiator, context, ORDERS);
            int expectedAfter = initiator.getExpectedTargetNum() + 1;

            requestResendFrom(initiator, context, seqNum(originals.get(0)), 60_000);

            assertResent(initiator, context, originals);
            context.assertEquals(expectedAfter, initiator.getExpectedTargetNum(), "Number QuickFIX/J expects next");
            return originals.size() + " ExecutionReports resent";
        });
    }
}
