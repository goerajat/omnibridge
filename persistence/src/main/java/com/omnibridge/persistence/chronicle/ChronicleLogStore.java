package com.omnibridge.persistence.chronicle;

import com.omnibridge.config.Component;
import com.omnibridge.config.ComponentState;
import com.omnibridge.config.provider.ComponentProvider;
import com.omnibridge.persistence.Decoder;
import com.omnibridge.persistence.LogCallback;
import com.omnibridge.persistence.LogEntry;
import com.omnibridge.persistence.LogReader;
import com.omnibridge.persistence.LogStore;
import com.omnibridge.persistence.config.PersistenceConfig;
import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.bytes.BytesStore;
import net.openhft.chronicle.bytes.MappedBytesStore;
import net.openhft.chronicle.bytes.MappedFile;
import net.openhft.chronicle.bytes.PointerBytesStore;
import net.openhft.chronicle.core.io.ReferenceOwner;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueStore;
import net.openhft.chronicle.wire.DocumentContext;
import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Chronicle Queue-backed implementation of {@link LogStore}.
 *
 * <p>Uses the raw {@link Bytes} API (no named Wire fields) for zero-allocation
 * on the write and read hot paths. Each stream is stored in a separate
 * Chronicle Queue directory.</p>
 *
 * <p>Binary entry layout (per entry, written via Bytes API):</p>
 * <pre>
 *   timestamp       (8 bytes, writeLong)
 *   direction       (1 byte,  writeByte: 0=INBOUND, 1=OUTBOUND)
 *   sequenceNumber  (4 bytes, writeInt)
 *   metadataLen     (2 bytes, writeShort)
 *   metadata        (N bytes, write(byte[], off, len))
 *   rawMessageLen   (4 bytes, writeInt)
 *   rawMessage      (N bytes, write(byte[], off, len))
 * </pre>
 */
public class ChronicleLogStore implements LogStore, Component {

    private static final Logger log = LoggerFactory.getLogger(ChronicleLogStore.class);

    private static final byte[] EMPTY = new byte[0];

    private final File baseDir;
    private final Map<String, StreamState> streams = new ConcurrentHashMap<>();
    private final Map<String, Decoder> streamDecoders = new ConcurrentHashMap<>();
    private final AtomicLong totalEntries = new AtomicLong(0);

    // A view of off-heap memory for the buffer write, re-pointed at each message (single writer)
    private final PointerBytesStore offHeap = BytesStore.nativePointer();
    private final LogEntry flyweightEntry = new LogEntry();

    // Sequence index settings for streams opened from now on (tests lower them)
    private final int seqIndexInterval;
    private final int seqIndexMaxCheckpoints;
    // Journal entries read by replay and getLatest since the store was opened
    private final AtomicLong entriesRead = new AtomicLong();
    private ComponentProvider componentProvider;
    private volatile ComponentState componentState = ComponentState.UNINITIALIZED;

    // Pretouch: a background thread faults the journal in ahead of the writer
    private static final long PAGE = 4096;
    private final ReferenceOwner touchOwner = ReferenceOwner.temporary("pretouch");
    private volatile long pretouchAhead;
    private volatile Thread pretouchThread;

    public ChronicleLogStore(String basePath) {
        this(new File(basePath));
    }

    public ChronicleLogStore(File baseDir) {
        this(baseDir, SequenceIndex.DEFAULT_INTERVAL, SequenceIndex.DEFAULT_MAX_CHECKPOINTS);
    }

    /** With the sequence index's checkpoint spacing and size limit given. */
    ChronicleLogStore(File baseDir, int seqIndexInterval, int seqIndexMaxCheckpoints) {
        this.baseDir = baseDir;
        this.seqIndexInterval = seqIndexInterval;
        this.seqIndexMaxCheckpoints = seqIndexMaxCheckpoints;
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw new IllegalStateException("Failed to create directory: " + baseDir);
        }
        loadExistingStreams();
        log.info("ChronicleLogStore initialized at {}", baseDir.getAbsolutePath());
    }

    public ChronicleLogStore(PersistenceConfig config) {
        this(config, null);
    }

    public ChronicleLogStore(PersistenceConfig config, ComponentProvider provider) {
        this(new File(config.getBasePath()), SequenceIndex.DEFAULT_INTERVAL, SequenceIndex.DEFAULT_MAX_CHECKPOINTS);
        this.componentProvider = provider;
        startPretoucher(config.getPretouchAhead(), config.getPretouchIntervalMs());
    }

    // ==================== Pretouch ====================

    /**
     * Starts a daemon thread that, every {@code intervalMs}, keeps {@code aheadBytes} of every
     * stream's journal faulted in past its write position (and the next chunk mapped), so the
     * writer never takes a first-touch page fault or an mmap on its own thread. Pages are
     * touched through the queue's own mapping (a CAS of 0 for 0, which writes nothing), so the
     * page-table entry the writer will use is the one installed here. No-op when
     * {@code aheadBytes <= 0} or already running.
     */
    public synchronized void startPretoucher(long aheadBytes, long intervalMs) {
        if (aheadBytes <= 0 || pretouchThread != null) {
            return;
        }
        pretouchAhead = aheadBytes;
        long interval = Math.max(1, intervalMs);
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    pretouchRound();
                    Thread.sleep(interval);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    log.warn("Chronicle pretouch failed; retrying next round", e);
                }
            }
        }, "chronicle-pretouch");
        t.setDaemon(true);
        pretouchThread = t;
        t.start();
        log.info("Chronicle pretouch started: {} bytes ahead every {} ms", aheadBytes, interval);
    }

    private synchronized void stopPretoucher() {
        Thread t = pretouchThread;
        if (t == null) {
            return;
        }
        pretouchThread = null;
        t.interrupt();
        try {
            t.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    Thread pretouchThreadForTest() {
        return pretouchThread;
    }

    /**
     * One pass over every stream. Package-private so tests can drive it without the thread.
     *
     * @return pages touched in this pass
     */
    int pretouchRound() throws IOException {
        int touched = 0;
        for (StreamState state : streams.values()) {
            touched += state.pretouch(pretouchAhead, touchOwner);
        }
        return touched;
    }

    public ComponentProvider getComponentProvider() {
        return componentProvider;
    }

    // ==================== Decoder Support ====================

    @Override
    public Decoder getDecoder(String streamName) {
        return streamDecoders.get(streamName);
    }

    @Override
    public void setDecoder(String streamName, Decoder decoder) {
        if (decoder != null) {
            streamDecoders.put(streamName, decoder);
        } else {
            streamDecoders.remove(streamName);
        }
    }

    // ==================== Write ====================

    @Override
    public long write(LogEntry entry) {
        if (entry.getStreamName() == null || entry.getStreamName().isEmpty()) {
            throw new IllegalArgumentException("Stream name is required");
        }

        StreamState state = getOrCreateStream(entry.getStreamName());

        byte[] metadata = entry.getMetadata() != null ? entry.getMetadata() : EMPTY;
        byte[] rawMessage = entry.getRawMessage() != null ? entry.getRawMessage() : EMPTY;

        long index;
        try (DocumentContext dc = state.appender.writingDocument()) {
            Bytes<?> bytes = dc.wire().bytes();
            bytes.writeLong(entry.getTimestamp());
            bytes.writeByte((byte) (entry.getDirection() == LogEntry.Direction.INBOUND ? 0 : 1));
            bytes.writeInt(entry.getSequenceNumber());
            bytes.writeShort((short) metadata.length);
            bytes.write(metadata);
            bytes.writeInt(rawMessage.length);
            bytes.write(rawMessage);
        }
        // read once the document is closed: the index of the entry just written
        index = state.appender.lastIndexAppended();
        state.written(entry.getDirection(), entry.getSequenceNumber(), index);

        state.entryCount.incrementAndGet();
        totalEntries.incrementAndGet();
        return index;
    }

    /**
     * The message path: the bytes go from the caller's buffer into the queue's memory in one
     * copy, with no entry, array or lambda allocated.
     */
    @Override
    public long write(long timestamp, LogEntry.Direction direction, int sequenceNumber, String streamName,
                      DirectBuffer buffer, int offset, int length) {
        if (streamName == null || streamName.isEmpty()) {
            throw new IllegalArgumentException("Stream name is required");
        }

        StreamState state = getOrCreateStream(streamName);

        long index;
        try (DocumentContext dc = state.appender.writingDocument()) {
            Bytes<?> bytes = dc.wire().bytes();
            bytes.writeLong(timestamp);
            bytes.writeByte((byte) (direction == LogEntry.Direction.INBOUND ? 0 : 1));
            bytes.writeInt(sequenceNumber);
            bytes.writeShort((short) 0);
            bytes.writeInt(length);
            byte[] array = buffer.byteArray();
            if (array != null) {
                bytes.write(array, buffer.wrapAdjustment() + offset, length);
            } else {
                offHeap.set(buffer.addressOffset() + offset, length);
                bytes.write(offHeap, 0L, (long) length);
            }
        }
        index = state.appender.lastIndexAppended();
        state.written(direction, sequenceNumber, index);

        state.entryCount.incrementAndGet();
        totalEntries.incrementAndGet();
        return index;
    }

    // ==================== Replay ====================

    @Override
    public long replay(String streamName, LogEntry.Direction direction,
                       int fromSeqNum, int toSeqNum, LogCallback callback) {
        long count = 0;

        Collection<StreamState> statesToReplay;
        if (streamName != null) {
            StreamState state = streams.get(streamName);
            statesToReplay = state != null ? List.of(state) : Collections.emptyList();
        } else {
            statesToReplay = streams.values();
        }

        for (StreamState state : statesToReplay) {
            long indexed = direction != null && (fromSeqNum > 0 || toSeqNum > 0)
                    ? replayBySequence(state, direction, fromSeqNum, toSeqNum, callback)
                    : -1;
            count += indexed >= 0
                    ? indexed
                    : replayStream(state, direction, fromSeqNum, toSeqNum, 0, 0, callback);
        }

        return count;
    }

    /**
     * Replay one direction's entries in a sequence range by seeking, with the stream's
     * {@link SequenceIndex}, to where each numbering's part of the range starts and stopping
     * where it ends. Gives exactly what a scan of the whole journal gives, in the same order.
     *
     * @return the number of entries handed to the callback, or -1 if the index cannot be
     *         used (it overflowed, or the queue refused a seek), in which case nothing was
     *         handed out and the caller scans
     */
    private long replayBySequence(StreamState state, LogEntry.Direction direction,
                                  int fromSeqNum, int toSeqNum, LogCallback callback) {
        state.catchUpIfReadOnly();
        SequenceIndex index = state.sequenceIndex(direction);
        if (index.isOverflowed()) {
            return -1;
        }
        // runs first: the checkpoints of every run counted here are then visible
        int runs = index.runs();
        int checkpoints = index.checkpoints();
        ExcerptTailer tailer = state.queue.createTailer();
        long count = 0;

        for (int run = 0; run < runs; run++) {
            if (!index.runMayHold(run, runs, fromSeqNum, toSeqNum)) {
                continue;
            }
            long endIndex = index.endIndex(run, runs);
            if (!tailer.moveToIndex(index.startIndex(run, runs, checkpoints, fromSeqNum))) {
                if (count == 0) {
                    return -1;
                }
                throw new IllegalStateException("Journal of " + state.name + " cannot be read at an indexed position");
            }
            while (true) {
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent() || dc.index() >= endIndex) {
                        break;
                    }
                    entriesRead.incrementAndGet();
                    Bytes<?> bytes = dc.wire().bytes();
                    long timestamp = bytes.readLong();
                    boolean inbound = bytes.readByte() == 0;
                    int seqNum = bytes.readInt();
                    if (inbound != (direction == LogEntry.Direction.INBOUND)) {
                        continue;
                    }
                    if (toSeqNum > 0 && seqNum > toSeqNum) {
                        break;   // numbers do not go down within a run
                    }
                    if (fromSeqNum > 0 && seqNum < fromSeqNum) {
                        continue;
                    }
                    readBody(bytes, timestamp, direction, seqNum, state.name);
                    count++;
                    if (!callback.onEntry(flyweightEntry)) {
                        return count;
                    }
                }
            }
        }
        return count;
    }

    /** Read metadata and message after the fixed header into the flyweight entry. */
    private void readBody(Bytes<?> bytes, long timestamp, LogEntry.Direction dir, int seqNum, String streamName) {
        byte[] metadata = readBlock(bytes, bytes.readShort() & 0xFFFF);
        byte[] rawMessage = readBlock(bytes, bytes.readInt());
        flyweightEntry.reset(timestamp, dir, seqNum, streamName, metadata, rawMessage);
    }

    private static byte[] readBlock(Bytes<?> bytes, int length) {
        if (length <= 0) {
            return null;
        }
        byte[] block = new byte[length];
        bytes.read(block, 0, length);
        return block;
    }

    /** Journal entries read by replay and getLatest since the store was opened: what lookups have cost. */
    long entriesRead() {
        return entriesRead.get();
    }

    @Override
    public long replayByTime(String streamName, LogEntry.Direction direction,
                             long fromTimestamp, long toTimestamp, LogCallback callback) {
        long count = 0;

        Collection<StreamState> statesToReplay;
        if (streamName != null) {
            StreamState state = streams.get(streamName);
            statesToReplay = state != null ? List.of(state) : Collections.emptyList();
        } else {
            statesToReplay = streams.values();
        }

        for (StreamState state : statesToReplay) {
            count += replayStream(state, direction, 0, 0, fromTimestamp, toTimestamp, callback);
        }

        return count;
    }

    private long replayStream(StreamState state, LogEntry.Direction direction,
                              int fromSeqNum, int toSeqNum,
                              long fromTimestamp, long toTimestamp,
                              LogCallback callback) {
        long count = 0;

        ExcerptTailer tailer = state.queue.createTailer();
        tailer.toStart();

        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }
                entriesRead.incrementAndGet();

                Bytes<?> bytes = dc.wire().bytes();
                long timestamp = bytes.readLong();
                byte dirByte = bytes.readByte();
                LogEntry.Direction dir = dirByte == 0 ? LogEntry.Direction.INBOUND : LogEntry.Direction.OUTBOUND;
                int seqNum = bytes.readInt();

                // Apply filters
                if (direction != null && dir != direction) continue;
                if (fromSeqNum > 0 && seqNum < fromSeqNum) continue;
                if (toSeqNum > 0 && seqNum > toSeqNum) continue;
                if (fromTimestamp > 0 && timestamp < fromTimestamp) continue;
                if (toTimestamp > 0 && timestamp > toTimestamp) continue;

                readBody(bytes, timestamp, dir, seqNum, state.name);
                count++;
                if (!callback.onEntry(flyweightEntry)) {
                    break;
                }
            }
        }

        return count;
    }

    // ==================== Query ====================

    @Override
    public LogEntry getLatest(String streamName, LogEntry.Direction direction) {
        StreamState state = streams.get(streamName);
        if (state == null) return null;

        // Start at the last entry the index knows of in that direction (the later of the two
        // for either direction) and read to the end: normally that one entry
        state.catchUpIfReadOnly();
        long start = direction != null
                ? state.sequenceIndex(direction).lastIndex()
                : Math.max(state.sequenceIndex(LogEntry.Direction.INBOUND).lastIndex(),
                           state.sequenceIndex(LogEntry.Direction.OUTBOUND).lastIndex());
        if (start < 0) {
            return null;   // the index has seen every entry and none is of that direction
        }
        ExcerptTailer tailer = state.queue.createTailer();
        if (!tailer.moveToIndex(start)) {
            tailer.toStart();
        }

        LogEntry latest = null;
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }
                entriesRead.incrementAndGet();

                Bytes<?> bytes = dc.wire().bytes();
                long timestamp = bytes.readLong();
                byte dirByte = bytes.readByte();
                LogEntry.Direction dir = dirByte == 0 ? LogEntry.Direction.INBOUND : LogEntry.Direction.OUTBOUND;
                int seqNum = bytes.readInt();

                if (direction == null || dir == direction) {
                    byte[] metadata = readBlock(bytes, bytes.readShort() & 0xFFFF);
                    byte[] rawMessage = readBlock(bytes, bytes.readInt());
                    latest = new LogEntry(timestamp, dir, seqNum, streamName, metadata, rawMessage);
                }
            }
        }

        return latest;
    }

    @Override
    public long getEntryCount(String streamName) {
        if (streamName == null) {
            return totalEntries.get();
        }
        StreamState state = streams.get(streamName);
        return state != null ? state.entryCount.get() : 0;
    }

    @Override
    public Collection<String> getStreamNames() {
        return Collections.unmodifiableSet(streams.keySet());
    }

    @Override
    public void sync() {
        // Chronicle Queue handles its own fsync
    }

    @Override
    public String getStorePath() {
        return baseDir.getAbsolutePath();
    }

    // ==================== Polling API ====================

    @Override
    public LogReader createReader(String streamName, long startPosition) {
        if (streamName != null) {
            StreamState state = getOrCreateStream(streamName);
            return new ChronicleLogReader(streamName, state, startPosition);
        } else {
            return new ChronicleAllStreamsLogReader(streams, startPosition);
        }
    }

    // ==================== Lifecycle ====================

    @Override
    public void close() throws IOException {
        stopPretoucher();
        for (StreamState state : streams.values()) {
            state.close();
        }
        streams.clear();
        componentState = ComponentState.STOPPED;
        log.info("ChronicleLogStore closed");
    }

    @Override
    public void initialize() throws Exception {
        if (componentState != ComponentState.UNINITIALIZED) {
            throw new IllegalStateException("Cannot initialize from state: " + componentState);
        }
        componentState = ComponentState.INITIALIZED;
        log.debug("ChronicleLogStore component initialized");
    }

    @Override
    public void startActive() throws Exception {
        if (componentState != ComponentState.INITIALIZED) {
            throw new IllegalStateException("Cannot start active from state: " + componentState);
        }
        componentState = ComponentState.ACTIVE;
        log.info("ChronicleLogStore started in ACTIVE mode");
    }

    @Override
    public void startStandby() throws Exception {
        if (componentState != ComponentState.INITIALIZED) {
            throw new IllegalStateException("Cannot start standby from state: " + componentState);
        }
        componentState = ComponentState.STANDBY;
        log.info("ChronicleLogStore started in STANDBY mode");
    }

    @Override
    public void becomeActive() throws Exception {
        if (componentState != ComponentState.STANDBY) {
            throw new IllegalStateException("Cannot become active from state: " + componentState);
        }
        componentState = ComponentState.ACTIVE;
        log.info("ChronicleLogStore transitioned to ACTIVE mode");
    }

    @Override
    public void becomeStandby() throws Exception {
        if (componentState != ComponentState.ACTIVE) {
            throw new IllegalStateException("Cannot become standby from state: " + componentState);
        }
        componentState = ComponentState.STANDBY;
        log.info("ChronicleLogStore transitioned to STANDBY mode");
    }

    @Override
    public void stop() {
        try {
            close();
        } catch (IOException e) {
            log.error("Error closing chronicle store", e);
        }
    }

    @Override
    public String getName() {
        return "persistence-store";
    }

    @Override
    public ComponentState getState() {
        return componentState;
    }

    // ==================== Internal ====================

    private void loadExistingStreams() {
        File[] dirs = baseDir.listFiles(File::isDirectory);
        if (dirs != null) {
            for (File dir : dirs) {
                // Check if it looks like a Chronicle Queue directory (contains .cq4 files)
                File[] cq4Files = dir.listFiles((d, name) -> name.endsWith(".cq4"));
                if (cq4Files != null && cq4Files.length > 0) {
                    // Reverse the sanitization to recover the original stream name
                    // (e.g., "CLIENT1_to_EXCH1" -> "CLIENT1->EXCH1")
                    String streamName = unsanitizeStreamName(dir.getName());
                    try {
                        StreamState state = new StreamState(streamName, dir, seqIndexInterval, seqIndexMaxCheckpoints);
                        streams.put(streamName, state);
                        totalEntries.addAndGet(state.entryCount.get());
                        log.debug("Loaded chronicle stream: {} ({} entries)", streamName, state.entryCount.get());
                    } catch (Exception e) {
                        log.error("Failed to load chronicle stream {}: {}", streamName, e.getMessage());
                    }
                }
            }
        }
    }

    StreamState getOrCreateStream(String streamName) {
        StreamState existing = streams.get(streamName);   // computeIfAbsent's lambda would allocate per call
        if (existing != null) {
            return existing;
        }
        return streams.computeIfAbsent(streamName, name -> {
            String sanitizedName = sanitizeFileName(name);
            File dir = new File(baseDir, sanitizedName);
            return new StreamState(name, dir, seqIndexInterval, seqIndexMaxCheckpoints);
        });
    }

    private String sanitizeFileName(String name) {
        String sanitized = name.replace("->", "_to_");
        sanitized = sanitized.replaceAll("[<>:\"/\\\\|?*]", "_");
        return sanitized;
    }

    private String unsanitizeStreamName(String dirName) {
        return dirName.replace("_to_", "->");
    }

    // ==================== StreamState ====================

    /**
     * Per-stream state: Chronicle Queue + appender + entry count, and a {@link SequenceIndex}
     * per direction, built from the journal when the stream is opened and kept up by every
     * write through this store.
     */
    static class StreamState {
        final String name;
        final SingleChronicleQueue queue;
        final ExcerptAppender appender;
        final AtomicLong entryCount;
        // Pretouch state, used by the pretouch thread only
        private SingleChronicleQueueStore touchStore;
        private int touchCycle = Integer.MIN_VALUE;
        private long touchedTo;

        private final SequenceIndex inboundIndex;
        private final SequenceIndex outboundIndex;
        // Until this store writes to the stream, another process may be the writer: the index
        // is then brought up to date from the journal before each use
        private volatile boolean writtenHere;
        private long indexedThrough = -1;

        StreamState(String name, File dir) {
            this(name, dir, SequenceIndex.DEFAULT_INTERVAL, SequenceIndex.DEFAULT_MAX_CHECKPOINTS);
        }

        StreamState(String name, File dir, int indexInterval, int indexMaxCheckpoints) {
            this.name = name;
            this.queue = SingleChronicleQueueBuilder.binary(dir).build();
            this.appender = queue.createAppender();
            this.inboundIndex = new SequenceIndex(indexInterval, indexMaxCheckpoints);
            this.outboundIndex = new SequenceIndex(indexInterval, indexMaxCheckpoints);
            ExcerptTailer tailer = queue.createTailer();
            tailer.toStart();
            this.entryCount = new AtomicLong(indexFrom(tailer));
        }

        SequenceIndex sequenceIndex(LogEntry.Direction direction) {
            return direction == LogEntry.Direction.INBOUND ? inboundIndex : outboundIndex;
        }

        /** The message path: one entry written through this store. */
        void written(LogEntry.Direction direction, int seqNum, long queueIndex) {
            if (!writtenHere) {
                writtenHere = true;
            }
            (direction == LogEntry.Direction.INBOUND ? inboundIndex : outboundIndex).add(seqNum, queueIndex);
        }

        /** Index what another writer has appended since the last look (nothing once this store writes). */
        synchronized void catchUpIfReadOnly() {
            if (writtenHere) {
                return;
            }
            ExcerptTailer tailer = queue.createTailer();
            if (indexedThrough < 0) {
                tailer.toStart();
            } else if (!tailer.moveToIndex(indexedThrough)) {
                return;
            } else {
                // step over the entry indexed last
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent()) {
                        return;
                    }
                }
            }
            entryCount.addAndGet(indexFrom(tailer));
        }

        /** Add every entry from the tailer's position to the end to the index; returns how many. */
        private long indexFrom(ExcerptTailer tailer) {
            long count = 0;
            while (true) {
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent()) {
                        break;
                    }
                    Bytes<?> bytes = dc.wire().bytes();
                    bytes.readSkip(8);   // timestamp
                    boolean inbound = bytes.readByte() == 0;
                    (inbound ? inboundIndex : outboundIndex).add(bytes.readInt(), dc.index());
                    indexedThrough = dc.index();
                    count++;
                }
            }
            return count;
        }

        /**
         * Faults in the pages from the write position to {@code ahead} bytes past it that this
         * thread has not touched before. The store lookup happens once per roll cycle; the
         * per-page work is a chunk lookup on the queue's {@link MappedFile} (which maps the
         * next chunk when the window crosses into it) and one CAS per page.
         */
        int pretouch(long ahead, ReferenceOwner owner) throws IOException {
            int cycle = queue.cycle();
            if (touchStore == null || cycle != touchCycle) {
                SingleChronicleQueueStore next = queue.storeForCycle(cycle, queue.epoch(), false, touchStore);
                if (next == null) {
                    return 0;   // no file for this cycle yet: nothing has been written
                }
                touchStore = next;
                touchCycle = cycle;
                touchedTo = 0;
            }
            long pos = touchStore.writePosition();
            long from = Math.max(touchedTo, pos & -PAGE);          // page-aligned: touchedTo is
            long to = (pos + ahead + PAGE - 1) & -PAGE;           // and so is this
            if (from >= to) {
                return 0;
            }
            MappedFile file = touchStore.bytes().mappedFile();
            int touched = 0;
            MappedBytesStore bs = null;
            try {
                for (long page = from; page < to; page += PAGE) {
                    if (bs == null || !bs.inside(page, 8)) {
                        if (bs != null) {
                            bs.release(owner);
                        }
                        bs = file.acquireByteStore(owner, page);
                    }
                    bs.compareAndSwapLong(page, 0L, 0L);   // a write access; changes nothing
                    touched++;
                }
            } finally {
                if (bs != null) {
                    bs.release(owner);
                }
            }
            touchedTo = to;
            return touched;
        }

        void close() {
            if (touchStore != null) {
                queue.closeStore(touchStore);
                touchStore = null;
            }
            appender.close();
            queue.close();
        }
    }
}
