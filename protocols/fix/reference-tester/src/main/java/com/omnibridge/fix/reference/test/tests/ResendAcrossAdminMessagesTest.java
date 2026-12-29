package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.Message;
import quickfix.field.GapFillFlag;
import quickfix.field.MsgType;
import quickfix.field.NewSeqNo;

import java.util.ArrayList;
import java.util.List;

/**
 * The range asked for holds Heartbeats between the ExecutionReports. The engine must resend
 * the reports and stand a SequenceReset-GapFill in for each run of Heartbeats, in sequence
 * order, so that QuickFIX/J sees no gap and loses no report.
 */
public class ResendAcrossAdminMessagesTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "ResendAcrossAdminMessagesTest";
    }

    @Override
    public String getDescription() {
        return "Engine answers a ResendRequest over a range with Heartbeats in it: gap fills in order between the resent reports";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            List<Message> originals = new ArrayList<>();
            for (int round = 0; round < 3; round++) {
                originals.addAll(sendOrders(initiator, context, 1));
                // a Heartbeat from the engine between this order's reports and the next one's
                int before = initiator.getExpectedTargetNum();
                initiator.sendTestRequest();
                context.assertTrue(context.waitForCondition(() -> initiator.getExpectedTargetNum() > before, 5_000),
                        "No Heartbeat in answer to a TestRequest");
            }
            int first = seqNum(originals.get(0));
            int expectedAfter = initiator.getExpectedTargetNum() + 1;
            context.assertTrue(expectedAfter - 1 - first > originals.size(),
                    "The range should hold administrative messages as well");

            requestResendFrom(initiator, context, first, 10_000);

            assertResent(initiator, context, originals);
            List<Message> gapFills = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.SEQUENCE_RESET);
            context.assertTrue(gapFills.size() >= 3, "A gap fill for each run of Heartbeats: received " + gapFills.size());
            for (Message gapFill : gapFills) {
                context.assertTrue(gapFill.isSetField(GapFillFlag.FIELD) && gapFill.getBoolean(GapFillFlag.FIELD),
                        "SequenceReset " + seqNum(gapFill) + " should be a gap fill");
                context.assertTrue(gapFill.getInt(NewSeqNo.FIELD) > seqNum(gapFill),
                        "Gap fill " + seqNum(gapFill) + " has NewSeqNo " + gapFill.getInt(NewSeqNo.FIELD));
            }
            context.assertEquals(expectedAfter, initiator.getExpectedTargetNum(), "Number QuickFIX/J expects next");
            return originals.size() + " ExecutionReports resent around " + gapFills.size() + " gap fills, from " + first;
        });
    }
}
