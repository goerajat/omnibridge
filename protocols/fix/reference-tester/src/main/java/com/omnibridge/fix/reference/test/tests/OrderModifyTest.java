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
 * Tests order modification (cancel/replace).
 *
 * <p>Sends an order the acceptor leaves resting (symbol NOFILL*), requires a NEW report and
 * nothing after it, replaces its quantity and price and requires an ExecutionReport for the
 * replace's ClOrdID with ExecType=REPLACED carrying the new quantity and price.</p>
 */
public class OrderModifyTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(OrderModifyTest.class);

    @Override
    public String getName() {
        return "OrderModifyTest";
    }

    @Override
    public String getDescription() {
        return "Tests submitting an order and modifying it via cancel/replace";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            // Verify we're logged on
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");

            // Clear any previous execution reports
            initiator.clearExecutionReports();

            // Send initial order
            String symbol = "NOFILL-GOOGL";
            char side = Side.SELL;
            double originalQty = 50;
            double originalPrice = 140.00;

            context.log("Sending initial order: " + symbol + " SELL " + originalQty + " @ " + originalPrice);
            String clOrdId = initiator.sendNewOrderSingle(symbol, side, originalQty, OrdType.LIMIT, originalPrice);
            context.assertNotNull(clOrdId, "ClOrdID should not be null");
            context.log("Order sent with ClOrdID: " + clOrdId);

            // Wait for acknowledgment matching our ClOrdID
            ExecutionReport ackReport = context.waitForExecutionReport(initiator, clOrdId, 10000);
            context.assertNotNull(ackReport, "Should receive acknowledgment for " + clOrdId);

            char ackExecType = ackReport.getChar(ExecType.FIELD);
            context.log("Received acknowledgment: ExecType=" + ackExecType);

            context.assertEquals(ExecType.NEW, ackExecType, "ExecType of the first report");

            // A NOFILL order rests: nothing follows the acknowledgement
            ExecutionReport unexpected = context.waitForExecutionReport(initiator, clOrdId, 500);
            context.assertTrue(unexpected == null, "A NOFILL order should get no report after NEW, got ExecType="
                    + (unexpected != null ? unexpected.getChar(ExecType.FIELD) : ' '));

            // Send cancel/replace to modify
            double newQty = 75;
            double newPrice = 142.50;

            context.log("Sending cancel/replace: new qty=" + newQty + ", new price=" + newPrice);
            String replaceClOrdId = initiator.sendOrderCancelReplaceRequest(
                    clOrdId, symbol, side, newQty, newPrice, OrdType.LIMIT);
            context.assertNotNull(replaceClOrdId, "Replace ClOrdID should not be null");
            context.log("Replace request sent with ClOrdID: " + replaceClOrdId);

            // Wait for replace confirmation matching our replace ClOrdID
            ExecutionReport replaceReport = context.waitForExecutionReport(initiator, replaceClOrdId, 10000);
            context.assertNotNull(replaceReport, "Should receive replace confirmation for " + replaceClOrdId);

            char replaceExecType = replaceReport.getChar(ExecType.FIELD);
            context.log("Received replace response: ExecType=" + replaceExecType);

            context.assertEquals(ExecType.REPLACED, replaceExecType, "ExecType of the replace's report");
            context.assertEquals(newQty, replaceReport.getDouble(OrderQty.FIELD), "OrderQty after the replace");
            context.assertEquals(newQty, replaceReport.getDouble(LeavesQty.FIELD), "LeavesQty after the replace");
            context.assertEquals(newPrice, replaceReport.getDouble(Price.FIELD), "Price after the replace");
            context.assertEquals(0.0, replaceReport.getDouble(CumQty.FIELD), "CumQty of an unfilled order");

            return TestResult.builder(getName())
                    .passed("Order submitted and modified successfully")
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
