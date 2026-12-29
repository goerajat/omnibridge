package com.omnibridge.persistence.chronicle;

import com.omnibridge.persistence.LogEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A replay of one direction's sequence range, and getLatest, find their entries through the
 * sequence index: they read the journal near the range, not from its start, and give exactly
 * what reading all of it gives, across sequence resets, after a reopen, and for a store that
 * only reads a journal another store writes.
 */
class ChronicleLogStoreSequenceLookupTest {

    private static final String STREAM = "CLIENT->EXCHANGE";
    private static final int INTERVAL = 16;

    private Path tempDir;
    private ChronicleLogStore store;
    private final List<ChronicleLogStore> others = new ArrayList<>();
    // what was written, in order: the reference a lookup is checked against
    private final List<String> written = new ArrayList<>();
    private long clock = 1_000;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("chronicle-seq-lookup-test");
        store = open();
    }

    @AfterEach
    void tearDown() throws IOException {
        for (ChronicleLogStore other : others) {
            other.close();
        }
        if (store != null) {
            store.close();
        }
        try (var paths = Files.walk(tempDir)) {
            paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    private ChronicleLogStore open() {
        return new ChronicleLogStore(tempDir.toFile(), INTERVAL, SequenceIndex.DEFAULT_MAX_CHECKPOINTS);
    }

    // ==================== reads near the range ====================

    @Test
    void rangeAtTheEndOfALongJournalIsFoundWithoutReadingTheJournal() {
        for (int seq = 1; seq <= 5_000; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
            write(store, LogEntry.Direction.INBOUND, seq);
        }

        long before = store.entriesRead();
        List<String> got = replay(store, LogEntry.Direction.OUTBOUND, 4_996, 5_000);
        long read = store.entriesRead() - before;

        assertEquals(expected(LogEntry.Direction.OUTBOUND, 4_996, 5_000), got);
        assertEquals(5, got.size());
        // at most one interval of outbound entries before the range, the inbound ones
        // between them, and the range itself
        assertTrue(read <= 2 * (INTERVAL + 5) + 2, read + " of 10,000 entries read to replay 5");
    }

    @Test
    void rangeInTheMiddleStopsAtItsEnd() {
        for (int seq = 1; seq <= 5_000; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }

        long before = store.entriesRead();
        List<String> got = replay(store, LogEntry.Direction.OUTBOUND, 2_000, 2_009);
        long read = store.entriesRead() - before;

        assertEquals(expected(LogEntry.Direction.OUTBOUND, 2_000, 2_009), got);
        assertTrue(read <= INTERVAL + 10 + 1, read + " of 5,000 entries read to replay 10 from the middle");
    }

    @Test
    void latestEntryIsReadWithoutReadingTheJournal() {
        for (int seq = 1; seq <= 3_000; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
            if (seq <= 2_000) {
                write(store, LogEntry.Direction.INBOUND, seq);
            }
        }

        long before = store.entriesRead();
        LogEntry lastOut = store.getLatest(STREAM, LogEntry.Direction.OUTBOUND);
        long readForOut = store.entriesRead() - before;
        LogEntry lastIn = store.getLatest(STREAM, LogEntry.Direction.INBOUND);
        LogEntry last = store.getLatest(STREAM, null);

        assertEquals(3_000, lastOut.getSequenceNumber());
        assertEquals(LogEntry.Direction.OUTBOUND, lastOut.getDirection());
        assertEquals("O3000", new String(lastOut.getRawMessage(), StandardCharsets.US_ASCII));
        assertEquals(1, readForOut, "entries read for the latest outbound entry");
        assertEquals(2_000, lastIn.getSequenceNumber(), "the latest inbound entry, 1,000 entries back");
        assertEquals(3_000, last.getSequenceNumber());
        assertNull(store.getLatest("no-such-stream", LogEntry.Direction.OUTBOUND));
    }

    @Test
    void latestOfADirectionNeverWrittenIsNull() {
        for (int seq = 1; seq <= 50; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        assertNull(store.getLatest(STREAM, LogEntry.Direction.INBOUND));
        assertEquals(List.of(), replay(store, LogEntry.Direction.INBOUND, 1, 50));
    }

    // ==================== same answer as reading everything ====================

    @Test
    void everyRangeGivesWhatAFullScanGives() {
        Random random = new Random(42);
        int out = 1;
        int in = 1;
        for (int i = 0; i < 6_000; i++) {
            int roll = random.nextInt(1_000);
            if (roll < 3) {
                out = 1;                                   // outgoing numbers reset
            } else if (roll < 6) {
                in = Math.max(1, in - random.nextInt(40)); // a resend arrives: incoming numbers go back
            } else if (roll < 9) {
                out += random.nextInt(50);                 // a jump forward
            } else if (roll < 12) {
                out = Math.max(1, out - 1);                // the same number again
            }
            if (random.nextBoolean()) {
                write(store, LogEntry.Direction.OUTBOUND, out++);
            } else {
                write(store, LogEntry.Direction.INBOUND, in++);
            }
        }

        for (int i = 0; i < 400; i++) {
            LogEntry.Direction direction = random.nextBoolean() ? LogEntry.Direction.OUTBOUND : LogEntry.Direction.INBOUND;
            int from = random.nextInt(4) == 0 ? 0 : 1 + random.nextInt(1_200);
            int to = random.nextInt(4) == 0 ? 0 : from + random.nextInt(300);
            if (from == 0 && to == 0) {
                to = 1 + random.nextInt(1_200);
            }
            assertEquals(expected(direction, from, to), replay(store, direction, from, to),
                    direction + " " + from + ".." + to);
        }
    }

    @Test
    void bothNumberingsOfARangeComeBackInJournalOrderAfterAReset() {
        for (int seq = 1; seq <= 100; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        for (int seq = 1; seq <= 40; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);   // after a sequence reset
        }

        List<String> got = replay(store, LogEntry.Direction.OUTBOUND, 30, 35);

        assertEquals(expected(LogEntry.Direction.OUTBOUND, 30, 35), got);
        assertEquals(12, got.size(), "six from before the reset, then six from after it");
        assertEquals(List.of(), replay(store, LogEntry.Direction.OUTBOUND, 101, 200));
        assertEquals(60, replay(store, LogEntry.Direction.OUTBOUND, 41, 0).size(), "41..100 exist only before the reset");
    }

    @Test
    void callbackCanStopTheReplay() {
        for (int seq = 1; seq <= 500; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        List<Integer> seen = new ArrayList<>();
        long count = store.replay(STREAM, LogEntry.Direction.OUTBOUND, 100, 400, entry -> {
            seen.add(entry.getSequenceNumber());
            return seen.size() < 3;
        });
        assertEquals(List.of(100, 101, 102), seen);
        assertEquals(3, count);
    }

    // ==================== reopen, and reading another store's journal ====================

    @Test
    void indexIsRebuiltWhenTheStoreIsReopened() throws IOException {
        for (int seq = 1; seq <= 2_000; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        for (int seq = 1; seq <= 300; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        store.close();
        store = open();

        long before = store.entriesRead();
        assertEquals(300, store.getLatest(STREAM, LogEntry.Direction.OUTBOUND).getSequenceNumber());
        assertEquals(expected(LogEntry.Direction.OUTBOUND, 1_990, 1_999), replay(store, LogEntry.Direction.OUTBOUND, 1_990, 1_999));
        long read = store.entriesRead() - before;
        // one for the latest entry; up to an interval before the range, the range and one past
        // it in the first numbering; and the tail of the current numbering from its last
        // checkpoint, whose highest number the index does not record
        assertTrue(read <= 1 + (INTERVAL + 10 + 1) + INTERVAL, read + " of 2,300 entries read after a reopen");

        // and it carries on from where the journal ends
        for (int seq = 301; seq <= 400; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        assertEquals(expected(LogEntry.Direction.OUTBOUND, 295, 305), replay(store, LogEntry.Direction.OUTBOUND, 295, 305));
        assertEquals(400, store.getLatest(STREAM, LogEntry.Direction.OUTBOUND).getSequenceNumber());
        assertEquals(2_400, store.getEntryCount(STREAM));
    }

    @Test
    void storeThatOnlyReadsSeesWhatTheWriterAddsLater() {
        for (int seq = 1; seq <= 200; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        ChronicleLogStore reader = open();
        others.add(reader);
        assertEquals(200, reader.getLatest(STREAM, LogEntry.Direction.OUTBOUND).getSequenceNumber());

        // the writer carries on, resets, and carries on
        for (int seq = 201; seq <= 260; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }
        for (int seq = 1; seq <= 50; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
        }

        assertEquals(50, reader.getLatest(STREAM, LogEntry.Direction.OUTBOUND).getSequenceNumber());
        assertEquals(expected(LogEntry.Direction.OUTBOUND, 40, 45), replay(reader, LogEntry.Direction.OUTBOUND, 40, 45));
        assertEquals(expected(LogEntry.Direction.OUTBOUND, 250, 260), replay(reader, LogEntry.Direction.OUTBOUND, 250, 260));
    }

    // ==================== when the index cannot be used ====================

    @Test
    void fallsBackToAFullScanWhenTheIndexOverflows() throws IOException {
        store.close();
        store = new ChronicleLogStore(tempDir.toFile(), INTERVAL, 8);
        for (int i = 0; i < 200; i++) {
            write(store, LogEntry.Direction.OUTBOUND, i % 2 == 0 ? 9 : 4);   // down every other entry
        }

        long before = store.entriesRead();
        List<String> got = replay(store, LogEntry.Direction.OUTBOUND, 4, 4);

        assertEquals(expected(LogEntry.Direction.OUTBOUND, 4, 4), got);
        assertEquals(100, got.size());
        assertEquals(200, store.entriesRead() - before, "the whole journal is read, as before the index");
        assertEquals(4, store.getLatest(STREAM, LogEntry.Direction.OUTBOUND).getSequenceNumber());
    }

    @Test
    void replayWithoutARangeOrDirectionStillReadsEverything() {
        for (int seq = 1; seq <= 100; seq++) {
            write(store, LogEntry.Direction.OUTBOUND, seq);
            write(store, LogEntry.Direction.INBOUND, seq);
        }
        List<String> all = new ArrayList<>();
        store.replay(STREAM, entry -> all.add(describe(entry)));
        assertEquals(written, all);

        List<String> bothDirections = new ArrayList<>();
        store.replay(STREAM, null, 10, 12, entry -> bothDirections.add(describe(entry)));
        assertEquals(List.of("O10", "I10", "O11", "I11", "O12", "I12"), bothDirections);
    }

    // ==================== helpers ====================

    private void write(ChronicleLogStore target, LogEntry.Direction direction, int seqNum) {
        String text = (direction == LogEntry.Direction.OUTBOUND ? "O" : "I") + seqNum;
        target.write(new LogEntry(clock++, direction, seqNum, STREAM, null, text.getBytes(StandardCharsets.US_ASCII)));
        written.add(text);
    }

    private static String describe(LogEntry entry) {
        String text = new String(entry.getRawMessage(), StandardCharsets.US_ASCII);
        assertEquals((entry.getDirection() == LogEntry.Direction.OUTBOUND ? "O" : "I") + entry.getSequenceNumber(), text,
                "an entry's header and message belong together");
        return text;
    }

    private static List<String> replay(ChronicleLogStore from, LogEntry.Direction direction, int fromSeq, int toSeq) {
        List<String> got = new ArrayList<>();
        long count = from.replay(STREAM, direction, fromSeq, toSeq, entry -> got.add(describe(entry)));
        assertEquals(got.size(), count, "count returned by replay");
        return got;
    }

    /** What a scan of everything written gives for the range (0 leaves a side open). */
    private List<String> expected(LogEntry.Direction direction, int fromSeq, int toSeq) {
        char prefix = direction == LogEntry.Direction.OUTBOUND ? 'O' : 'I';
        List<String> matching = new ArrayList<>();
        for (String text : written) {
            int seq = Integer.parseInt(text.substring(1));
            if (text.charAt(0) == prefix && (fromSeq <= 0 || seq >= fromSeq) && (toSeq <= 0 || seq <= toSeq)) {
                matching.add(text);
            }
        }
        return matching;
    }
}
