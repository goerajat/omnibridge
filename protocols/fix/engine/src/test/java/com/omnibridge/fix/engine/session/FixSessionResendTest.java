package com.omnibridge.fix.engine.session;

import com.omnibridge.config.ComponentState;
import com.omnibridge.fix.engine.config.SessionConfig;
import com.omnibridge.fix.message.MessagePoolConfig;
import com.omnibridge.fix.message.RingBufferOutgoingMessage;
import com.omnibridge.network.TcpChannel;
import com.omnibridge.persistence.LogCallback;
import com.omnibridge.persistence.LogEntry;
import com.omnibridge.persistence.LogReader;
import com.omnibridge.persistence.LogStore;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How a session answers a ResendRequest, and how it asks for one, checked against the FIX
 * session rules:
 * <ul>
 *   <li>the answer goes out in MsgSeqNum order: application messages resent with
 *       PossDupFlag=Y and OrigSendingTime, each run of administrative messages replaced by a
 *       SequenceReset-GapFill numbered as the first message of the run, whose NewSeqNo is the
 *       number of the next message the receiver is to expect;</li>
 *   <li>answering does not change what a later answer or a restart sees in the journal;</li>
 *   <li>one gap leads to one ResendRequest.</li>
 * </ul>
 * The session under test is CLIENT; the test plays BROKER on the other end of a socket.
 */
class FixSessionResendTest {

    private static final int BEGIN_SEQ_NO = 7;
    private static final int CL_ORD_ID = 11;
    private static final int END_SEQ_NO = 16;
    private static final int MSG_SEQ_NUM = 34;
    private static final int MSG_TYPE = 35;
    private static final int NEW_SEQ_NO = 36;
    private static final int POSS_DUP_FLAG = 43;
    private static final int TEST_REQ_ID = 112;
    private static final int ORIG_SENDING_TIME = 122;
    private static final int GAP_FILL_FLAG = 123;

    private static final String HEARTBEAT = "0";
    private static final String TEST_REQUEST = "1";
    private static final String RESEND_REQUEST = "2";
    private static final String SEQUENCE_RESET = "4";
    private static final String ORDER = "D";
    private static final String EXECUTION_REPORT = "8";

    private ServerSocketChannel server;
    private SocketChannel client;
    private SocketChannel peer;
    private TcpChannel channel;
    private FixSession session;
    private SessionConfig config;
    private RecordingLogStore store;
    private int nextIncomingSeqNum = 1;
    private final StringBuilder pendingWire = new StringBuilder();

    private void start(boolean persistence, int ringCapacity) throws Exception {
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        client = SocketChannel.open();
        client.connect(server.getLocalAddress());
        peer = server.accept();
        client.configureBlocking(false);
        peer.configureBlocking(false);
        channel = new TcpChannel(client, 64 * 1024, 64 * 1024, ringCapacity);

        store = persistence ? new RecordingLogStore() : null;
        config = SessionConfig.builder()
                .sessionName("resend-test")
                .senderCompId("CLIENT")
                .targetCompId("BROKER")
                .acceptor()
                .port(1)
                .logMessages(persistence)
                .maxMessageLength(256)
                .build();
        session = new FixSession(config, store);
        session.setChannel(channel);
        forceLoggedOn(session);
    }

    private void start(boolean persistence) throws Exception {
        start(persistence, 1024 * 1024);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (client != null) {
            client.close();
            peer.close();
            server.close();
        }
    }

    // ==================== answering a ResendRequest ====================

    /** Sent so far: 1 Heartbeat, 2 and 3 orders, 4 Heartbeat, 5 order. */
    private void sendMixedTraffic() throws Exception {
        provokeHeartbeat();
        sendOrder("ORD-2");
        sendOrder("ORD-3");
        provokeHeartbeat();
        sendOrder("ORD-5");
        List<Msg> sent = readWire();
        assertEquals(List.of("1:0", "2:D", "3:D", "4:0", "5:D"), seqAndType(sent), "traffic before the ResendRequest");
    }

    @Test
    void answerToAResendRequestGoesOutInSequenceOrder() throws Exception {
        start(true);
        sendMixedTraffic();

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 5);
        });
        List<Msg> answer = readWire();

        List<Integer> seqNums = answer.stream().map(Msg::seqNum).toList();
        assertFalse(seqNums.isEmpty(), "nothing was sent in answer");
        assertEquals(1, seqNums.get(0), "the answer starts at BeginSeqNo: " + seqAndType(answer));
        for (int i = 1; i < seqNums.size(); i++) {
            assertTrue(seqNums.get(i) > seqNums.get(i - 1),
                    "MsgSeqNum goes backwards in the answer: " + seqAndType(answer));
        }
    }

    @Test
    void receiverOfTheAnswerGetsEveryApplicationMessageAndTheRightNextNumber() throws Exception {
        start(true);
        sendMixedTraffic();

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 0);
        });
        Receiver receiver = new Receiver(1);
        List<Msg> answer = readWire();
        answer.forEach(receiver::accept);

        assertEquals(List.of(), receiver.problems, "answer was " + seqAndType(answer));
        assertEquals(List.of("ORD-2", "ORD-3", "ORD-5"), receiver.delivered, "answer was " + seqAndType(answer));
        assertEquals(6, receiver.expected, "next number the receiver expects after " + seqAndType(answer));

        // and the session's next new message is the one the receiver now expects
        sendOrder("ORD-6");
        readWire().forEach(receiver::accept);
        assertEquals(List.of(), receiver.problems);
        assertEquals(List.of("ORD-2", "ORD-3", "ORD-5", "ORD-6"), receiver.delivered);
    }

    @Test
    void resentApplicationMessagesCarryPossDupFlagAndOrigSendingTime() throws Exception {
        start(true);
        sendOrder("ORD-1");
        sendOrder("ORD-2");
        sendOrder("ORD-3");
        readWire();

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 3);
        });
        List<Msg> resent = readWire().stream().filter(m -> ORDER.equals(m.type())).toList();

        assertEquals(List.of("ORD-1", "ORD-2", "ORD-3"), resent.stream().map(m -> m.get(CL_ORD_ID)).toList());
        for (Msg m : resent) {
            assertEquals("Y", m.get(POSS_DUP_FLAG), "PossDupFlag on resent message " + m.seqNum());
            assertNotNull(m.get(ORIG_SENDING_TIME), "OrigSendingTime on resent message " + m.seqNum());
        }
    }

    @Test
    void gapFillWithoutPersistenceLeavesTheReceiverAtTheNextNumberToBeSent() throws Exception {
        start(false);
        sendMixedTraffic();
        assertEquals(6, session.getOutgoingSeqNum());

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 0);
        });
        List<Msg> answer = readWire();

        assertEquals(List.of("1:4"), seqAndType(answer), "one SequenceReset numbered BeginSeqNo");
        assertEquals("Y", answer.get(0).get(GAP_FILL_FLAG));
        assertEquals("6", answer.get(0).get(NEW_SEQ_NO),
                "NewSeqNo is the number of the next message the session will send");
    }

    @Test
    void answerReadsOnlyTheRequestedRangeFromTheJournal() throws Exception {
        start(true);
        int sent = 200;
        for (int i = 1; i <= sent; i++) {
            sendOrder("ORD-" + i);
        }
        readWire();

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, sent - 4);
            m.setField(END_SEQ_NO, sent);
        });
        readWire();

        // one to find entries from before a sequence reset, one to resend
        assertEquals(2, store.replays, "replays of the journal for one ResendRequest");
        assertTrue(store.entriesHandedOutByLastReplay <= 5,
                "the session asked the store for " + store.entriesHandedOutByLastReplay
                        + " entries to resend 5 messages (journal holds " + store.entries.size() + ")");
    }

    @Test
    void secondResendRequestGetsTheSameAnswerAsTheFirst() throws Exception {
        start(true);
        sendMixedTraffic();

        Consumer<RingBufferOutgoingMessage> oneToFive = m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 5);
        };
        receive(RESEND_REQUEST, oneToFive);
        List<String> first = seqAndType(readWire());
        receive(RESEND_REQUEST, oneToFive);
        List<String> second = seqAndType(readWire());

        assertEquals(first, second, "answering a ResendRequest must not add to what the next one replays");
    }

    @Test
    void restartAfterAnsweringAResendRequestKeepsTheOutgoingSequenceNumber() throws Exception {
        start(true);
        sendMixedTraffic();
        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 5);
        });
        readWire();
        assertEquals(6, session.getOutgoingSeqNum(), "before the restart");

        FixSession restarted = new FixSession(config, store);

        assertEquals(6, restarted.getOutgoingSeqNum(), "recovered from the journal after the restart");
    }

    /**
     * The journal keeps what was sent before a sequence reset, under the same numbers as what
     * is sent after it. Only the messages sent since the reset may be resent.
     */
    @Test
    void resendAfterASequenceResetDoesNotReplayMessagesFromBeforeIt() throws Exception {
        start(true);
        sendOrder("OLD-1");
        sendOrder("OLD-2");
        sendOrder("OLD-3");
        readWire();

        session.resetSequenceNumbers();
        drainRing();
        nextIncomingSeqNum = 1;
        sendOrder("NEW-1");
        sendOrder("NEW-2");
        assertEquals(List.of("1:D", "2:D"), seqAndType(readWire()), "traffic after the reset");

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 0);
        });
        Receiver receiver = new Receiver(1);
        List<Msg> answer = readWire();
        answer.forEach(receiver::accept);

        assertEquals(List.of("NEW-1", "NEW-2"), receiver.delivered, "answer was " + seqAndType(answer));
        assertEquals(List.of(), receiver.problems);
        assertEquals(3, receiver.expected);
    }

    @Test
    void largeResendIsNotCutShortByAFullRingBuffer() throws Exception {
        start(true, 64 * 1024);
        int sent = 2000;
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= sent; i++) {
            sendOrder("ORD-" + i);
            expected.add("ORD-" + i);
            if (i % 200 == 0) {
                readWire();
            }
        }
        readWire();

        receive(RESEND_REQUEST, m -> {
            m.setField(BEGIN_SEQ_NO, 1);
            m.setField(END_SEQ_NO, 0);
        });
        Receiver receiver = new Receiver(1);
        // readWire drains the ring to the socket until nothing more arrives
        readWire().forEach(receiver::accept);

        assertEquals(sent, receiver.delivered.size(), "application messages the receiver got; first problems: "
                + receiver.problems.subList(0, Math.min(3, receiver.problems.size())));
        assertEquals(expected, receiver.delivered);
        assertEquals(sent + 1, receiver.expected);
    }

    // ==================== asking for a resend ====================

    @Test
    void oneGapLeadsToOneResendRequest() throws Exception {
        start(true);
        // expected incoming is 1; BROKER's 1 and 2 are lost and 3, 4, 5 arrive
        nextIncomingSeqNum = 3;
        for (int i = 0; i < 3; i++) {
            receive(EXECUTION_REPORT, m -> m.setField(CL_ORD_ID, "X"));
        }

        List<Msg> sent = readWire();
        long resendRequests = sent.stream().filter(m -> RESEND_REQUEST.equals(m.type())).count();
        assertEquals(1, resendRequests, "ResendRequests sent for one gap: " + seqAndType(sent));
    }

    // ==================== the other end ====================

    /**
     * What a counterparty following the session rules does with what it receives: takes the
     * message numbered as expected, moves to NewSeqNo on a gap fill, ignores an older message
     * marked PossDup, and reports anything else.
     */
    private static final class Receiver {
        int expected;
        final List<String> delivered = new ArrayList<>();
        final List<String> problems = new ArrayList<>();

        Receiver(int expected) {
            this.expected = expected;
        }

        void accept(Msg m) {
            int seqNum = m.seqNum();
            if (seqNum > expected) {
                problems.add("gap: expected " + expected + ", received " + seqNum + " (" + m.type() + ")");
                return;
            }
            if (seqNum < expected) {
                if (!"Y".equals(m.get(POSS_DUP_FLAG))) {
                    problems.add("too low without PossDupFlag: expected " + expected + ", received " + seqNum);
                }
                return;
            }
            if (SEQUENCE_RESET.equals(m.type()) && "Y".equals(m.get(GAP_FILL_FLAG))) {
                int newSeqNo = Integer.parseInt(m.get(NEW_SEQ_NO));
                if (newSeqNo <= expected) {
                    problems.add("gap fill " + seqNum + " does not move forward: NewSeqNo " + newSeqNo);
                } else {
                    expected = newSeqNo;
                }
                return;
            }
            if (ORDER.equals(m.type())) {
                delivered.add(m.get(CL_ORD_ID));
            }
            expected++;
        }
    }

    // ==================== helpers ====================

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

    /** A TestRequest from BROKER, which the session answers with a Heartbeat. */
    private void provokeHeartbeat() throws IOException {
        int n = nextIncomingSeqNum;
        receive(TEST_REQUEST, m -> m.setField(TEST_REQ_ID, "T" + n));
    }

    /** Hands the session a message from BROKER carrying the next incoming number. */
    private void receive(String msgType, Consumer<RingBufferOutgoingMessage> fields) throws IOException {
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
        RingBufferOutgoingMessage msg = new RingBufferOutgoingMessage(MessagePoolConfig.builder()
                .maxMessageLength(256).beginString("FIX.4.4").senderCompId("BROKER").targetCompId("CLIENT")
                .build());
        msg.wrap(buffer, 0, 256, nextIncomingSeqNum++, 0, "FIX.4.4", "BROKER", "CLIENT", msgType);
        fields.accept(msg);
        int length = msg.prepareForSend(System.currentTimeMillis());
        byte[] bytes = new byte[length];
        buffer.getBytes(RingBufferOutgoingMessage.LENGTH_PREFIX_SIZE, bytes);
        session.onDataReceived(channel, new UnsafeBuffer(bytes), 0, bytes.length);
        drainRing();
    }

    private void drainRing() throws IOException {
        for (int i = 0; i < 1000 && channel.hasRingBufferMessages(); i++) {
            channel.drainRingBufferToSocket();
        }
    }

    /** Everything the session sends until nothing has arrived for 250 ms, draining the ring meanwhile. */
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

    /**
     * A journal in memory that keeps entries in the order written, honours the sequence range
     * and direction it is asked for, and counts what a replay hands to its callback.
     */
    private static final class RecordingLogStore implements LogStore {
        final List<LogEntry> entries = new ArrayList<>();
        int replays;
        int entriesHandedOutByLastReplay;

        @Override
        public long write(LogEntry entry) {
            entries.add(entry);
            return entries.size();
        }

        @Override
        public long replay(String streamName, LogEntry.Direction direction, int fromSeqNum, int toSeqNum,
                           LogCallback callback) {
            replays++;
            entriesHandedOutByLastReplay = 0;
            for (LogEntry entry : List.copyOf(entries)) {
                if (streamName != null && !streamName.equals(entry.getStreamName())) {
                    continue;
                }
                if (direction != null && direction != entry.getDirection()) {
                    continue;
                }
                if (fromSeqNum > 0 && entry.getSequenceNumber() < fromSeqNum) {
                    continue;
                }
                if (toSeqNum > 0 && entry.getSequenceNumber() > toSeqNum) {
                    continue;
                }
                entriesHandedOutByLastReplay++;
                if (!callback.onEntry(entry)) {
                    break;
                }
            }
            return entriesHandedOutByLastReplay;
        }

        @Override
        public long replayByTime(String streamName, LogEntry.Direction direction, long fromTimestamp,
                                 long toTimestamp, LogCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LogEntry getLatest(String streamName, LogEntry.Direction direction) {
            for (int i = entries.size() - 1; i >= 0; i--) {
                LogEntry entry = entries.get(i);
                if (streamName.equals(entry.getStreamName()) && direction == entry.getDirection()) {
                    return entry;
                }
            }
            return null;
        }

        @Override
        public long getEntryCount(String streamName) {
            return entries.size();
        }

        @Override
        public Collection<String> getStreamNames() {
            return List.of();
        }

        @Override
        public void sync() {
        }

        @Override
        public String getStorePath() {
            return "memory";
        }

        @Override
        public LogReader createReader(String streamName, long startPosition) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }

        @Override
        public void initialize() {
        }

        @Override
        public void startActive() {
        }

        @Override
        public void startStandby() {
        }

        @Override
        public void becomeActive() {
        }

        @Override
        public void becomeStandby() {
        }

        @Override
        public void stop() {
        }

        @Override
        public String getName() {
            return "recording-log-store";
        }

        @Override
        public ComponentState getState() {
            return ComponentState.ACTIVE;
        }
    }
}
