package com.omnibridge.fix.tester.tests;

import com.omnibridge.fix.engine.session.FixSession;
import com.omnibridge.fix.engine.session.MessageListener;
import com.omnibridge.fix.message.FixTags;
import com.omnibridge.fix.message.IncomingFixMessage;
import com.omnibridge.fix.tester.SessionTest;
import com.omnibridge.fix.tester.TestContext;
import com.omnibridge.fix.tester.TestResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Test duplicate logon behavior.
 *
 * <p>A second client opens a TCP connection to the acceptor and sends a Logon with the same
 * CompIDs as a session that is already logged on (with ResetSeqNumFlag=Y). The acceptor must
 * refuse it and leave the session alone:</p>
 * <ol>
 *   <li>no Logon is sent back on the second connection;</li>
 *   <li>the original session stays logged on and still gets a Heartbeat for a TestRequest;</li>
 *   <li>its sequence numbers carry on as they were.</li>
 * </ol>
 * <p>Whether the acceptor closes the second connection is reported in the result; this
 * engine's acceptor does (see FixEngineDuplicateLogonTest and the reference DuplicateLogonTest).</p>
 */
public class DuplicateLogonTest implements SessionTest {

    private static final Logger log = LoggerFactory.getLogger(DuplicateLogonTest.class);

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter FIX_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    @Override
    public String getName() {
        return "DuplicateLogonTest";
    }

    @Override
    public String getDescription() {
        return "Tests that a second logon with the CompIDs of a connected session is refused and the session left intact";
    }

    @Override
    public TestResult execute(TestContext context) {
        long startTime = System.currentTimeMillis();

        try {
            // Step 1: Ensure original session is logged on
            if (!context.isLoggedOn()) {
                context.connect();
                if (!context.waitForLogon()) {
                    return TestResult.failed(getName(),
                            "Could not establish initial logged on state",
                            System.currentTimeMillis() - startTime);
                }
            }

            log.info("Original session is LOGGED_ON, opening duplicate connection");

            String host = context.getSession().getConfig().getHost();
            int port = context.getSession().getConfig().getPort();
            String senderCompId = context.getSession().getConfig().getSenderCompId();
            String targetCompId = context.getSession().getConfig().getTargetCompId();
            int heartbeatInterval = context.getSession().getConfig().getHeartbeatInterval();

            // Let replies to earlier tests' messages finish arriving, so the numbers below
            // move only because of this test
            int settled = context.getExpectedIncomingSeqNum();
            long quietSince = System.currentTimeMillis();
            long settleDeadline = quietSince + 5000;
            while (System.currentTimeMillis() - quietSince < 500 && System.currentTimeMillis() < settleDeadline) {
                context.sleep(50);
                int now = context.getExpectedIncomingSeqNum();
                if (now != settled) {
                    settled = now;
                    quietSince = System.currentTimeMillis();
                }
            }

            int outgoingBefore = context.getOutgoingSeqNum();
            int expectedIncomingBefore = context.getExpectedIncomingSeqNum();

            // Step 2: Open raw socket and send duplicate logon
            boolean closedByAcceptor = false;
            try (Socket rawSocket = new Socket(host, port)) {
                rawSocket.setSoTimeout(5000);

                byte[] logonMsg = buildRawLogon(senderCompId, targetCompId, heartbeatInterval);
                OutputStream out = rawSocket.getOutputStream();
                out.write(logonMsg);
                out.flush();
                log.info("Sent duplicate Logon on raw socket to {}:{}", host, port);

                // Step 3: The acceptor must not answer it with a Logon
                InputStream in = rawSocket.getInputStream();
                byte[] response = new byte[4096];
                StringBuilder received = new StringBuilder();
                try {
                    int bytesRead;
                    while ((bytesRead = in.read(response)) > 0) {
                        received.append(new String(response, 0, bytesRead));
                    }
                    closedByAcceptor = true;
                } catch (java.net.SocketTimeoutException e) {
                    log.info("Duplicate connection still open after 5 s");
                } catch (java.io.IOException e) {
                    closedByAcceptor = true; // reset
                }
                log.info("Duplicate connection: {} bytes received, closed by acceptor: {}",
                        received.length(), closedByAcceptor);

                if (received.indexOf("35=A" + SOH) >= 0) {
                    return TestResult.failed(getName(),
                            "Acceptor answered a duplicate logon with a Logon: a second connection can take over a live session",
                            System.currentTimeMillis() - startTime);
                }
            } // raw socket closed here

            // Step 4: The original session must be untouched: still logged on, and a
            // TestRequest on it still gets its Heartbeat
            if (!context.isLoggedOn()) {
                return TestResult.failed(getName(),
                        "Original session lost its logon after a duplicate logon was attempted",
                        System.currentTimeMillis() - startTime);
            }

            CountDownLatch heartbeatReceived = new CountDownLatch(1);
            AtomicReference<String> sentTestReqId = new AtomicReference<>();
            MessageListener listener = new MessageListener() {
                @Override
                public void onMessage(FixSession session, IncomingFixMessage message) {
                    if (FixTags.MSG_TYPE_HEARTBEAT.equals(message.getMsgType())) {
                        CharSequence id = message.getCharSequence(FixTags.TEST_REQ_ID);
                        if (id != null && id.toString().equals(sentTestReqId.get())) {
                            heartbeatReceived.countDown();
                        }
                    }
                }
            };

            context.getSession().addMessageListener(listener);
            try {
                sentTestReqId.set(context.sendTestRequest());
                log.info("Sent TestRequest (id={}) on original session after duplicate logon", sentTestReqId.get());
                if (!heartbeatReceived.await(5, TimeUnit.SECONDS)) {
                    return TestResult.failed(getName(),
                            "Original session got no Heartbeat for a TestRequest after a duplicate logon was attempted",
                            System.currentTimeMillis() - startTime);
                }
            } finally {
                context.getSession().removeMessageListener(listener);
            }

            // Step 5: Sequence numbers carried on. The duplicate asked for a reset (141=Y):
            // had it been honoured, both numbers would be back near 1. One TestRequest went
            // out; the Heartbeat came in, and a late reply to an earlier test still may.
            context.sleep(200);
            int outgoingAfter = context.getOutgoingSeqNum();
            int expectedIncomingAfter = context.getExpectedIncomingSeqNum();
            if (outgoingAfter != outgoingBefore + 1 || expectedIncomingAfter <= expectedIncomingBefore) {
                return TestResult.failed(getName(),
                        String.format("Sequence numbers disturbed by the duplicate logon: outgoing %d->%d "
                                        + "(should advance by one), expected incoming %d->%d (should advance)",
                                outgoingBefore, outgoingAfter, expectedIncomingBefore, expectedIncomingAfter),
                        System.currentTimeMillis() - startTime);
            }

            return TestResult.passed(getName(),
                    "Duplicate logon refused (" + (closedByAcceptor ? "connection closed by acceptor"
                            : "connection left open, no answer") + "), original session intact",
                    System.currentTimeMillis() - startTime);

        } catch (Exception e) {
            return TestResult.error(getName(),
                    "Exception during test: " + e.getMessage(),
                    System.currentTimeMillis() - startTime, e);
        }
    }

    /**
     * Build a raw FIX Logon message as bytes.
     * Format: 8=FIX.4.4|9=<len>|35=A|34=1|49=<sender>|56=<target>|52=<time>|98=0|108=<hb>|141=Y|10=<checksum>|
     */
    private byte[] buildRawLogon(String senderCompId, String targetCompId, int heartbeatInterval) {
        String sendingTime = FIX_TIME_FORMAT.format(Instant.now());

        // Build body (everything between BeginString+BodyLength and Checksum)
        StringBuilder body = new StringBuilder();
        body.append("35=A").append(SOH);
        body.append("34=1").append(SOH);
        body.append("49=").append(senderCompId).append(SOH);
        body.append("56=").append(targetCompId).append(SOH);
        body.append("52=").append(sendingTime).append(SOH);
        body.append("98=0").append(SOH);
        body.append("108=").append(heartbeatInterval).append(SOH);
        body.append("141=Y").append(SOH);

        String bodyStr = body.toString();
        int bodyLength = bodyStr.length();

        // Build header
        StringBuilder header = new StringBuilder();
        header.append("8=FIX.4.4").append(SOH);
        header.append("9=").append(bodyLength).append(SOH);

        // Full message without checksum
        String msgWithoutChecksum = header.toString() + bodyStr;

        // Calculate checksum (sum of all bytes mod 256)
        int checksum = 0;
        for (int i = 0; i < msgWithoutChecksum.length(); i++) {
            checksum += msgWithoutChecksum.charAt(i);
        }
        checksum = checksum % 256;

        // Append checksum
        String fullMessage = msgWithoutChecksum + "10=" + String.format("%03d", checksum) + SOH;

        return fullMessage.getBytes();
    }
}
