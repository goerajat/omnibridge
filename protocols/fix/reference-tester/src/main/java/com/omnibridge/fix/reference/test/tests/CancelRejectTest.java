package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.ReferenceTest;
import com.omnibridge.fix.reference.test.TestContext;
import com.omnibridge.fix.reference.test.TestResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import quickfix.field.*;
import quickfix.fix44.ExecutionReport;

import java.time.Instant;

/**
 * Tests OrderCancelReject handling.
 *
 * <p>Sends an OrderCancelRequest and an OrderCancelReplaceRequest for an order the acceptor
 * never received and requires an OrderCancelReject (35=9) for each, naming the request's
 * ClOrdID and OrigClOrdID, with CxlRejReason=1 (unknown order) and the matching
 * CxlRejResponseTo, and no ExecutionReport. A cancel of an order the acceptor does hold is
 * covered by OrderCancelTest.</p>
 */
public class CancelRejectTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(CancelRejectTest.class);

    @Override
    public String getName() {
        return "CancelRejectTest";
    }

    @Override
    public String getDescription() {
        return "Tests OrderCancelReject for a cancel and a replace of an unknown order";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");
            initiator.clearExecutionReports();
            initiator.clearCancelRejects();

            String symbol = "TSLA";
            char side = Side.BUY;
            String unknownOrder = "NEVER-SENT-" + System.nanoTime();

            context.log("Sending cancel request for unknown order " + unknownOrder);
            String cancelClOrdId = initiator.sendOrderCancelRequest(unknownOrder, symbol, side);
            context.assertNotNull(cancelClOrdId, "Cancel ClOrdID should not be null");
            checkReject(initiator, context, cancelClOrdId, unknownOrder,
                    CxlRejResponseTo.ORDER_CANCEL_REQUEST);

            context.log("Sending cancel/replace request for unknown order " + unknownOrder);
            String replaceClOrdId = initiator.sendOrderCancelReplaceRequest(unknownOrder, symbol, side,
                    100, 250.00, OrdType.LIMIT);
            context.assertNotNull(replaceClOrdId, "Replace ClOrdID should not be null");
            checkReject(initiator, context, replaceClOrdId, unknownOrder,
                    CxlRejResponseTo.ORDER_CANCEL_REPLACE_REQUEST);

            return TestResult.builder(getName())
                    .passed("OrderCancelReject (unknown order) received for a cancel and for a replace")
                    .startTime(startTime)
                    .build();

        } catch (AssertionError e) {
            return TestResult.builder(getName())
                    .failed(e.getMessage())
                    .startTime(startTime)
                    .build();
        } catch (Exception e) {
            return TestResult.builder(getName())
                    .error("Exception: " + e.getMessage(), e)
                    .startTime(startTime)
                    .build();
        }
    }

    private void checkReject(ReferenceInitiator initiator, TestContext context, String requestClOrdId,
                             String origClOrdId, char responseTo) throws Exception {
        quickfix.Message reject = initiator.pollCancelReject(5000);
        context.assertNotNull(reject, "Should receive an OrderCancelReject for " + requestClOrdId);
        context.log("Received OrderCancelReject: " + reject.toString().replace('\u0001', '|'));

        context.assertEquals(requestClOrdId, reject.getString(ClOrdID.FIELD), "ClOrdID of the reject");
        context.assertEquals(origClOrdId, reject.getString(OrigClOrdID.FIELD), "OrigClOrdID of the reject");
        context.assertEquals(responseTo, reject.getChar(CxlRejResponseTo.FIELD), "CxlRejResponseTo");
        context.assertTrue(reject.isSetField(CxlRejReason.FIELD), "CxlRejReason should be set");
        context.assertEquals(CxlRejReason.UNKNOWN_ORDER, reject.getInt(CxlRejReason.FIELD), "CxlRejReason");

        ExecutionReport report = initiator.pollExecutionReport(requestClOrdId, 1000);
        context.assertTrue(report == null, "A rejected request should get no ExecutionReport, got ExecType="
                + (report != null ? report.getChar(ExecType.FIELD) : ' '));
    }
}
