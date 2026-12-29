package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.InitiatorConfig;
import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * While QuickFIX/J is logged on, a second connection sends a Logon with the same CompIDs
 * (and ResetSeqNumFlag=Y). The engine must close that connection without an answer and leave
 * QuickFIX/J's session as it was: logged on, same sequence numbers, still answering.
 *
 * <p>QuickFIX/J cannot hold two sessions with one SessionID in a process, so the second
 * connection is a plain socket.</p>
 */
public class DuplicateLogonTest extends SessionLevelTest {

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    @Override
    public String getName() {
        return "DuplicateLogonTest";
    }

    @Override
    public String getDescription() {
        return "Engine closes a second connection that logs on as a connected session and leaves the session intact";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            sendOrders(initiator, context, 2);
            int senderBefore = initiator.getExpectedSenderNum();
            int targetBefore = initiator.getExpectedTargetNum();
            InitiatorConfig config = initiator.getConfig();

            String received;
            boolean closed;
            try (Socket duplicate = new Socket(config.getHost(), config.getPort())) {
                duplicate.setSoTimeout(5_000);
                duplicate.getOutputStream().write(logon(config).getBytes(StandardCharsets.US_ASCII));
                duplicate.getOutputStream().flush();

                StringBuilder answer = new StringBuilder();
                closed = readUntilClosed(duplicate, answer);
                received = answer.toString();
            }

            context.assertFalse(received.contains("35=A" + SOH),
                    "The engine answered the duplicate logon with a Logon: " + received.replace(SOH, '|'));
            context.assertTrue(closed, "The engine left the duplicate connection open for 5 s");
            context.assertEquals("", received.replace(SOH, '|'), "Bytes sent to the refused connection");

            context.assertTrue(initiator.isSessionLoggedOn(), "QuickFIX/J's session should still be logged on");
            initiator.clearCaptured();
            String testReqId = initiator.sendTestRequest();
            context.assertTrue(context.waitForCondition(() -> TestRequestEchoTest.hasEcho(initiator, testReqId), 5_000),
                    "QuickFIX/J's session got no Heartbeat for a TestRequest after the duplicate logon");
            context.assertEquals(senderBefore + 1, initiator.getExpectedSenderNum(),
                    "QuickFIX/J's next outgoing number (one TestRequest later)");
            context.assertEquals(targetBefore + 1, initiator.getExpectedTargetNum(),
                    "Number QuickFIX/J expects next (one Heartbeat later)");

            // and the session still does its job
            sendOrders(initiator, context, 1);
            return "Duplicate logon closed without an answer; session intact at " + senderBefore + " / " + targetBefore;
        });
    }

    /** @return true if the engine closed the connection within the socket timeout */
    private static boolean readUntilClosed(Socket socket, StringBuilder received) {
        byte[] buf = new byte[4096];
        try {
            InputStream in = socket.getInputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                received.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
            }
            return true;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException reset) {
            return true;
        }
    }

    private static String logon(InitiatorConfig config) {
        StringBuilder body = new StringBuilder();
        body.append("35=A").append(SOH).append("34=1").append(SOH)
                .append("49=").append(config.getSenderCompId()).append(SOH)
                .append("56=").append(config.getTargetCompId()).append(SOH)
                .append("52=").append(SENDING_TIME.format(Instant.now())).append(SOH)
                .append("98=0").append(SOH).append("108=30").append(SOH).append("141=Y").append(SOH);
        if (config.usesFixt()) {
            body.append("1137=").append(config.getDefaultApplVerID() != null ? config.getDefaultApplVerID() : "7")
                    .append(SOH);
        }
        String head = "8=" + config.getBeginString() + SOH + "9=" + body.length() + SOH;
        int sum = 0;
        for (byte b : (head + body).getBytes(StandardCharsets.US_ASCII)) {
            sum += b;
        }
        return head + body + "10=" + String.format("%03d", sum & 0xFF) + SOH;
    }
}
