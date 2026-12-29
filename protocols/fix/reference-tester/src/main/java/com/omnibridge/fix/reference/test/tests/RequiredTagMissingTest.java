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
 * A NewOrderSingle without its required ClOrdID cannot be answered with an ExecutionReport;
 * the engine must refuse it with a session-level Reject or a BusinessMessageReject that names
 * the message, and keep the session.
 */
public class RequiredTagMissingTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "RequiredTagMissingTest";
    }

    @Override
    public String getDescription() {
        return "Engine rejects a NewOrderSingle without ClOrdID (Reject or BusinessMessageReject with RefSeqNum)";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        Message order = new Message();
        order.getHeader().setString(MsgType.FIELD, MsgType.ORDER_SINGLE);
        order.setChar(HandlInst.FIELD, HandlInst.AUTOMATED_EXECUTION_ORDER_PRIVATE_NO_BROKER_INTERVENTION);
        order.setString(Symbol.FIELD, "AAPL");
        order.setChar(Side.FIELD, Side.BUY);
        order.setUtcTimeStamp(TransactTime.FIELD, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        order.setDouble(OrderQty.FIELD, 100);
        order.setChar(OrdType.FIELD, OrdType.LIMIT);
        order.setDouble(Price.FIELD, 150.00);

        return expectRejection(shared, context, order, "NewOrderSingle without ClOrdID");
    }

    /** Send the message on the shared session and wait for a Reject or BusinessMessageReject naming it. */
    static String expectRejection(ReferenceInitiator shared, TestContext context, Message message, String what)
            throws Exception {
        shared.clearCaptured();
        int seqNum = shared.getExpectedSenderNum();
        context.assertTrue(shared.send(message), what + " was not sent");

        String[] found = new String[1];
        boolean rejected = context.waitForCondition(() -> (found[0] = rejectionOf(shared, seqNum)) != null, 5_000);
        context.assertTrue(rejected, "No Reject or BusinessMessageReject with RefSeqNum " + seqNum + " for the " + what
                + " within 5 s; received " + shared.getAdminReceived().size() + " administrative and "
                + shared.getAppReceived().size() + " application messages: " + shared.getAppReceived());
        context.assertTrue(shared.isSessionLoggedOn(), "Session should still be logged on");
        return what + " refused with " + found[0];
    }

    private static String rejectionOf(ReferenceInitiator initiator, int seqNum) {
        try {
            for (Message reject : ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.REJECT)) {
                if (reject.isSetField(RefSeqNum.FIELD) && reject.getInt(RefSeqNum.FIELD) == seqNum) {
                    return "Reject (reason " + (reject.isSetField(SessionRejectReason.FIELD)
                            ? reject.getString(SessionRejectReason.FIELD) : "not given") + ")";
                }
            }
            for (Message reject : ReferenceInitiator.ofType(initiator.getAppReceived(), MsgType.BUSINESS_MESSAGE_REJECT)) {
                if (reject.isSetField(RefSeqNum.FIELD) && reject.getInt(RefSeqNum.FIELD) == seqNum) {
                    return "BusinessMessageReject (reason " + reject.getString(BusinessRejectReason.FIELD) + ")";
                }
            }
        } catch (FieldNotFound e) {
            // not the rejection looked for
        }
        return null;
    }
}
