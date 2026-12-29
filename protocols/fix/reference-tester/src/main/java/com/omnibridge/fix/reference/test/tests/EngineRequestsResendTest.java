package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.Message;
import quickfix.field.BeginSeqNo;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.Side;

import java.util.ArrayList;
import java.util.List;

/**
 * QuickFIX/J skips five sequence numbers and then sends three orders. The engine must ask
 * once for what it missed, take QuickFIX/J's gap fill, and process each order once: one
 * acknowledgement (ExecType=NEW) per order. Fills are not counted, the sample acceptor fills
 * at random.
 */
public class EngineRequestsResendTest extends SessionLevelTest {

    private static final int SKIPPED = 5;
    private static final int ORDERS = 3;

    @Override
    public String getName() {
        return "EngineRequestsResendTest";
    }

    @Override
    public String getDescription() {
        return "Engine sees a gap in incoming numbers: one ResendRequest, then each order processed once";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            sendOrders(initiator, context, 1);

            int firstMissing = initiator.getExpectedSenderNum();
            initiator.clearCaptured();
            initiator.setNextSenderSeqNum(firstMissing + SKIPPED);
            List<String> sent = new ArrayList<>();
            for (int i = 0; i < ORDERS; i++) {
                sent.add(initiator.sendNewOrderSingle("AAPL", Side.BUY, 100, OrdType.LIMIT, 150.00));
            }

            boolean answered = context.waitForCondition(
                    () -> acknowledgements(initiator).size() >= ORDERS, 10_000);
            Thread.sleep(1_000);
            List<Message> requests = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.RESEND_REQUEST);
            List<Message> reports = acknowledgements(initiator);
            context.assertTrue(answered, "Orders sent after the gap were not all acknowledged: " + reports.size()
                    + " acknowledgements for " + ORDERS + " orders, " + requests.size() + " ResendRequests received");

            context.assertEquals(1, requests.size(), "ResendRequests from the engine for one gap");
            context.assertEquals(firstMissing, requests.get(0).getInt(BeginSeqNo.FIELD), "BeginSeqNo of the ResendRequest");
            for (String clOrdId : sent) {
                long count = reports.stream().filter(r -> clOrdId.equals(field(r, ClOrdID.FIELD))).count();
                context.assertEquals(1L, count, "Acknowledgements (ExecType=NEW) for order " + clOrdId);
            }
            context.assertTrue(initiator.isSessionLoggedOn(), "Session should still be logged on");
            return "One ResendRequest from " + firstMissing + "; " + ORDERS + " orders each acknowledged once";
        });
    }

    private static List<Message> acknowledgements(ReferenceInitiator initiator) {
        List<Message> acknowledgements = new ArrayList<>();
        for (Message report : executionReports(initiator.getAppReceived())) {
            if (String.valueOf(ExecType.NEW).equals(field(report, ExecType.FIELD))) {
                acknowledgements.add(report);
            }
        }
        return acknowledgements;
    }

    private static String field(Message message, int tag) {
        try {
            return message.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return null;
        }
    }
}
