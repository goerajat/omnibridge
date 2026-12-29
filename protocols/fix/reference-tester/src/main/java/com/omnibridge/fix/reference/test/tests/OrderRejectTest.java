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
 * Tests order rejection handling.
 *
 * <p>Sends a NewOrderSingle with zero quantity and requires the acceptor to answer with an
 * ExecutionReport for that ClOrdID with ExecType=REJECTED and OrdStatus=REJECTED, to send no
 * other report for it, and to go on accepting valid orders.</p>
 */
public class OrderRejectTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(OrderRejectTest.class);

    @Override
    public String getName() {
        return "OrderRejectTest";
    }

    @Override
    public String getDescription() {
        return "Tests order rejection handling with invalid order parameters";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");
            initiator.clearExecutionReports();

            // Send an order with zero quantity — should trigger rejection
            String symbol = "MSFT";
            char side = Side.BUY;
            double quantity = 0;

            context.log("Sending order with zero quantity to trigger rejection...");
            String clOrdId = initiator.sendNewOrderSingle(symbol, side, quantity, OrdType.LIMIT, 50.00);
            context.assertNotNull(clOrdId, "ClOrdID should not be null");
            context.log("Order sent with ClOrdID: " + clOrdId);

            // The report for this order, not a late one from an earlier test
            ExecutionReport execReport = context.waitForExecutionReport(initiator, clOrdId, 10000);
            context.assertNotNull(execReport, "Should receive an execution report for " + clOrdId);

            char execType = execReport.getChar(ExecType.FIELD);
            char ordStatus = execReport.getChar(OrdStatus.FIELD);
            String text = execReport.isSetField(Text.FIELD) ? execReport.getString(Text.FIELD) : "";
            context.log("Received ExecutionReport: ExecType=" + execType + ", OrdStatus=" + ordStatus
                    + ", Text=" + text);

            context.assertEquals(ExecType.REJECTED, execType, "ExecType of a zero-quantity order");
            context.assertEquals(OrdStatus.REJECTED, ordStatus, "OrdStatus of a zero-quantity order");
            context.assertTrue(!text.isEmpty(), "A rejection should say why (Text)");

            ExecutionReport second = context.waitForExecutionReport(initiator, clOrdId, 1000);
            context.assertTrue(second == null, "A rejected order should get no further report, got ExecType="
                    + (second != null ? second.getChar(ExecType.FIELD) : ' '));

            // The rejection is of the order, not of the session: a valid order is still accepted
            String validClOrdId = initiator.sendNewOrderSingle("MSFT", side, 100, OrdType.LIMIT, 50.00);
            ExecutionReport ack = context.waitForExecutionReport(initiator, validClOrdId, 10000);
            context.assertNotNull(ack, "A valid order after the rejection should be acknowledged");
            context.assertEquals(ExecType.NEW, ack.getChar(ExecType.FIELD),
                    "ExecType of the valid order's first report");

            return TestResult.builder(getName())
                    .passed("Zero-quantity order rejected (" + text + "); next order accepted")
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
}
