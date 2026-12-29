package com.omnibridge.fix.engine;

import com.omnibridge.fix.engine.config.EngineConfig;
import com.omnibridge.fix.engine.config.SessionConfig;
import com.omnibridge.fix.engine.session.FixSession;
import com.omnibridge.fix.engine.session.SessionState;
import com.omnibridge.network.TcpChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An acceptor session that already has a connection refuses a second logon for the same
 * CompIDs: the new connection is closed without an answer and the connection the session has
 * is left exactly as it was (still logged on, same sequence numbers). The session takes a
 * logon again once that connection has gone.
 */
class FixEngineDuplicateLogonTest {

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private FixEngine engine;
    private FixSession session;
    private FixSession otherSession;
    private int port;
    private final List<Socket> sockets = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        SessionConfig client = acceptorSession("CLIENT");
        SessionConfig other = acceptorSession("OTHER");
        engine = new FixEngine(EngineConfig.builder().addSession(client).addSession(other).build());
        session = engine.createSession(client);
        otherSession = engine.createSession(other);
        engine.start();
    }

    private SessionConfig acceptorSession(String theirCompId) {
        return SessionConfig.builder()
                .sessionName("dup-" + theirCompId)
                .senderCompId("EXCHANGE")
                .targetCompId(theirCompId)
                .acceptor()
                .port(port)
                .heartbeatInterval(30)
                .logMessages(false)
                .build();
    }

    @AfterEach
    void tearDown() throws IOException {
        for (Socket socket : sockets) {
            socket.close();
        }
        engine.stop();
    }

    @Test
    void secondLogonForAConnectedSessionIsDisconnectedWithoutAnAnswer() throws Exception {
        assertFalse(session.hasActiveConnection(), "before anyone connects");
        Socket original = connect();
        logon(original, "CLIENT");
        assertTrue(session.hasActiveConnection(), "while logged on");
        TcpChannel channelBefore = session.getChannel();

        Socket duplicate = connect();
        send(duplicate, logonMessage("CLIENT", 1));

        assertEquals("", readUntilClosed(duplicate), "bytes sent to the refused connection");
        assertEquals(1, session.getDuplicateLogonsRefused());
        assertEquals(SessionState.LOGGED_ON, session.getState(), "the session the original connection holds");
        assertSame(channelBefore, session.getChannel(), "the session's channel");
    }

    @Test
    void originalConnectionKeepsWorkingWithItsSequenceNumbers() throws Exception {
        Socket original = connect();
        logon(original, "CLIENT");
        // the acceptor's Logon is on the wire before it has finished handling ours
        await(() -> session.getExpectedIncomingSeqNum() == 2, "the original Logon to be counted");
        int outgoingBefore = session.getOutgoingSeqNum();
        int expectedIncomingBefore = session.getExpectedIncomingSeqNum();

        // The duplicate asks for a sequence reset as well (141=Y); it must change nothing
        Socket duplicate = connect();
        send(duplicate, logonMessage("CLIENT", 1));
        readUntilClosed(duplicate);

        assertEquals(outgoingBefore, session.getOutgoingSeqNum(), "outgoing number after the refused logon");
        assertEquals(expectedIncomingBefore, session.getExpectedIncomingSeqNum(),
                "expected incoming number after the refused logon");

        send(original, message("1", "CLIENT", 2, "112=STILL-HERE"));
        String answer = readUntil(original, "112=STILL-HERE");
        assertTrue(answer.contains("35=0" + SOH), "Heartbeat in answer to the TestRequest: " + printable(answer));
        assertTrue(answer.contains("34=" ) && seqNumOf(answer) == outgoingBefore,
                "the Heartbeat carries the next number of the original connection: " + printable(answer));
    }

    @Test
    void sessionTakesALogonAgainOnceTheOriginalConnectionHasGone() throws Exception {
        Socket original = connect();
        logon(original, "CLIENT");
        Socket duplicate = connect();
        send(duplicate, logonMessage("CLIENT", 1));
        readUntilClosed(duplicate);

        original.close();
        await(() -> session.getState() == SessionState.DISCONNECTED, "session disconnected after its connection closed");
        assertFalse(session.hasActiveConnection(), "after the original connection closed");

        Socket next = connect();
        logon(next, "CLIENT");
        await(() -> session.getState() == SessionState.LOGGED_ON, "session logged on again");
        assertEquals(1, session.getDuplicateLogonsRefused(), "only the duplicate was refused");
    }

    @Test
    void anotherSessionOnTheSamePortIsNotADuplicate() throws Exception {
        Socket client = connect();
        logon(client, "CLIENT");

        Socket other = connect();
        logon(other, "OTHER");

        await(() -> otherSession.getState() == SessionState.LOGGED_ON, "the other session logged on");
        assertEquals(SessionState.LOGGED_ON, session.getState());
        assertEquals(0, session.getDuplicateLogonsRefused());
        assertEquals(0, otherSession.getDuplicateLogonsRefused());
    }

    @Test
    void refusedConnectionClosingDoesNotDisconnectTheSession() throws Exception {
        Socket original = connect();
        logon(original, "CLIENT");

        for (int i = 0; i < 3; i++) {
            Socket duplicate = connect();
            send(duplicate, logonMessage("CLIENT", 1));
            readUntilClosed(duplicate);
            duplicate.close();
        }
        Thread.sleep(200);

        assertEquals(3, session.getDuplicateLogonsRefused());
        assertEquals(SessionState.LOGGED_ON, session.getState());
        send(original, message("1", "CLIENT", 2, "112=AFTER-THREE"));
        assertTrue(readUntil(original, "112=AFTER-THREE").contains("35=0" + SOH));
    }

    // ==================== helpers ====================

    private Socket connect() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(5_000);
        sockets.add(socket);
        return socket;
    }

    /** Send a Logon and wait for the acceptor's. */
    private void logon(Socket socket, String compId) throws IOException {
        send(socket, logonMessage(compId, 1));
        String answer = readUntil(socket, "35=A" + SOH);
        assertTrue(answer.contains("35=A" + SOH), "Logon from the acceptor for " + compId + ": " + printable(answer));
    }

    private static String logonMessage(String compId, int seqNum) {
        return message("A", compId, seqNum, "98=0" + SOH + "108=30" + SOH + "141=Y");
    }

    private static String message(String msgType, String compId, int seqNum, String fields) {
        String body = "35=" + msgType + SOH + "34=" + seqNum + SOH + "49=" + compId + SOH + "56=EXCHANGE" + SOH
                + "52=" + SENDING_TIME.format(Instant.now()) + SOH + fields + SOH;
        String head = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
        int sum = 0;
        for (byte b : (head + body).getBytes(StandardCharsets.US_ASCII)) {
            sum += b;
        }
        return head + body + "10=" + String.format("%03d", sum & 0xFF) + SOH;
    }

    private static void send(Socket socket, String message) throws IOException {
        socket.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    /** What arrives until the text has been seen and its message is complete. */
    private static String readUntil(Socket socket, String text) throws IOException {
        StringBuilder received = new StringBuilder();
        InputStream in = socket.getInputStream();
        byte[] buf = new byte[4096];
        while (true) {
            int at = received.indexOf(text);
            if (at >= 0 && received.indexOf(SOH + "10=", at) >= 0) {
                return received.toString();
            }
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException e) {
                fail("Did not receive " + printable(text) + " within 5 s; received: " + printable(received.toString()));
                return null;
            }
            if (n < 0) {
                fail("Connection closed before " + printable(text) + "; received: " + printable(received.toString()));
            }
            received.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
        }
    }

    /** Everything the acceptor sends before it closes the connection, which it must do within 5 s. */
    private static String readUntilClosed(Socket socket) throws IOException {
        StringBuilder received = new StringBuilder();
        InputStream in = socket.getInputStream();
        byte[] buf = new byte[4096];
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException e) {
                fail("The connection was still open after 5 s; received: " + printable(received.toString()));
                return null;
            } catch (IOException reset) {
                // closed by the acceptor with a reset
                return received.toString();
            }
            if (n < 0) {
                return received.toString();
            }
            received.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
        }
    }

    /** MsgSeqNum of the last message in the text. */
    private static int seqNumOf(String messages) {
        int at = messages.lastIndexOf(SOH + "34=") + 4;
        return Integer.parseInt(messages.substring(at, messages.indexOf(SOH, at)));
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "Timed out waiting for: " + what);
            Thread.sleep(20);
        }
    }

    private static String printable(String fix) {
        return fix.replace(SOH, '|');
    }
}
