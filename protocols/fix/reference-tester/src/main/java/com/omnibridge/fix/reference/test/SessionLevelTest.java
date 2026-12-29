package com.omnibridge.fix.reference.test;

import com.omnibridge.fix.reference.initiator.InitiatorConfig;
import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MsgSeqNum;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrigSendingTime;
import quickfix.field.PossDupFlag;
import quickfix.field.Side;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Base for tests of session-level behaviour: sequence recovery, administrative messages,
 * disconnects. Turns an AssertionError into a failed result and any other exception into an
 * error, and gives tests that disturb the session one of their own.
 *
 * <p>The suite's shared session must stay usable for the tests after this one, so a test that
 * changes sequence numbers, disconnects or logs out runs on a second session whose
 * SenderCompID is the shared one with {@value #ISOLATED_SUFFIX} appended (CLIENT becomes
 * CLIENTR). The acceptor under test must have that session configured.</p>
 */
public abstract class SessionLevelTest implements ReferenceTest {

    public static final String ISOLATED_SUFFIX = "R";

    /** Thrown by a test that does not apply to the session it was given. */
    protected static final class Skip extends RuntimeException {
        public Skip(String reason) {
            super(reason);
        }
    }

    /** The test on its own session. */
    protected interface IsolatedBody {
        String run(ReferenceInitiator isolated) throws Exception;
    }

    @Override
    public final TestResult run(ReferenceInitiator initiator, TestContext context) {
        Instant startTime = Instant.now();
        try {
            context.assertTrue(initiator.isLoggedOn(), "Should be logged on");
            String message = execute(initiator, context);
            return TestResult.builder(getName()).passed(message).startTime(startTime).build();
        } catch (Skip e) {
            return TestResult.builder(getName()).skipped(e.getMessage()).startTime(startTime).build();
        } catch (AssertionError e) {
            return TestResult.builder(getName()).failed(e.getMessage()).startTime(startTime).build();
        } catch (Exception e) {
            return TestResult.builder(getName()).error("Exception: " + e, e).startTime(startTime).build();
        }
    }

    /**
     * @return the message of a passed result
     * @throws AssertionError if the engine did not behave as required
     */
    protected abstract String execute(ReferenceInitiator shared, TestContext context) throws Exception;

    /** Configuration of the test's own session, before the test adjusts it. */
    protected static InitiatorConfig.Builder isolatedConfig(ReferenceInitiator shared) {
        InitiatorConfig config = shared.getConfig();
        return InitiatorConfig.builder()
                .host(config.getHost())
                .port(config.getPort())
                .senderCompId(config.getSenderCompId() + ISOLATED_SUFFIX)
                .targetCompId(config.getTargetCompId())
                .beginString(config.getBeginString())
                .defaultApplVerID(config.getDefaultApplVerID())
                .reconnectInterval(2);
    }

    /** Log on a session of the test's own, run the body on it and stop it again. */
    protected static String onIsolatedSession(ReferenceInitiator shared, TestContext context,
                                              Consumer<InitiatorConfig.Builder> adjust, IsolatedBody body)
            throws Exception {
        InitiatorConfig.Builder builder = isolatedConfig(shared);
        adjust.accept(builder);
        InitiatorConfig config = builder.build();
        ReferenceInitiator isolated = new ReferenceInitiator(config);
        if (!config.isResetOnLogon()) {
            // Still start from 1 on both sides, whatever an earlier run left at the acceptor
            isolated.resetOnNextLogon();
        }
        try {
            isolated.start();
            context.assertTrue(isolated.waitForLogon(10_000), "Logon as " + config.getSenderCompId()
                    + " (the acceptor needs a session for it next to " + shared.getConfig().getSenderCompId() + ")");
            return body.run(isolated);
        } finally {
            isolated.stop();
            // let the acceptor see the disconnect before the next test logs the same session on
            Thread.sleep(500);
        }
    }

    // ==================== helpers ====================

    /**
     * Send limit orders and return every ExecutionReport they produce, once none has arrived
     * for a second.
     */
    protected static List<Message> sendOrders(ReferenceInitiator initiator, TestContext context, int count)
            throws Exception {
        int before = executionReports(initiator.getAppReceived()).size();
        for (int i = 0; i < count; i++) {
            context.assertNotNull(initiator.sendNewOrderSingle("AAPL", Side.BUY, 100, OrdType.LIMIT, 150.00),
                    "order " + (i + 1) + " of " + count + " was not sent");
        }
        int seen = -1;
        long quietSince = System.currentTimeMillis();
        long deadline = quietSince + 60_000;
        while (System.currentTimeMillis() < deadline) {
            int now = executionReports(initiator.getAppReceived()).size();
            if (now != seen) {
                seen = now;
                quietSince = System.currentTimeMillis();
            } else if (now - before >= count && System.currentTimeMillis() - quietSince >= 1_000) {
                break;
            }
            Thread.sleep(50);
        }
        List<Message> all = executionReports(initiator.getAppReceived());
        List<Message> reports = new ArrayList<>(all.subList(before, all.size()));
        context.assertTrue(reports.size() >= count,
                "Expected at least one ExecutionReport per order: " + count + " orders, " + reports.size() + " reports");
        return reports;
    }

    /**
     * Make QuickFIX/J ask the engine to resend everything from a number it has already
     * received, and wait until QuickFIX/J has caught up again. Captured messages are cleared
     * first, so afterwards they are the engine's answer.
     */
    protected static void requestResendFrom(ReferenceInitiator initiator, TestContext context, int fromSeqNum,
                                            long timeoutMs) throws Exception {
        int targetBefore = initiator.getExpectedTargetNum();
        initiator.clearCaptured();
        initiator.setNextTargetSeqNum(fromSeqNum);
        // The Heartbeat that answers this carries a number above the one now expected
        initiator.sendTestRequest();
        boolean caughtUp = context.waitForCondition(() -> initiator.getExpectedTargetNum() > targetBefore, timeoutMs);
        context.assertTrue(caughtUp, "QuickFIX/J did not catch up after asking for a resend from " + fromSeqNum
                + ": it expects " + initiator.getExpectedTargetNum() + ", the engine had sent up to " + (targetBefore - 1)
                + "; ResendRequests sent " + ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.RESEND_REQUEST).size()
                + ", resent messages received " + possDup(initiator.getAppReceived()).size()
                + ", SequenceResets received "
                + ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.SEQUENCE_RESET).size()
                + ", Rejects sent " + ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.REJECT).size()
                + ", logged on " + initiator.isSessionLoggedOn());
        Thread.sleep(300);
    }

    /**
     * The engine's answer, as QuickFIX/J saw it, resent exactly these ExecutionReports, each
     * once, in order, marked PossDup with OrigSendingTime, and QuickFIX/J objected to nothing.
     */
    protected static void assertResent(ReferenceInitiator initiator, TestContext context, List<Message> originals)
            throws FieldNotFound {
        List<Message> resent = possDup(executionReports(initiator.getAppReceived()));
        context.assertEquals(brief(seqNums(originals)), brief(seqNums(resent)), "MsgSeqNum of the resent ExecutionReports");
        context.assertEquals(seqNums(originals), seqNums(resent), "MsgSeqNum of the resent ExecutionReports");
        context.assertEquals(clOrdIds(originals), clOrdIds(resent), "ClOrdID of the resent ExecutionReports");
        for (Message message : resent) {
            context.assertTrue(message.getHeader().isSetField(OrigSendingTime.FIELD),
                    "OrigSendingTime on resent message " + seqNum(message));
        }
        List<Message> rejects = ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.REJECT);
        context.assertTrue(rejects.isEmpty(), "QuickFIX/J rejected part of the answer: " + rejects);
        context.assertTrue(!ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.RESEND_REQUEST).isEmpty(),
                "QuickFIX/J sent no ResendRequest, so nothing was tested");
        context.assertTrue(initiator.isSessionLoggedOn(), "Session should still be logged on");
    }

    protected static List<Message> executionReports(List<Message> messages) {
        return ReferenceInitiator.ofType(messages, MsgType.EXECUTION_REPORT);
    }

    /** Messages the counterparty marked as resent. */
    protected static List<Message> possDup(List<Message> messages) {
        List<Message> resent = new ArrayList<>();
        for (Message message : messages) {
            if (message.getHeader().isSetField(PossDupFlag.FIELD)) {
                try {
                    if (message.getHeader().getBoolean(PossDupFlag.FIELD)) {
                        resent.add(message);
                    }
                } catch (FieldNotFound e) {
                    // checked above
                }
            }
        }
        return resent;
    }

    protected static int seqNum(Message message) throws FieldNotFound {
        return message.getHeader().getInt(MsgSeqNum.FIELD);
    }

    protected static List<Integer> seqNums(List<Message> messages) throws FieldNotFound {
        List<Integer> seqNums = new ArrayList<>();
        for (Message message : messages) {
            seqNums.add(seqNum(message));
        }
        return seqNums;
    }

    protected static List<String> clOrdIds(List<Message> messages) throws FieldNotFound {
        List<String> ids = new ArrayList<>();
        for (Message message : messages) {
            ids.add(message.getString(ClOrdID.FIELD));
        }
        return ids;
    }

    /** At most the first and last few of a long list, for a failure message. */
    protected static String brief(List<?> list) {
        if (list.size() <= 12) {
            return list.toString();
        }
        return list.subList(0, 5) + " ... " + list.subList(list.size() - 5, list.size()) + " (" + list.size() + ")";
    }
}
