package com.omnibridge.persistence.aeron;

import com.omnibridge.config.Component;
import com.omnibridge.config.ComponentState;
import com.omnibridge.persistence.*;
import com.omnibridge.persistence.aeron.codec.AeronMessageHeader;
import com.omnibridge.persistence.aeron.codec.CatchUpRequestCodec;
import com.omnibridge.persistence.aeron.codec.LogEntryCodec;
import com.omnibridge.persistence.aeron.codec.MessageTypes;
import com.omnibridge.persistence.aeron.codec.PositionRequestCodec;
import com.omnibridge.persistence.aeron.codec.PositionResponseCodec;
import io.aeron.FragmentAssembler;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import com.omnibridge.persistence.aeron.config.AeronLogStoreConfig;
import com.omnibridge.persistence.chronicle.ChronicleLogStore;
import com.omnibridge.persistence.config.PersistenceConfig;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.MutableDirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * LogStore implementation that writes to a local ChronicleLogStore (write-through cache)
 * and replicates entries to remote subscribers via Aeron with SBE-encoded messages.
 *
 * <h3>Write Path (Hot)</h3>
 * <ol>
 *   <li>Entry written to local ChronicleLogStore (synchronous, fast)</li>
 *   <li>Entry SBE-encoded and published via Aeron to the subscribers that are live</li>
 *   <li>Returns immediately after local write</li>
 * </ol>
 *
 * <h3>Read Path (Local)</h3>
 * All reads delegate to the local ChronicleLogStore for zero network latency.
 *
 * <h3>Catch-Up Sync</h3>
 * A background thread keeps each subscriber holding the whole journal. A subscriber that
 * may be behind (engine start, connection up, a failed publish, the store restarted) gets
 * nothing published live; the thread asks it how many entries it holds per stream, sends the
 * journal from there, and turns live publishing back on. See {@code catchUpLoop}.
 *
 * <h3>Recovery Path (Remote)</h3>
 * When engine restarts with empty/stale local cache, sends replay request to
 * remote subscriber to populate local store.
 */
public class AeronLogStore implements LogStore, Component {

    private static final Logger log = LoggerFactory.getLogger(AeronLogStore.class);

    private final ChronicleLogStore localStore;
    private final AeronTransport transport;
    private final AeronLogStoreConfig aeronConfig;
    private final ReplayClient replayClient;
    private final long publisherId;

    // Encode buffer for write path (not thread-safe - sized for typical max message)
    private final MutableDirectBuffer encodeBuffer = new ExpandableDirectByteBuffer(8192);
    // Stream names as published, encoded once per stream
    private final ConcurrentHashMap<String, byte[]> streamNameBytes = new ConcurrentHashMap<>();

    private volatile ComponentState componentState = ComponentState.UNINITIALIZED;
    private Thread catchUpThread;
    private volatile boolean catchUpRunning;

    // Hand-over between the writing thread and the catch-up thread, without a lock on the
    // write path. The writer raises `writing` around each append-and-publish and looks at
    // the subscribers' live flags (and `writerPaused`) only after raising it; the catch-up
    // thread changes a flag and then waits for `writing` to drop. Whichever of the two went
    // second sees the other, so after that wait every write in progress has finished and
    // every later one sees the new flag.
    private final AtomicBoolean writing = new AtomicBoolean();
    private volatile boolean writerPaused;

    // Position responses received and not yet used, by request id (catch-up thread only)
    private final Map<Long, PositionResponseCodec.DecodedResponse> positionResponses = new HashMap<>();
    private final MutableDirectBuffer syncBuffer = new ExpandableDirectByteBuffer(8192);
    private long nextPositionRequestId = 1;
    private long lastWaitingLogMs;

    public AeronLogStore(PersistenceConfig persistenceConfig, AeronLogStoreConfig aeronConfig) {
        this.localStore = new ChronicleLogStore(persistenceConfig);
        this.aeronConfig = aeronConfig;
        this.publisherId = aeronConfig.getPublisherId();
        this.transport = new AeronTransport(aeronConfig);
        this.replayClient = new ReplayClient(transport, aeronConfig.getReplayTimeoutMs());
    }

    // ==================== Write Path ====================

    @Override
    public long write(LogEntry entry) {
        beginWrite();
        try {
            // 1. Local write (fast, synchronous)
            long position = localStore.write(entry);

            // 2. Publish to the subscribers that are live; one that is not gets the entry
            //    from the journal when the catch-up thread brings it up to date
            if (transport.isRunning()) {
                int length = LogEntryCodec.encode(encodeBuffer, 0, entry, publisherId);
                transport.publishEntry(encodeBuffer, 0, length);
            }

            return position;
        } finally {
            writing.lazySet(false);
        }
    }

    @Override
    public long write(long timestamp, LogEntry.Direction direction, int sequenceNumber, String streamName,
                      DirectBuffer buffer, int offset, int length) {
        beginWrite();
        try {
            long position = localStore.write(timestamp, direction, sequenceNumber, streamName, buffer, offset, length);

            if (transport.isRunning()) {
                byte[] streamBytes = streamNameBytes.get(streamName);
                if (streamBytes == null) {
                    streamBytes = streamNameBytes.computeIfAbsent(streamName, s -> s.getBytes(StandardCharsets.UTF_8));
                }
                int encoded = LogEntryCodec.encode(encodeBuffer, 0, timestamp, direction, sequenceNumber, streamBytes,
                        buffer, offset, length, publisherId);
                transport.publishEntry(encodeBuffer, 0, encoded);
            }

            return position;
        } finally {
            writing.lazySet(false);
        }
    }

    /** Start of a write: see the comment on {@link #writing}. Waits out a hand-over in progress. */
    private void beginWrite() {
        writing.set(true);
        while (writerPaused) {
            writing.set(false);
            while (writerPaused) {
                Thread.onSpinWait();
            }
            writing.set(true);
        }
    }

    // ==================== Read Path (all delegate to local) ====================

    @Override
    public long replay(String streamName, LogEntry.Direction direction,
                       int fromSeqNum, int toSeqNum, LogCallback callback) {
        return localStore.replay(streamName, direction, fromSeqNum, toSeqNum, callback);
    }

    @Override
    public long replayByTime(String streamName, LogEntry.Direction direction,
                             long fromTimestamp, long toTimestamp, LogCallback callback) {
        return localStore.replayByTime(streamName, direction, fromTimestamp, toTimestamp, callback);
    }

    @Override
    public LogEntry getLatest(String streamName, LogEntry.Direction direction) {
        return localStore.getLatest(streamName, direction);
    }

    @Override
    public long getEntryCount(String streamName) {
        return localStore.getEntryCount(streamName);
    }

    @Override
    public Collection<String> getStreamNames() {
        return localStore.getStreamNames();
    }

    @Override
    public void sync() {
        localStore.sync();
    }

    @Override
    public String getStorePath() {
        return localStore.getStorePath();
    }

    @Override
    public Decoder getDecoder(String streamName) {
        return localStore.getDecoder(streamName);
    }

    @Override
    public void setDecoder(String streamName, Decoder decoder) {
        localStore.setDecoder(streamName, decoder);
    }

    @Override
    public LogReader createReader(String streamName, long startPosition) {
        LogReader localReader = localStore.createReader(streamName, startPosition);
        if (streamName != null) {
            return new AeronLogReader(localReader);
        } else {
            return new AeronAllStreamsLogReader(localReader);
        }
    }

    // ==================== Recovery ====================

    /**
     * Recover entries from a remote subscriber for the given stream.
     * Scoped to this engine's publisher ID so only this publisher's entries are recovered.
     *
     * @param streamName the stream to recover (null for all)
     * @return the number of entries recovered
     */
    public long recoverFromRemote(String streamName) {
        log.info("Starting recovery from remote for stream: {}, publisherId: {}",
                streamName != null ? streamName : "ALL", publisherId);
        return replayClient.requestReplay(localStore, streamName,
                MessageTypes.DIRECTION_BOTH, 0, 0, 0, 0, 0, publisherId);
    }

    /**
     * Recover entries from a remote subscriber with filtering.
     * Scoped to this engine's publisher ID.
     */
    public long recoverFromRemote(String streamName, byte direction,
                                  int fromSeqNum, int toSeqNum,
                                  long fromTimestamp, long toTimestamp) {
        return replayClient.requestReplay(localStore, streamName, direction,
                fromSeqNum, toSeqNum, fromTimestamp, toTimestamp, 0, publisherId);
    }

    // ==================== Catch-Up Sync ====================

    private static final long POSITION_REQUEST_RETRY_MS = 2_000;
    private static final long SYNC_OFFER_TIMEOUT_MS = 5_000;
    private static final long HANDOVER_TIMEOUT_MS = 50;
    private static final int HANDOVER_BELOW = 64;

    /**
     * Keeps every subscriber (remote store) holding the whole of this engine's journal.
     *
     * <p>A subscriber is either <em>live</em>, in which case the write path publishes each
     * entry to it as it is written, or out of sync, in which case nothing is published to it
     * and this thread brings it up to date:</p>
     * <ol>
     *   <li>it sends a position request on the data stream, behind whatever was published
     *       before;</li>
     *   <li>the store answers with the number of entries it holds per stream;</li>
     *   <li>this thread sends each stream's journal from that entry on, then stops the
     *       writer for an instant, sends the last few entries and turns live on.</li>
     * </ol>
     * <p>A subscriber is out of sync when the engine starts, when its connection comes up,
     * when a live publish fails (back pressure or no connection), and when the store says it
     * has restarted (CATCH_UP_REQUEST). Positions are entry counts, so a restart of either
     * side neither repeats nor skips entries, whatever the sequence numbers are.</p>
     */
    private void catchUpLoop() {
        log.info("Catch-up sync thread started");
        FragmentHandler replayHandler = new FragmentAssembler(this::onCatchUpFragment);

        while (catchUpRunning) {
            try {
                // Not while a recovery is reading the same subscription (ReplayClient): a
                // position response or nudge that arrives meanwhile is asked for again
                int work = 0;
                if (replayClient.pollLock().tryLock()) {
                    try {
                        work = transport.getReplaySubscription().poll(replayHandler, 10);
                    } finally {
                        replayClient.pollLock().unlock();
                    }
                }

                List<SubscriberConnection> subscribers = transport.getSubscribers();
                for (int i = 0; i < subscribers.size(); i++) {
                    work += serviceSubscriber(subscribers.get(i));
                }

                if (work == 0) {
                    Thread.sleep(20);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("Error in catch-up sync loop", e);
            }
        }
        log.info("Catch-up sync thread stopped");
    }

    /** One step for one subscriber; returns 1 if it did something. */
    private int serviceSubscriber(SubscriberConnection sub) {
        boolean justConnected = sub.checkAndClearCatchUpNeeded();
        boolean publishFailed = sub.takeResyncNeeded();
        boolean connected = sub.isConnected();

        if (justConnected || publishFailed || (sub.isLive() && !connected)) {
            takeOutOfLive(sub);
        }
        if (sub.isLive() || !connected) {
            return 0;
        }

        long requestId = sub.getPositionRequestId();
        PositionResponseCodec.DecodedResponse response = requestId != 0 ? positionResponses.remove(requestId) : null;
        if (response != null) {
            positionResponses.clear();
            sub.setPositionRequest(0, 0);
            if (!syncFromPositions(sub, response.entryCounts())) {
                log.warn("Catch-up to subscriber {} did not finish; asking for its positions again",
                        sub.getConfig().getName());
            }
            return 1;
        }

        long now = System.currentTimeMillis();
        if (requestId == 0 || now - sub.getPositionRequestSentMs() > POSITION_REQUEST_RETRY_MS) {
            if (requestId != 0 && now - lastWaitingLogMs > 10_000) {
                lastWaitingLogMs = now;
                log.warn("Subscriber {} has not answered a position request; not publishing to it until it does",
                        sub.getConfig().getName());
            }
            long id = nextPositionRequestId++;
            int length = PositionRequestCodec.encode(syncBuffer, 0, publisherId, id);
            if (sub.offerData(syncBuffer, 0, length) > 0) {
                sub.setPositionRequest(id, now);
                return 1;
            }
        }
        return 0;
    }

    /** Stop live publishing to the subscriber and wait until no write that saw it live is still running. */
    private void takeOutOfLive(SubscriberConnection sub) {
        sub.setLive(false);
        sub.takeResyncNeeded();
        sub.setPositionRequest(0, 0);
        awaitWriterIdle();
    }

    private void awaitWriterIdle() {
        while (writing.get()) {
            Thread.onSpinWait();
        }
    }

    /**
     * Send the subscriber every journal entry past what it holds and turn live on.
     *
     * @param storeCounts entries the store holds per stream
     * @return false if the subscriber could not be brought up to date this time (it stays
     *         out of sync and is asked for its positions again, which now include what was
     *         sent)
     */
    private boolean syncFromPositions(SubscriberConnection sub, Map<String, Long> storeCounts) {
        Map<String, LogReader> readers = new HashMap<>();
        long sent = 0;
        try {
            // Bulk: until a pass over the journal finds little left to send
            while (true) {
                long pass = sendPending(sub, storeCounts, readers, System.currentTimeMillis() + SYNC_OFFER_TIMEOUT_MS);
                if (pass < 0) {
                    return false;
                }
                sent += pass;
                if (pass < HANDOVER_BELOW) {
                    break;
                }
            }

            // Hand-over: with the writer stopped between two writes, what is in the journal
            // is all there is. Send the remainder and go live; the next write is published.
            writerPaused = true;
            try {
                awaitWriterIdle();
                long last = sendPending(sub, storeCounts, readers, System.currentTimeMillis() + HANDOVER_TIMEOUT_MS);
                if (last < 0) {
                    return false;
                }
                sent += last;
                sub.setLive(true);
            } finally {
                writerPaused = false;
            }
            log.info("Subscriber {} is up to date and live: {} entries sent (it held {})",
                    sub.getConfig().getName(), sent, storeCounts);
            return true;
        } finally {
            for (LogReader reader : readers.values()) {
                reader.close();
            }
        }
    }

    /**
     * Send what the journal holds beyond what has been sent, for every stream. A stream's
     * reader is opened on first use and moved past the entries the store already holds.
     *
     * @return entries sent, or -1 if one could not be sent before the deadline
     */
    private long sendPending(SubscriberConnection sub, Map<String, Long> storeCounts,
                             Map<String, LogReader> readers, long deadlineMs) {
        long sent = 0;
        for (String streamName : localStore.getStreamNames()) {
            LogReader reader = readers.get(streamName);
            if (reader == null) {
                reader = localStore.createReader(streamName, LogReader.START);
                readers.put(streamName, reader);
                long held = storeCounts.getOrDefault(streamName, 0L);
                long skipped = 0;
                while (skipped < held && reader.poll(0) != null) {
                    skipped++;
                }
                if (skipped < held) {
                    log.warn("Subscriber {} holds {} entries of {} but the local journal has {}: nothing to send for it",
                            sub.getConfig().getName(), held, streamName, skipped);
                }
            }
            LogEntry entry;
            while ((entry = reader.poll(0)) != null) {
                int length = LogEntryCodec.encode(syncBuffer, 0, entry, publisherId);
                if (!offerUntil(sub, length, deadlineMs)) {
                    return -1;
                }
                sent++;
            }
        }
        return sent;
    }

    /** Offer what is in the sync buffer, retrying on back pressure until the deadline. */
    private boolean offerUntil(SubscriberConnection sub, int length, long deadlineMs) {
        while (true) {
            long result = sub.offerData(syncBuffer, 0, length);
            if (result > 0) {
                return true;
            }
            if (result == io.aeron.Publication.NOT_CONNECTED || result == io.aeron.Publication.CLOSED
                    || result == io.aeron.Publication.MAX_POSITION_EXCEEDED
                    || System.currentTimeMillis() > deadlineMs || !catchUpRunning) {
                return false;
            }
            Thread.onSpinWait();
        }
    }

    /**
     * Fragments on the replay subscription during the catch-up loop: the store's position
     * responses, and its CATCH_UP_REQUEST, which now only means "I restarted, ask me what I
     * hold". REPLAY_ENTRY and REPLAY_COMPLETE belong to ReplayClient, which holds the poll
     * lock for the length of a recovery, so this thread never sees them.
     */
    private void onCatchUpFragment(DirectBuffer buffer, int offset, int length,
                                   io.aeron.logbuffer.Header header) {
        int templateId = AeronMessageHeader.readTemplateId(buffer, offset);
        if (templateId == MessageTypes.POSITION_RESPONSE) {
            PositionResponseCodec.DecodedResponse response = PositionResponseCodec.decode(buffer, offset);
            if (response.publisherId() == publisherId) {
                positionResponses.put(response.requestId(), response);
            }
        } else if (templateId == MessageTypes.CATCH_UP_REQUEST) {
            long requestPublisherId = CatchUpRequestCodec.decodePublisherId(buffer, offset);
            if (requestPublisherId != 0 && requestPublisherId != publisherId) {
                return;
            }
            log.info("Store asked for a catch-up (it restarted): asking for its positions");
            for (SubscriberConnection sub : transport.getSubscribers()) {
                sub.markOutOfSync();
            }
        }
    }

    private void startCatchUpThread() {
        catchUpRunning = true;
        catchUpThread = new Thread(this::catchUpLoop, "aeron-catchup-sync");
        catchUpThread.setDaemon(true);
        catchUpThread.start();
    }

    private void stopCatchUpThread() {
        catchUpRunning = false;
        if (catchUpThread != null) {
            catchUpThread.interrupt();
            try {
                catchUpThread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            catchUpThread = null;
        }
    }

    // ==================== Component Lifecycle ====================

    @Override
    public void initialize() throws Exception {
        localStore.initialize();
        componentState = ComponentState.INITIALIZED;
        log.debug("AeronLogStore initialized");
    }

    @Override
    public void startActive() throws Exception {
        localStore.startActive();
        transport.start();
        startCatchUpThread();
        componentState = ComponentState.ACTIVE;
        log.info("AeronLogStore started in ACTIVE mode (publisherId={})", publisherId);
    }

    @Override
    public void startStandby() throws Exception {
        localStore.startStandby();
        componentState = ComponentState.STANDBY;
        log.info("AeronLogStore started in STANDBY mode");
    }

    @Override
    public void becomeActive() throws Exception {
        localStore.becomeActive();
        transport.start();
        startCatchUpThread();
        componentState = ComponentState.ACTIVE;
        log.info("AeronLogStore transitioned to ACTIVE mode");
    }

    @Override
    public void becomeStandby() throws Exception {
        stopCatchUpThread();
        transport.stop();
        localStore.becomeStandby();
        componentState = ComponentState.STANDBY;
        log.info("AeronLogStore transitioned to STANDBY mode");
    }

    @Override
    public void stop() {
        stopCatchUpThread();
        transport.stop();
        localStore.stop();
        componentState = ComponentState.STOPPED;
        log.info("AeronLogStore stopped");
    }

    @Override
    public String getName() {
        return "persistence-store";
    }

    @Override
    public ComponentState getState() {
        return componentState;
    }

    @Override
    public void close() throws IOException {
        stop();
    }

    // ==================== Accessors (for testing) ====================

    public ChronicleLogStore getLocalStore() {
        return localStore;
    }

    public AeronTransport getTransport() {
        return transport;
    }

    public ReplayClient getReplayClient() {
        return replayClient;
    }
}
