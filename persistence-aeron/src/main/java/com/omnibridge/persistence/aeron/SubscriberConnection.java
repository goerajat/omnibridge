package com.omnibridge.persistence.aeron;

import com.omnibridge.persistence.aeron.codec.MessageTypes;
import com.omnibridge.persistence.aeron.config.SubscriberConfig;
import io.aeron.Aeron;
import io.aeron.Publication;
import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages Aeron publications for a single remote subscriber.
 *
 * <p>Each subscriber has two publications:
 * <ul>
 *   <li>Data publication (stream ID 1): log entry replication</li>
 *   <li>Control publication (stream ID 10): replay requests, heartbeats</li>
 * </ul>
 */
public class SubscriberConnection {

    private static final Logger log = LoggerFactory.getLogger(SubscriberConnection.class);

    private final SubscriberConfig config;
    private final Publication dataPublication;
    private final Publication controlPublication;
    private volatile boolean connected;
    private volatile boolean previouslyConnected;
    private volatile boolean catchUpNeeded;

    // Live: the store holds everything in the engine's journal up to now, so each new entry
    // is published as it is written. Not live: nothing is published; the catch-up thread
    // asks the store what it holds, sends the rest of the journal and turns live on again.
    private volatile boolean live;
    // Set with live = false when a live publish failed, for the catch-up thread to act on
    private volatile boolean resyncNeeded;
    // The position request in flight, 0 for none (catch-up thread only)
    private long positionRequestId;
    private long positionRequestSentMs;
    private long lastHeartbeatSentMs;
    private long backpressureCount;

    public SubscriberConnection(Aeron aeron, SubscriberConfig config) {
        this.config = config;
        this.dataPublication = aeron.addPublication(config.getDataChannel(), MessageTypes.DATA_STREAM_ID);
        this.controlPublication = aeron.addPublication(config.getControlChannel(), MessageTypes.CONTROL_STREAM_ID);
        log.info("Created subscriber connection: {} (data={}, control={})",
                config.getName(), config.getDataChannel(), config.getControlChannel());
    }

    public long offerData(DirectBuffer buffer, int offset, int length) {
        long result = dataPublication.offer(buffer, offset, length);
        if (result < 0) {
            handleOfferFailure(result, "data");
        } else {
            connected = true;
        }
        return result;
    }

    /**
     * The write path: publish an entry if this subscriber is live. An entry that cannot be
     * published (back pressure, no connection) is not dropped for good: the subscriber goes
     * out of sync and the catch-up thread sends it, and whatever follows, from the journal.
     */
    public void offerLive(DirectBuffer buffer, int offset, int length) {
        if (!live) {
            return;
        }
        long result = dataPublication.offer(buffer, offset, length);
        if (result < 0) {
            handleOfferFailure(result, "data");
            markOutOfSync();
        }
    }

    public boolean isLive() {
        return live;
    }

    public void setLive(boolean live) {
        this.live = live;
    }

    /** Stop live publishing and have the catch-up thread bring the store up to date. */
    public void markOutOfSync() {
        live = false;
        resyncNeeded = true;
    }

    public boolean takeResyncNeeded() {
        if (resyncNeeded) {
            resyncNeeded = false;
            return true;
        }
        return false;
    }

    long getPositionRequestId() {
        return positionRequestId;
    }

    long getPositionRequestSentMs() {
        return positionRequestSentMs;
    }

    void setPositionRequest(long requestId, long sentMs) {
        this.positionRequestId = requestId;
        this.positionRequestSentMs = sentMs;
    }

    public long offerControl(DirectBuffer buffer, int offset, int length) {
        long result = controlPublication.offer(buffer, offset, length);
        if (result < 0) {
            handleOfferFailure(result, "control");
        }
        return result;
    }

    private void handleOfferFailure(long result, String channelType) {
        if (result == Publication.BACK_PRESSURED) {
            backpressureCount++;
            if (backpressureCount % 1000 == 1) {
                log.warn("Backpressure on {} channel to {} (count={})",
                        channelType, config.getName(), backpressureCount);
            }
        } else if (result == Publication.NOT_CONNECTED) {
            if (connected) {
                log.warn("Subscriber {} disconnected on {} channel", config.getName(), channelType);
                connected = false;
            }
        } else if (result == Publication.CLOSED) {
            log.error("Publication closed for {} on {} channel", config.getName(), channelType);
        }
    }

    public boolean isConnected() {
        return dataPublication.isConnected();
    }

    /**
     * Check if the subscriber just transitioned from disconnected to connected.
     * Returns true exactly once per connection event, then resets.
     *
     * <p>Call this periodically to detect when a subscriber comes online
     * and needs a catch-up sync of missed entries.</p>
     *
     * @return true if subscriber just connected (consumes the event)
     */
    public boolean checkAndClearCatchUpNeeded() {
        boolean nowConnected = dataPublication.isConnected();
        if (nowConnected && !previouslyConnected) {
            previouslyConnected = true;
            connected = true;
            catchUpNeeded = true;
            log.info("Subscriber {} connected — catch-up sync needed", config.getName());
        } else if (!nowConnected && previouslyConnected) {
            previouslyConnected = false;
            connected = false;
            log.warn("Subscriber {} disconnected", config.getName());
        }

        if (catchUpNeeded) {
            catchUpNeeded = false;
            return true;
        }
        return false;
    }

    public SubscriberConfig getConfig() {
        return config;
    }

    public long getLastHeartbeatSentMs() {
        return lastHeartbeatSentMs;
    }

    public void setLastHeartbeatSentMs(long lastHeartbeatSentMs) {
        this.lastHeartbeatSentMs = lastHeartbeatSentMs;
    }

    public long getBackpressureCount() {
        return backpressureCount;
    }

    public void close() {
        dataPublication.close();
        controlPublication.close();
        log.info("Closed subscriber connection: {}", config.getName());
    }
}
