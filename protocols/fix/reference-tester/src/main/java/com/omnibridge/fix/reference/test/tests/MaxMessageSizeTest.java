package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.ReferenceTest;
import com.omnibridge.fix.reference.test.TestContext;
import com.omnibridge.fix.reference.test.TestResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import quickfix.Session;
import quickfix.SessionNotFound;
import quickfix.field.*;
import quickfix.fix44.ExecutionReport;
import quickfix.fix44.NewOrderSingle;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Tests handling of messages exceeding typical buffer sizes.
 *
 * <p>Sends a NewOrderSingle with a 3000-character Text (58) field and requires the acceptor
 * to acknowledge that order (ExecType=NEW for its ClOrdID), and then to acknowledge an
 * ordinary order sent after it, which shows the large message was read to its end and left
 * the stream and the sequence numbers intact.</p>
 */
public class MaxMessageSizeTest implements ReferenceTest {

    private static final Logger log = LoggerFactory.getLogger(MaxMessageSizeTest.class);

    private static final int LARGE_TEXT_SIZE = 3000;

    @Override
    public String getName() {
        return "MaxMessageSizeTest";
    }

    @Override
    public String getDescription() {
        return "Validates engine handles messages with " + LARGE_TEXT_SIZE + "-character Text field";
    }

    @Override
    public TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();

        try {
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");

            // Clear any previous execution reports
            initiator.clearExecutionReports();

            // Build a large text string (3000 characters)
            String largeText = "A".repeat(LARGE_TEXT_SIZE);
            context.log("Building NewOrderSingle with " + LARGE_TEXT_SIZE + "-character Text field");

            // Build NewOrderSingle manually with the large Text field
            String clOrdId = "MAX-MSG-" + System.currentTimeMillis();
            NewOrderSingle order = new NewOrderSingle(
                    new ClOrdID(clOrdId),
                    new Side(Side.BUY),
                    new TransactTime(LocalDateTime.now()),
                    new OrdType(OrdType.LIMIT)
            );

            order.set(new Symbol("TEST"));
            order.set(new OrderQty(100));
            order.set(new Price(150.00));
            order.set(new HandlInst('1'));
            order.set(new TimeInForce(TimeInForce.DAY));
            order.set(new Text(largeText));

            context.log("Sending large message (Text field: " + LARGE_TEXT_SIZE + " chars)");

            // Send via QuickFIX/J Session.sendToTarget
            try {
                Session.sendToTarget(order, initiator.getCurrentSession());
            } catch (SessionNotFound e) {
                return TestResult.builder(getName())
                        .failed("Session not found when sending large message: " + e.getMessage())
                        .startTime(startTime)
                        .build();
            }

            context.log("Large message sent with ClOrdID: " + clOrdId);

            ExecutionReport execReport = context.waitForExecutionReport(initiator, clOrdId, 15000);
            context.assertNotNull(execReport, "Should receive an execution report for the large order");
            char execType = execReport.getChar(ExecType.FIELD);
            context.log("Received ExecutionReport: ExecType=" + execType +
                    ", OrdStatus=" + execReport.getChar(OrdStatus.FIELD));
            context.assertEquals(ExecType.NEW, execType, "ExecType of the large order's first report");
            context.assertEquals(100.0, execReport.getDouble(OrderQty.FIELD),
                    "OrderQty echoed from the large order (the field after which Text was sent)");

            // The bytes after the large message are read as the next message
            String nextClOrdId = initiator.sendNewOrderSingle("TEST", Side.BUY, 200, OrdType.LIMIT, 150.00);
            ExecutionReport next = context.waitForExecutionReport(initiator, nextClOrdId, 10000);
            context.assertNotNull(next, "The order after the large message should be acknowledged");
            context.assertEquals(ExecType.NEW, next.getChar(ExecType.FIELD),
                    "ExecType of the following order's first report");
            context.assertTrue(initiator.isLoggedOn(), "Session should still be logged on");

            return TestResult.builder(getName())
                    .passed(String.format("Large message (%d-char Text field) acknowledged, "
                            + "and the order after it", LARGE_TEXT_SIZE))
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
