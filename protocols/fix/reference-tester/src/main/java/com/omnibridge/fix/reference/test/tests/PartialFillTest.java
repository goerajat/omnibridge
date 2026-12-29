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
import java.util.ArrayList;
import java.util.List;

/**
 * Tests multiple execution report handling for a single order.
 *
 * <p>Sends an order the acceptor fills in two parts (symbol PARTIAL*) and requires exactly
 * three reports for it, in this order: NEW; a partial fill of half the quantity
 * (OrdStatus=PARTIALLY_FILLED, CumQty and LeavesQty half each); the fill of the rest
 * (OrdStatus=FILLED, CumQty the whole quantity, LeavesQty 0). The three share one OrderID.</p>
 */
public class PartialFillTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(PartialFillTest.class);

    @Override
    public String getName() {
        return "PartialFillTest";
    }

    @Override
    public String getDescription() {
        return "Tests handling of multiple execution reports for a single order lifecycle";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");
            initiator.clearExecutionReports();

            // Send a limit order
            String symbol = "PARTIAL-AMZN";
            char side = Side.BUY;
            double quantity = 200;
            double price = 185.00;

            context.log("Sending order: " + symbol + " BUY " + quantity + " @ " + price);
            String clOrdId = initiator.sendNewOrderSingle(symbol, side, quantity, OrdType.LIMIT, price);
            context.assertNotNull(clOrdId, "ClOrdID should not be null");

            ExecutionReport ack = context.waitForExecutionReport(initiator, clOrdId, 10000);
            context.assertNotNull(ack, "Should receive the acknowledgement");
            context.assertEquals(ExecType.NEW, ack.getChar(ExecType.FIELD), "ExecType of report 1");
            context.assertEquals(OrdStatus.NEW, ack.getChar(OrdStatus.FIELD), "OrdStatus of report 1");
            context.assertEquals(0.0, ack.getDouble(CumQty.FIELD), "CumQty of report 1");
            String orderId = ack.getString(OrderID.FIELD);

            ExecutionReport first = context.waitForExecutionReport(initiator, clOrdId, 10000);
            context.assertNotNull(first, "Should receive the partial fill");
            context.log("Report 2: ExecType=" + first.getChar(ExecType.FIELD)
                    + ", OrdStatus=" + first.getChar(OrdStatus.FIELD));
            context.assertEquals(OrdStatus.PARTIALLY_FILLED, first.getChar(OrdStatus.FIELD), "OrdStatus of report 2");
            context.assertEquals(quantity / 2, first.getDouble(LastQty.FIELD), "LastQty of report 2");
            context.assertEquals(quantity / 2, first.getDouble(CumQty.FIELD), "CumQty of report 2");
            context.assertEquals(quantity / 2, first.getDouble(LeavesQty.FIELD), "LeavesQty of report 2");
            context.assertEquals(price, first.getDouble(LastPx.FIELD), "LastPx of report 2");
            context.assertEquals(orderId, first.getString(OrderID.FIELD), "OrderID of report 2");

            ExecutionReport second = context.waitForExecutionReport(initiator, clOrdId, 10000);
            context.assertNotNull(second, "Should receive the final fill");
            context.log("Report 3: ExecType=" + second.getChar(ExecType.FIELD)
                    + ", OrdStatus=" + second.getChar(OrdStatus.FIELD));
            context.assertEquals(OrdStatus.FILLED, second.getChar(OrdStatus.FIELD), "OrdStatus of report 3");
            context.assertEquals(quantity / 2, second.getDouble(LastQty.FIELD), "LastQty of report 3");
            context.assertEquals(quantity, second.getDouble(CumQty.FIELD), "CumQty of report 3");
            context.assertEquals(0.0, second.getDouble(LeavesQty.FIELD), "LeavesQty of report 3");
            context.assertEquals(orderId, second.getString(OrderID.FIELD), "OrderID of report 3");

            ExecutionReport fourth = context.waitForExecutionReport(initiator, clOrdId, 500);
            context.assertTrue(fourth == null, "A filled order should get no further report");

            return TestResult.builder(getName())
                    .passed("NEW, partial fill of " + (int) (quantity / 2) + ", fill of the rest, in order")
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
