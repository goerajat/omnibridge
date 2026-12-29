package com.omnibridge.apps.fix.acceptor;

import com.omnibridge.fix.engine.session.FixSession;
import com.omnibridge.fix.engine.session.MessageListener;
import com.omnibridge.fix.message.FixTags;
import com.omnibridge.fix.message.IncomingFixMessage;
import com.omnibridge.fix.message.RingBufferOutgoingMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Message listener for the sample FIX acceptor: answers orders, cancels and replaces with
 * execution reports so that an initiator, or a test, has a predictable counterparty.
 *
 * <p>What an accepted order gets after its NEW report depends on its symbol:</p>
 * <ul>
 *   <li>{@code NOFILL*}: nothing more; the order rests (to be cancelled or replaced);</li>
 *   <li>{@code PARTIAL*}: a partial fill of half the quantity, then a fill of the rest;</li>
 *   <li>any other symbol: one fill of the whole quantity, with probability {@code fillRate}
 *       (1.0 by default, so always).</li>
 * </ul>
 * <p>It is not an order book: it keeps no quantities or states, and the exchange simulator
 * is the place for order-lifecycle rules.</p>
 */
public class AcceptorMessageListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(AcceptorMessageListener.class);

    private final AtomicLong execIdCounter = new AtomicLong(1);
    private final AtomicLong orderIdCounter = new AtomicLong(1);
    private final double fillRate;
    private final boolean latencyMode;

    // Statistics counters
    private final AtomicLong messagesReceived = new AtomicLong(0);
    private final AtomicLong ordersReceived = new AtomicLong(0);
    private final AtomicLong cancelRequestsReceived = new AtomicLong(0);
    private final AtomicLong replaceRequestsReceived = new AtomicLong(0);
    private final AtomicLong executionReportsSent = new AtomicLong(0);

    private static final int OrigClOrdID = 41;
    private static final int CxlRejReason = 102;
    private static final int CxlRejResponseTo = 434;
    private static final int CXL_REJ_REASON_UNKNOWN_ORDER = 1;
    private static final char CXL_REJ_RESPONSE_TO_CANCEL = '1';
    private static final char CXL_REJ_RESPONSE_TO_REPLACE = '2';
    private static final int MAX_KNOWN_ORDERS = 100_000;

    /** Symbol prefix of an order that is acknowledged and never filled. */
    public static final String NO_FILL_PREFIX = "NOFILL";
    /** Symbol prefix of an order that is filled in two parts. */
    public static final String PARTIAL_FILL_PREFIX = "PARTIAL";

    /**
     * The orders this acceptor has accepted, by session and ClOrdID, so that a cancel or a
     * replace of an order it never saw is answered with an OrderCancelReject. The most recent
     * {@value #MAX_KNOWN_ORDERS}; not kept in latency mode, where every cancel is accepted.
     */
    private final Map<String, Boolean> knownOrders = Collections.synchronizedMap(
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_KNOWN_ORDERS;
                }
            });

    /**
     * Create a message listener with default settings.
     */
    public AcceptorMessageListener() {
        this(1.0, false);
    }

    /**
     * Create a message listener with custom settings.
     *
     * @param fillRate probability of a fill for symbols without a rule of their own (0.0-1.0)
     * @param latencyMode if true, minimize logging and skip fill simulation
     */
    public AcceptorMessageListener(double fillRate, boolean latencyMode) {
        this.fillRate = fillRate;
        this.latencyMode = latencyMode;
    }

    @Override
    public void onMessage(FixSession session, IncomingFixMessage message) {
        long count = messagesReceived.incrementAndGet();
        if (!latencyMode && count % 100 == 0) {
            log.error("Received {} messages", count);
        }

        String msgType = message.getMsgType();
        if (!latencyMode) {
            log.info("Received message: {} from {}", msgType, session.getConfig().getSessionId());
        }

        switch (msgType) {
            case FixTags.MsgTypes.NewOrderSingle:
                handleNewOrder(session, message);
                break;
            case FixTags.MsgTypes.OrderCancelRequest:
                handleOrderCancel(session, message);
                break;
            case FixTags.MsgTypes.OrderCancelReplaceRequest:
                handleOrderReplace(session, message);
                break;
            default:
                // The listener is also handed administrative messages, which the session answers
                if (isApplicationMessage(msgType)) {
                    log.warn("Unsupported message type: {}", msgType);
                    session.businessReject(message, FixSession.BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE,
                            "Unsupported message type " + msgType);
                }
        }
    }

    /** Not a session-level message, and not itself a BusinessMessageReject (never answered with one). */
    private static boolean isApplicationMessage(String msgType) {
        if (FixTags.MSG_TYPE_BUSINESS_REJECT.equals(msgType)) {
            return false;
        }
        return !(msgType.length() == 1 && "012345A".indexOf(msgType.charAt(0)) >= 0);
    }

    @Override
    public void onReject(FixSession session, int refSeqNum, String refMsgType, int rejectReason, String text) {
        log.warn("Message {} (type {}) rejected: {} - {}", refSeqNum, refMsgType, rejectReason, text);
    }

    private void handleNewOrder(FixSession session, IncomingFixMessage order) {
        ordersReceived.incrementAndGet();
        CharSequence clOrdId = order.getCharSequence(FixTags.ClOrdID);
        if (clOrdId == null || clOrdId.length() == 0) {
            // No ClOrdID to answer on: the order cannot be acknowledged or rejected by ExecutionReport
            session.rejectMessage(order, FixTags.ClOrdID, FixTags.SESSION_REJECT_REASON_REQUIRED_TAG_MISSING,
                    "Required tag missing: ClOrdID");
            return;
        }
        CharSequence symbol = order.getCharSequence(FixTags.Symbol);
        char side = order.getChar(FixTags.Side);
        int orderQty = order.getInt(FixTags.OrderQty);
        char ordType = order.getChar(FixTags.OrdType);
        double price = order.getDouble(FixTags.Price);

        if (!latencyMode) {
            log.info("New Order: ClOrdID={}, Symbol={}, Side={}, Qty={}, Type={}, Price={}",
                    clOrdId, symbol, side, orderQty, ordType, price);
        }

        long orderId = orderIdCounter.getAndIncrement();

        if (orderQty <= 0) {
            sendExecutionReport(session, clOrdId, orderId, symbol, side,
                    FixTags.EXEC_TYPE_REJECTED, FixTags.ORD_STATUS_REJECTED,
                    orderQty, 0, 0, price, 0, "Order rejected: OrderQty must be positive");
            return;
        }
        if (!latencyMode) {
            rememberOrder(session, clOrdId);
        }

        // Send acknowledgment (New)
        sendExecutionReport(session, clOrdId, orderId, symbol, side,
                FixTags.EXEC_TYPE_NEW, FixTags.ORD_STATUS_NEW,
                orderQty, 0, 0, price, 0, latencyMode ? null : "Order accepted");

        // In latency mode, skip fill simulation to minimize latency
        if (latencyMode || startsWith(symbol, NO_FILL_PREFIX)) {
            return;
        }
        double fillPrice = price > 0 ? price : 100.0;
        if (startsWith(symbol, PARTIAL_FILL_PREFIX) && orderQty >= 2) {
            int firstQty = orderQty / 2;
            sendExecutionReport(session, clOrdId, orderId, symbol, side,
                    FixTags.EXEC_TYPE_PARTIAL_FILL, FixTags.ORD_STATUS_PARTIALLY_FILLED,
                    orderQty, firstQty, orderQty - firstQty, fillPrice, fillPrice, firstQty,
                    "Order partially filled");
            sendExecutionReport(session, clOrdId, orderId, symbol, side,
                    FixTags.EXEC_TYPE_FILL, FixTags.ORD_STATUS_FILLED,
                    orderQty, orderQty, 0, fillPrice, fillPrice, orderQty - firstQty, "Order filled");
        } else if (fillRate >= 1.0 || Math.random() < fillRate) {
            sendExecutionReport(session, clOrdId, orderId, symbol, side,
                    FixTags.EXEC_TYPE_FILL, FixTags.ORD_STATUS_FILLED,
                    orderQty, orderQty, 0, fillPrice, fillPrice, "Order filled");
        }
    }

    private static boolean startsWith(CharSequence value, String prefix) {
        if (value == null || value.length() < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (value.charAt(i) != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private void handleOrderCancel(FixSession session, IncomingFixMessage cancel) {
        cancelRequestsReceived.incrementAndGet();
        String clOrdId = asString(cancel.getCharSequence(FixTags.ClOrdID));
        String origClOrdId = asString(cancel.getCharSequence(41));
        String symbol = asString(cancel.getCharSequence(FixTags.Symbol));
        char side = cancel.getChar(FixTags.Side);
        int orderQty = cancel.getInt(FixTags.OrderQty);

        if (!latencyMode) {
            log.info("Cancel Request: ClOrdID={}, OrigClOrdID={}", clOrdId, origClOrdId);
        }
        if (!latencyMode && !isKnownOrder(session, origClOrdId)) {
            sendCancelReject(session, cancel, clOrdId, origClOrdId, CXL_REJ_RESPONSE_TO_CANCEL);
            return;
        }

        long orderId = orderIdCounter.getAndIncrement();
        sendExecutionReport(session, clOrdId, orderId, symbol, side,
                FixTags.EXEC_TYPE_CANCELED, FixTags.ORD_STATUS_CANCELED,
                orderQty, 0, 0, 0, 0, "Order canceled");
    }

    private void handleOrderReplace(FixSession session, IncomingFixMessage replace) {
        replaceRequestsReceived.incrementAndGet();
        String clOrdId = asString(replace.getCharSequence(FixTags.ClOrdID));
        String origClOrdId = asString(replace.getCharSequence(41));
        String symbol = asString(replace.getCharSequence(FixTags.Symbol));
        char side = replace.getChar(FixTags.Side);
        int orderQty = replace.getInt(FixTags.OrderQty);
        double price = replace.getDouble(FixTags.Price);

        if (!latencyMode) {
            log.info("Replace Request: ClOrdID={}, OrigClOrdID={}, NewQty={}, NewPrice={}",
                    clOrdId, origClOrdId, orderQty, price);
        }
        if (!latencyMode) {
            if (!isKnownOrder(session, origClOrdId)) {
                sendCancelReject(session, replace, clOrdId, origClOrdId, CXL_REJ_RESPONSE_TO_REPLACE);
                return;
            }
            // The replacement is the order from now on: a later cancel names its ClOrdID
            rememberOrder(session, clOrdId);
        }

        long orderId = orderIdCounter.getAndIncrement();
        sendExecutionReport(session, clOrdId, orderId, symbol, side,
                FixTags.EXEC_TYPE_REPLACED, FixTags.ORD_STATUS_REPLACED,
                orderQty, 0, orderQty, price, 0, "Order replaced");
    }

    private void rememberOrder(FixSession session, CharSequence clOrdId) {
        knownOrders.put(orderKey(session, clOrdId), Boolean.TRUE);
    }

    private boolean isKnownOrder(FixSession session, CharSequence clOrdId) {
        return clOrdId != null && knownOrders.containsKey(orderKey(session, clOrdId));
    }

    private static String orderKey(FixSession session, CharSequence clOrdId) {
        return session.getConfig().getSessionId() + '|' + clOrdId;
    }

    /** OrderCancelReject (35=9) for a cancel or replace of an order this acceptor does not know. */
    private void sendCancelReject(FixSession session, IncomingFixMessage request, String clOrdId,
                                  String origClOrdId, char responseTo) {
        if (clOrdId == null || origClOrdId == null) {
            int missing = clOrdId == null ? FixTags.ClOrdID : OrigClOrdID;
            session.rejectMessage(request, missing, FixTags.SESSION_REJECT_REASON_REQUIRED_TAG_MISSING,
                    "Required tag missing: " + missing);
            return;
        }
        try {
            RingBufferOutgoingMessage reject = session.tryClaimMessage(FixTags.MsgTypes.OrderCancelReject);
            if (reject == null) {
                log.error("Ring buffer full - could not send cancel reject for {}", clOrdId);
                return;
            }
            reject.setField(FixTags.OrderID, "NONE");
            reject.setField(FixTags.ClOrdID, clOrdId);
            reject.setField(OrigClOrdID, origClOrdId);
            reject.setField(FixTags.OrdStatus, FixTags.ORD_STATUS_REJECTED);
            reject.setField(CxlRejReason, CXL_REJ_REASON_UNKNOWN_ORDER);
            reject.setField(CxlRejResponseTo, responseTo);
            reject.setField(FixTags.Text, "Unknown order");
            session.commitMessage(reject);
            log.info("Sent OrderCancelReject: ClOrdID={}, OrigClOrdID={}", clOrdId, origClOrdId);
        } catch (Exception e) {
            log.error("Error sending cancel reject", e);
        }
    }

    private void sendExecutionReport(FixSession session, CharSequence clOrdId, long orderId,
                                     CharSequence symbol, char side, char execType, char ordStatus,
                                     double orderQty, double cumQty, double leavesQty,
                                     double price, double avgPx, String text) {
        sendExecutionReport(session, clOrdId, orderId, symbol, side, execType, ordStatus,
                orderQty, cumQty, leavesQty, price, avgPx, cumQty, text);
    }

    /**
     * OrderID is ORD + orderId and ExecID is EXEC + a counter, written without a String.
     * {@code lastQty} is the quantity of this report's fill, 0 for a report that is not a fill.
     */
    private void sendExecutionReport(FixSession session, CharSequence clOrdId, long orderId,
                                     CharSequence symbol, char side, char execType, char ordStatus,
                                     double orderQty, double cumQty, double leavesQty,
                                     double price, double avgPx, double lastQty, String text) {
        try {
            RingBufferOutgoingMessage execReport = session.tryClaimMessage(FixTags.MsgTypes.ExecutionReport);
            if (execReport == null) {
                log.error("Ring buffer full - could not send execution report for order ORD{}", orderId);
                return;
            }

            execReport.setField(FixTags.OrderID, "ORD", orderId);
            execReport.setField(FixTags.ClOrdID, clOrdId);
            execReport.setField(FixTags.ExecID, "EXEC", execIdCounter.getAndIncrement());
            if (session.requiresExecTransType()) {
                execReport.setField(FixTags.ExecTransType, FixTags.EXEC_TRANS_TYPE_NEW);
            }
            execReport.setField(FixTags.ExecType, execType);
            execReport.setField(FixTags.OrdStatus, ordStatus);
            execReport.setField(FixTags.Symbol, symbol);
            execReport.setField(FixTags.Side, side);
            execReport.setField(FixTags.OrderQty, (int) orderQty);
            execReport.setField(FixTags.CumQty, (int) cumQty);
            execReport.setField(FixTags.LeavesQty, (int) leavesQty);
            execReport.setField(FixTags.AvgPx, avgPx, 2);

            if (price > 0) {
                execReport.setField(FixTags.Price, price, 2);
            }

            if (lastQty > 0) {
                execReport.setField(FixTags.LastQty, (int) lastQty);
                execReport.setField(FixTags.LastPx, avgPx, 2);
            }

            if (text != null) {
                execReport.setField(FixTags.Text, text);
            }

            session.commitMessage(execReport);
            executionReportsSent.incrementAndGet();
            if (!latencyMode) {
                log.info("Sent ExecutionReport: OrdID=ORD{}, ExecType={}, OrdStatus={}",
                        orderId, execType, ordStatus);
            }
        } catch (Exception e) {
            log.error("Error sending execution report", e);
        }
    }

    private static String asString(CharSequence cs) {
        return cs != null ? cs.toString() : null;
    }

    // ==================== Statistics Getters ====================

    public long getOrdersReceived() {
        return ordersReceived.get();
    }

    public long getCancelRequestsReceived() {
        return cancelRequestsReceived.get();
    }

    public long getReplaceRequestsReceived() {
        return replaceRequestsReceived.get();
    }

    public long getExecutionReportsSent() {
        return executionReportsSent.get();
    }

    public long getTotalMessagesReceived() {
        return ordersReceived.get() + cancelRequestsReceived.get() + replaceRequestsReceived.get();
    }
}
