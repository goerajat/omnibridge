package com.omnibridge.fix.engine.session;

import com.omnibridge.config.testing.ControllableClockProvider;
import com.omnibridge.fix.engine.config.SessionConfig;
import com.omnibridge.fix.message.MessagePoolConfig;
import com.omnibridge.fix.message.RingBufferOutgoingMessage;
import com.omnibridge.network.TcpChannel;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a session does while messages are missing from the incoming stream, checked against
 * the FIX session rules:
 * <ul>
 *   <li>a ResendRequest that arrives with a MsgSeqNum too high is answered, and a Logout
 *       ends the session, without moving the expected number past the gap;</li>
 *   <li>a ResendRequest that brings no message is sent again after a heartbeat interval,
 *       from the number the session then expects; one that is being answered is not;</li>
 *   <li>the messages dropped behind a gap are delivered once, in order, when resent.</li>
 * </ul>
 * The session under test is CLIENT; the test plays BROKER on the other end of a socket.
 */
class FixSessionGapTest {

    private static final int BEGIN_SEQ_NO = 7;
    private static final int CL_ORD_ID = 11;
    private static final int END_SEQ_NO = 16;
    private static final int MSG_SEQ_NUM = 34;
    private static final int MSG_TYPE = 35;
    private static final int NEW_SEQ_NO = 36;
    private static final int POSS_DUP_FLAG = 43;
    private static final int GAP_FILL_FLAG = 123;

    private static final String RESEND_REQUEST = "2";
    private static final String SEQUENCE_RESET = "4";
    private static final String LOGOUT = "5";
    private static final String ORDER = "D";
    private static final String EXECUTION_REPORT = "8";

    private static final int HEARTBEAT_SECONDS = 30;

    private ServerSocketChannel server;
    private SocketChannel client;
    private SocketChannel peer;
    private TcpChannel channel;
    private FixSession session;
    private ControllableClockProvider clock;
    private final List<String> delivered = new ArrayList<>();
    private final StringBuilder pendingWire = new StringBuilder();

    @BeforeEach
    void start() throws Exception {
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        client = SocketChannel.open();
        client.connect(server.getLocalAddress());
        peer = server.accept();
        client.configureBlocking(false);
        peer.configureBlocking(false);
        channel = new TcpChannel(client, 64 * 1024, 64 * 1024, 1024 * 1024);

        clock = ControllableClockProvider.createUtc(Instant.parse("2026-01-05T10:00:00Z"));
        SessionConfig config = SessionConfig.builder()
                .sessionName("gap-test")
                .senderCompId("CLIENT")
                .targetCompId("BROKER")
                .acceptor()
                .port(1)
                .logMessages(false)
                .heartbeatInterval(HEARTBEAT_SECONDS)
                .clockProvider(clock)
                .maxMessageLength(256)
                .build();
        session = new FixSession(config, null);
        session.setChannel(channel);
        forceLoggedOn(session);
        session.addMessageListener((s, m) -> {
            if (EXECUTION_REPORT.equals(m.getMsgType())) {
                delivered.add(m.getCharSequence(CL_ORD_ID).toString());
            }
        });
    }

    @AfterEach
    void tearDown() throws IOException {
        client.close();
        peer.close();
        server.close();
    }

    // ==================== messages that must not wait for the gap ====================

    /**
     * Both sides have lost messages. BROKER's ResendRequest is numbered ahead of what the
     * session expects; dropped, it would come back only as a gap fill and BROKER would never
     * be answered.
     */
    @Test
    void resendRequestBehindAGapIsAnsweredBeforeTheSessionAsksForItsOwn() throws Exception {
        sendOrder("ORD-1");
        sendOrder("ORD-2");
        readWire();

        receive(3, RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 0);
        });
        List<Msg> sent = readWire();

        assertEquals(List.of("1:4", "3:2"), seqAndType(sent),
                "a gap fill for BROKER's request, then the session's own ResendRequest");
        assertEquals("Y", sent.get(0).get(GAP_FILL_FLAG));
        assertEquals("3", sent.get(0).get(NEW_SEQ_NO));
        assertEquals("1", sent.get(1).get(BEGIN_SEQ_NO));
        assertEquals(1, session.getExpectedIncomingSeqNum(), "the gap is still open");
    }

    @Test
    void logoutBehindAGapEndsTheSessionAndLeavesTheGapOpen() throws Exception {
        receive(3, LOGOUT, m -> { });

        // (the Logout sent back is not checked: nothing here plays the event loop that
        // writes it out before the close)
        assertEquals(SessionState.DISCONNECTED, session.getState(), "BROKER has left");
        assertEquals(1, session.getExpectedIncomingSeqNum(),
                "1 and 2 are still missing: the next logon has to ask for them");
    }

    // ==================== a ResendRequest that is not answered ====================

    @Test
    void unansweredResendRequestIsSentAgainAfterAHeartbeatInterval() throws Exception {
        receive(3, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-3"));
        assertEquals(List.of("1:2"), seqAndType(readWire()), "the first request");

        tick(HEARTBEAT_SECONDS - 1);
        assertEquals(0, resendRequests(readWire()).size(), "before the interval has passed");

        tick(2);
        List<Msg> second = resendRequests(readWire());
        assertEquals(1, second.size(), "after one interval without an answer");
        assertEquals("1", second.get(0).get(BEGIN_SEQ_NO));
        assertEquals("0", second.get(0).get(END_SEQ_NO));

        tick(HEARTBEAT_SECONDS + 1);
        assertEquals(1, resendRequests(readWire()).size(), "and again after the next");
    }

    @Test
    void resendRequestIsNotRepeatedWhileItIsBeingAnswered() throws Exception {
        receive(5, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-5"));
        assertEquals(List.of("1:2"), seqAndType(readWire()));

        for (int seq = 1; seq <= 5; seq++) {
            tick(HEARTBEAT_SECONDS - 5);
            int n = seq;
            receive(seq, EXECUTION_REPORT, m -> {
                m.setField(POSS_DUP_FLAG, "Y");
                m.setField(CL_ORD_ID, "X-" + n);
            });
        }
        tick(3 * HEARTBEAT_SECONDS);

        assertEquals(0, resendRequests(readWire()).size(), "requests after the first");
        assertEquals(6, session.getExpectedIncomingSeqNum());
    }

    @Test
    void answerThatStopsHalfwayIsAskedForAgainFromWhereItStopped() throws Exception {
        receive(5, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-5"));
        readWire();
        receive(1, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-1"));
        receive(2, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-2"));

        // the check runs every second, so it has seen the two arrive
        tick(1);
        assertEquals(0, resendRequests(readWire()).size(), "while the answer is arriving");
        tick(HEARTBEAT_SECONDS + 1);
        List<Msg> again = resendRequests(readWire());

        assertEquals(1, again.size(), "3, 4 and 5 are still missing");
        assertEquals("3", again.get(0).get(BEGIN_SEQ_NO));
    }

    @Test
    void closedGapLeavesNothingToRepeat() throws Exception {
        receive(2, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-2"));
        readWire();
        receive(1, SEQUENCE_RESET, m -> {
            m.setField(POSS_DUP_FLAG, "Y");
            m.setField(GAP_FILL_FLAG, "Y");
            m.setField(NEW_SEQ_NO, 3);
        });

        tick(HEARTBEAT_SECONDS + 1);
        tick(HEARTBEAT_SECONDS + 1);

        assertEquals(0, resendRequests(readWire()).size());
        assertEquals(3, session.getExpectedIncomingSeqNum());
    }

    // ==================== what the application sees ====================

    @Test
    void messagesDroppedBehindAGapAreDeliveredOnceInOrderWhenResent() throws Exception {
        receive(3, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-3"));
        receive(4, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-4"));
        assertEquals(List.of(), delivered, "nothing is delivered ahead of the gap");

        for (int seq = 1; seq <= 4; seq++) {
            int n = seq;
            receive(seq, EXECUTION_REPORT, m -> {
                m.setField(POSS_DUP_FLAG, "Y");
                m.setField(CL_ORD_ID, "X-" + n);
            });
        }
        receive(5, EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X-5"));

        assertEquals(List.of("X-1", "X-2", "X-3", "X-4", "X-5"), delivered);
        assertEquals(1, resendRequests(readWire()).size(), "one request for the one gap");
    }

    // ==================== helpers ====================

    /** Moves the clock on and runs the engine's periodic check, as its scheduler does each second. */
    private void tick(int seconds) throws IOException {
        clock.advanceSeconds(seconds);
        session.checkHeartbeat();
        drainRing();
    }

    private static List<Msg> resendRequests(List<Msg> messages) {
        return messages.stream().filter(m -> RESEND_REQUEST.equals(m.type())).toList();
    }

    @SuppressWarnings("unchecked")
    private static void forceLoggedOn(FixSession session) throws Exception {
        Field f = FixSession.class.getDeclaredField("state");
        f.setAccessible(true);
        ((AtomicReference<SessionState>) f.get(session)).set(SessionState.LOGGED_ON);
    }

    private void sendOrder(String clOrdId) throws IOException {
        RingBufferOutgoingMessage msg = session.tryClaimMessage(ORDER);
        assertNotNull(msg, "ring buffer full while sending " + clOrdId);
        msg.setField(CL_ORD_ID, clOrdId);
        session.commitMessage(msg);
        drainRing();
    }

    /** Hands the session a message from BROKER numbered seqNum. */
    private void receive(int seqNum, String msgType, Consumer<RingBufferOutgoingMessage> fields) throws IOException {
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
        RingBufferOutgoingMessage msg = new RingBufferOutgoingMessage(MessagePoolConfig.builder()
                .maxMessageLength(256).beginString("FIX.4.4").senderCompId("BROKER").targetCompId("CLIENT")
                .build());
        msg.wrap(buffer, 0, 256, seqNum, 0, "FIX.4.4", "BROKER", "CLIENT", msgType);
        fields.accept(msg);
        int length = msg.prepareForSend(System.currentTimeMillis());
        byte[] bytes = new byte[length];
        buffer.getBytes(RingBufferOutgoingMessage.LENGTH_PREFIX_SIZE, bytes);
        session.onDataReceived(channel, new UnsafeBuffer(bytes), 0, bytes.length);
        drainRing();
    }

    private void drainRing() throws IOException {
        for (int i = 0; i < 1000 && client.isOpen() && channel.hasRingBufferMessages(); i++) {
            channel.drainRingBufferToSocket();
        }
    }

    /** Everything the session sends until nothing has arrived for 250 ms. */
    private List<Msg> readWire() throws Exception {
        List<Msg> messages = new ArrayList<>();
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        long lastData = System.nanoTime();
        while (System.nanoTime() - lastData < 250_000_000L) {
            drainRing();
            buf.clear();
            int n = peer.read(buf);
            if (n > 0) {
                pendingWire.append(new String(buf.array(), 0, n, StandardCharsets.US_ASCII));
                lastData = System.nanoTime();
                int end;
                while ((end = pendingWire.indexOf("\u000110=")) >= 0 && pendingWire.length() >= end + 8) {
                    messages.add(new Msg(pendingWire.substring(0, end + 8)));
                    pendingWire.delete(0, end + 8);
                }
            } else if (n < 0) {
                break;
            } else {
                Thread.sleep(2);
            }
        }
        return messages;
    }

    private static List<String> seqAndType(List<Msg> messages) {
        return messages.stream().map(m -> m.seqNum() + ":" + m.type()).toList();
    }

    /** One message off the wire, split into its fields (first occurrence of each tag). */
    private static final class Msg {
        private final Map<Integer, String> fields = new HashMap<>();

        Msg(String raw) {
            for (String field : raw.split("\u0001")) {
                int eq = field.indexOf('=');
                if (eq > 0) {
                    fields.putIfAbsent(Integer.parseInt(field.substring(0, eq)), field.substring(eq + 1));
                }
            }
        }

        String get(int tag) {
            return fields.get(tag);
        }

        int seqNum() {
            return Integer.parseInt(fields.get(MSG_SEQ_NUM));
        }

        String type() {
            return fields.get(MSG_TYPE);
        }
    }
}
