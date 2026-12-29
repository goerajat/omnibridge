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
 * Tests order cancellation.
 *
 * <p>Sends an order the acceptor leaves resting (symbol NOFILL*), requires a NEW report and
 * nothing after it, cancels it and requires an ExecutionReport for the cancel's ClOrdID with
 * ExecType=CANCELED, OrdStatus=CANCELED and LeavesQty=0.</p>
 */
public class OrderCancelTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(OrderCancelTest.class);

    @Override
    public String getName() {
        return "OrderCancelTest";
    }

    @Override
    public String getDescription() {
        return "Tests submitting an order and then cancelling it";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            // Verify we're logged on
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");

            // Clear any previous execution reports
            initiator.clearExecutionReports();

            // Send a new order first
            String symbol = "NOFILL-MSFT";
            char side = Side.BUY;

            context.log("Sending initial order...");
            String clOrdId = initiator.sendNewOrderSingle(symbol, side, 100, OrdType.LIMIT, 300.00);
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

            // Send cancel request
            context.log("Sending cancel request for ClOrdID: " + clOrdId);
            String cancelClOrdId = initiator.sendOrderCancelRequest(clOrdId, symbol, side);
            context.assertNotNull(cancelClOrdId, "Cancel ClOrdID should not be null");
            context.log("Cancel request sent with ClOrdID: " + cancelClOrdId);

            // Wait for cancel confirmation matching our cancel ClOrdID
            ExecutionReport cancelReport = context.waitForExecutionReport(initiator, cancelClOrdId, 10000);
            context.assertNotNull(cancelReport, "Should receive cancel confirmation for " + cancelClOrdId);

            char cancelExecType = cancelReport.getChar(ExecType.FIELD);
            char cancelOrdStatus = cancelReport.getChar(OrdStatus.FIELD);

            context.log("Received cancel response: ExecType=" + cancelExecType +
                    ", OrdStatus=" + cancelOrdStatus);

            context.assertEquals(ExecType.CANCELED, cancelExecType, "ExecType of the cancel's report");
            context.assertEquals(OrdStatus.CANCELED, cancelOrdStatus, "OrdStatus of the cancel's report");
            context.assertEquals(0.0, cancelReport.getDouble(LeavesQty.FIELD), "LeavesQty of a cancelled order");
            context.assertEquals(symbol, cancelReport.getString(Symbol.FIELD), "Symbol of the cancel's report");

            return TestResult.builder(getName())
                    .passed("Order submitted and cancelled successfully")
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
