package com.omnibridge.fix.engine;

import com.omnibridge.fix.engine.config.EngineConfig;
import com.omnibridge.fix.engine.config.SessionConfig;
import com.omnibridge.fix.engine.session.FixSession;
import com.omnibridge.fix.engine.session.SessionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An initiator that was asked to connect is kept connected: the engine reconnects it after a
 * drop or a failed connect, no sooner than reconnect-interval after it went down and at most
 * max-reconnect-attempts times in a row (counted again from each logon). A session that was
 * disconnected or logged out on purpose stays down until a connect is asked for again.
 *
 * <p>The counterparty is a plain server socket that answers Logon with Logon.</p>
 */
class FixEngineReconnectTest {

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private FixEngine engine;
    private FixSession session;
    private Counterparty counterparty;
    private final List<Long> connectAttempts = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        if (engine != null) {
            engine.stop();
        }
        if (counterparty != null) {
            counterparty.close();
        }
    }

    // ==================== reconnecting ====================

    @Test
    void reconnectsAfterTheCounterpartyDropsTheConnection() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, -1);
        engine.connect(session.getConfig().getSessionId());
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        counterparty.dropConnections();

        await(() -> counterparty.connections() == 2 && session.getState() == SessionState.LOGGED_ON, 8_000,
                "a second connection and logon without anyone asking for it");
        assertEquals(0, session.getReconnectAttempts(), "attempt count after the logon");
    }

    @Test
    void reconnectsAfterTheCounterpartyLogsOut() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, -1);
        engine.connect(session.getConfig().getSessionId());
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        counterparty.logoutAndClose();

        await(() -> counterparty.connections() == 2 && session.getState() == SessionState.LOGGED_ON, 8_000,
                "a reconnect after the counterparty's Logout");
    }

    @Test
    void waitsTheReconnectIntervalAfterAFailedConnect() throws Exception {
        start(deadPort(), 2, -1);
        engine.connect(session.getConfig().getSessionId());

        await(() -> connectAttempts.size() >= 3, 30_000, "three connect attempts at a port nobody listens on");

        for (int i = 1; i < 3; i++) {
            long gap = connectAttempts.get(i) - connectAttempts.get(i - 1);
            assertTrue(gap >= 1_900, "attempt " + (i + 1) + " came " + gap + " ms after attempt " + i
                    + " with a 2 s reconnect interval: " + connectAttempts);
        }
    }

    @Test
    void stopsAfterMaxReconnectAttempts() throws Exception {
        start(deadPort(), 1, 2);
        engine.connect(session.getConfig().getSessionId());

        await(() -> connectAttempts.size() == 3 && session.getState() == SessionState.DISCONNECTED, 30_000,
                "the first connect and two reconnects to fail");
        Thread.sleep(4_000);

        assertEquals(3, connectAttempts.size(), "connect attempts with max-reconnect-attempts 2");
        assertEquals(2, session.getReconnectAttempts());
        assertEquals(SessionState.DISCONNECTED, session.getState());
        assertTrue(session.isReconnectWanted(), "the session is still meant to be connected");

        // asking again starts a fresh count
        engine.connect(session.getConfig().getSessionId());
        await(() -> connectAttempts.size() == 6 && session.getState() == SessionState.DISCONNECTED, 30_000,
                "another first connect and two reconnects");
    }

    @Test
    void attemptCountStartsAgainAfterALogon() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, 1);
        engine.connect(session.getConfig().getSessionId());
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        // with a limit of one, each drop is followed by its one reconnect, however many drops
        for (int connections = 2; connections <= 4; connections++) {
            int expected = connections;
            counterparty.dropConnections();
            await(() -> counterparty.connections() == expected && session.getState() == SessionState.LOGGED_ON,
                    8_000, "connection " + expected + " after a drop");
        }
    }

    @Test
    void zeroMaxReconnectAttemptsMeansNoReconnect() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, 0);
        engine.connect(session.getConfig().getSessionId());
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        counterparty.dropConnections();
        await(() -> session.getState() == SessionState.DISCONNECTED, 5_000, "the drop to be seen");
        Thread.sleep(3_500);

        assertEquals(1, counterparty.connections());
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    // ==================== staying down ====================

    @Test
    void staysDownAfterADisconnectUntilAskedToConnect() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, -1);
        String sessionId = session.getConfig().getSessionId();
        engine.connect(sessionId);
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        engine.disconnect(sessionId);
        Thread.sleep(3_500);

        assertEquals(1, counterparty.connections(), "connections after a disconnect on purpose");
        assertEquals(SessionState.DISCONNECTED, session.getState());
        assertFalse(session.isReconnectWanted());

        engine.connect(sessionId);
        await(() -> counterparty.connections() == 2 && session.getState() == SessionState.LOGGED_ON, 5_000,
                "a logon when asked again");
        counterparty.dropConnections();
        await(() -> counterparty.connections() == 3, 8_000, "reconnection to be in force again");
    }

    @Test
    void staysDownAfterALogout() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, -1);
        engine.connect(session.getConfig().getSessionId());
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        session.logout("done for the day");
        await(() -> session.getState() == SessionState.DISCONNECTED, 5_000, "the Logout exchange to finish");
        Thread.sleep(3_500);

        assertEquals(1, counterparty.connections(), "connections after a logout on purpose");
        assertEquals(SessionState.DISCONNECTED, session.getState());
    }

    @Test
    void connectOnAConnectedSessionDoesNothing() throws Exception {
        counterparty = new Counterparty();
        start(counterparty.port(), 1, -1);
        String sessionId = session.getConfig().getSessionId();
        engine.connect(sessionId);
        await(() -> session.getState() == SessionState.LOGGED_ON, 5_000, "first logon");

        engine.connect(sessionId);
        engine.connect(sessionId);
        Thread.sleep(1_500);

        assertEquals(1, counterparty.connections());
        assertEquals(SessionState.LOGGED_ON, session.getState());
    }

    // ==================== helpers ====================

    private void start(int port, int reconnectIntervalSeconds, int maxReconnectAttempts) throws Exception {
        SessionConfig config = SessionConfig.builder()
                .sessionName("reconnect-test")
                .senderCompId("CLIENT")
                .targetCompId("EXCHANGE")
                .host("127.0.0.1")
                .port(port)
                .initiator()
                .heartbeatInterval(30)
                .resetOnLogon(true)
                .reconnectInterval(reconnectIntervalSeconds)
                .maxReconnectAttempts(maxReconnectAttempts)
                .logMessages(false)
                .build();
        engine = new FixEngine(EngineConfig.builder().addSession(config).build());
        session = engine.createSession(config);
        session.addStateListener((s, oldState, newState) -> {
            if (newState == SessionState.CONNECTING) {
                connectAttempts.add(System.currentTimeMillis());
            }
        });
        engine.start();
    }

    /** A loopback port with no listener. */
    private static int deadPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort();
        }
    }

    private static void await(BooleanSupplier condition, long timeoutMs, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "Timed out after " + timeoutMs + " ms waiting for: " + what);
            Thread.sleep(20);
        }
    }

    /** Accepts connections, answers Logon with Logon and Logout with Logout, and can drop them. */
    private static final class Counterparty {
        private final ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        Counterparty() throws IOException {
            Thread acceptor = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket socket = server.accept();
                        sockets.add(socket);
                        Thread reader = new Thread(() -> serve(socket), "counterparty-connection");
                        reader.setDaemon(true);
                        reader.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            }, "counterparty-accept");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        /** Connections accepted so far. */
        int connections() {
            return sockets.size();
        }

        void dropConnections() throws IOException {
            for (Socket socket : sockets) {
                socket.close();
            }
        }

        /** Send a Logout on the open connection and close it, as a counterparty ending the session. */
        void logoutAndClose() throws IOException {
            for (Socket socket : sockets) {
                if (!socket.isClosed()) {
                    send(socket, message("5", 2, "58=closing"));
                    socket.close();
                }
            }
        }

        void close() throws IOException {
            closed = true;
            server.close();
            dropConnections();
        }

        private void serve(Socket socket) {
            byte[] buf = new byte[4096];
            try {
                InputStream in = socket.getInputStream();
                int n;
                while ((n = in.read(buf)) > 0) {
                    String received = new String(buf, 0, n, StandardCharsets.US_ASCII);
                    if (received.contains("35=A" + SOH)) {
                        send(socket, message("A", 1, "98=0" + SOH + "108=30" + SOH + "141=Y"));
                    }
                    if (received.contains("35=5" + SOH)) {
                        send(socket, message("5", 2, "58=bye"));
                        socket.close();
                        return;
                    }
                }
            } catch (IOException e) {
                // dropped
            }
        }

        private static void send(Socket socket, String message) throws IOException {
            socket.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
        }

        private static String message(String msgType, int seqNum, String fields) {
            String body = "35=" + msgType + SOH + "34=" + seqNum + SOH + "49=EXCHANGE" + SOH + "56=CLIENT" + SOH
                    + "52=" + SENDING_TIME.format(Instant.now()) + SOH + fields + SOH;
            String head = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
            int sum = 0;
            for (byte b : (head + body).getBytes(StandardCharsets.US_ASCII)) {
                sum += b;
            }
            return head + body + "10=" + String.format("%03d", sum & 0xFF) + SOH;
        }
    }
}
