package com.omnibridge.persistence.chronicle;

/**
 * Where the entries of one direction of one stream are in the journal, by sequence number:
 * enough to start reading near a number instead of at the start of the queue.
 *
 * <p>Entries are grouped into <em>runs</em>: stretches of the journal in which the sequence
 * number of this direction never goes down. A session's numbers go up by one until they are
 * reset, so a run is one numbering (the journal keeps what was written before a reset, under
 * the same numbers as what is written after it). The index holds a <em>checkpoint</em>
 * (sequence number, queue index) for the first entry of every run and for every
 * {@code interval}-th entry after it. To find a number in a run, take the last checkpoint
 * below it and read forward: at most {@code interval} entries of this direction.</p>
 *
 * <p>One thread adds entries ({@link #add}); any thread may look things up. A checkpoint's
 * values are stored before the count that makes it visible is published, and arrays are
 * replaced, never shrunk, when they grow.</p>
 *
 * <p>If the numbers go down so often that the index would grow without bound (more than
 * {@code maxCheckpoints}), it stops recording and reports {@link #isOverflowed()}; the store
 * then reads the journal from the start as it did before.</p>
 */
final class SequenceIndex {

    static final int DEFAULT_INTERVAL = 256;
    static final int DEFAULT_MAX_CHECKPOINTS = 1 << 20;

    private final int interval;
    private final int maxCheckpoints;

    private int[] checkpointSeq = new int[256];
    private long[] checkpointIndex = new long[256];
    private volatile int checkpoints;

    // Per run: its first checkpoint, and (once the next run has started) its last number
    private int[] runFirstCheckpoint = new int[8];
    private int[] runLastSeq = new int[8];
    private volatile int runs;

    private volatile boolean overflowed;

    // Used by the adding thread only
    private boolean any;
    private int lastSeq;
    private int sinceCheckpoint;
    // Read by other threads without synchronization: a reader that sees an older value
    // only starts a little further back
    private long lastIndex = -1;

    SequenceIndex() {
        this(DEFAULT_INTERVAL, DEFAULT_MAX_CHECKPOINTS);
    }

    SequenceIndex(int interval, int maxCheckpoints) {
        this.interval = Math.max(1, interval);
        this.maxCheckpoints = Math.max(1, maxCheckpoints);
    }

    /** Record the entry just written (or just read, while the index is being rebuilt). */
    void add(int seqNum, long queueIndex) {
        if (!any || seqNum < lastSeq) {
            startRun(seqNum, queueIndex);
        } else if (++sinceCheckpoint >= interval) {
            addCheckpoint(seqNum, queueIndex);
        }
        any = true;
        lastSeq = seqNum;
        lastIndex = queueIndex;
    }

    private void startRun(int seqNum, long queueIndex) {
        if (overflowed) {
            return;
        }
        int run = runs;
        if (run == runFirstCheckpoint.length) {
            runFirstCheckpoint = java.util.Arrays.copyOf(runFirstCheckpoint, run * 2);
            runLastSeq = java.util.Arrays.copyOf(runLastSeq, run * 2);
        }
        if (run > 0) {
            runLastSeq[run - 1] = lastSeq;
        }
        int checkpoint = checkpoints;
        addCheckpoint(seqNum, queueIndex);
        if (overflowed) {
            return;
        }
        runFirstCheckpoint[run] = checkpoint;
        runs = run + 1;
    }

    private void addCheckpoint(int seqNum, long queueIndex) {
        sinceCheckpoint = 0;
        if (overflowed) {
            return;
        }
        int n = checkpoints;
        if (n >= maxCheckpoints) {
            overflowed = true;
            return;
        }
        if (n == checkpointSeq.length) {
            checkpointSeq = java.util.Arrays.copyOf(checkpointSeq, n * 2);
            checkpointIndex = java.util.Arrays.copyOf(checkpointIndex, n * 2);
        }
        checkpointSeq[n] = seqNum;
        checkpointIndex[n] = queueIndex;
        checkpoints = n + 1;
    }

    boolean isOverflowed() {
        return overflowed;
    }

    /** Queue index of the last entry recorded, or -1 if there is none. */
    long lastIndex() {
        return lastIndex;
    }

    /** Number of runs; read once and pass to the methods below, so they describe one moment. */
    int runs() {
        return runs;
    }

    int checkpoints() {
        return checkpoints;
    }

    /**
     * Whether run {@code run} can hold a number in the range ({@code 0} leaves that side
     * open). The last run's highest number is not known, so it can.
     */
    boolean runMayHold(int run, int runCount, int fromSeqNum, int toSeqNum) {
        if (toSeqNum > 0 && checkpointSeq[runFirstCheckpoint[run]] > toSeqNum) {
            return false;
        }
        return !(fromSeqNum > 0 && run + 1 < runCount && runLastSeq[run] < fromSeqNum);
    }

    /**
     * Queue index to start reading run {@code run} from for numbers from {@code fromSeqNum}:
     * the run's last checkpoint below that number, or its first entry.
     *
     * @param checkpointCount {@link #checkpoints()}, read after {@code runCount}
     */
    long startIndex(int run, int runCount, int checkpointCount, int fromSeqNum) {
        int lo = runFirstCheckpoint[run];
        int hi = (run + 1 < runCount ? runFirstCheckpoint[run + 1] : checkpointCount) - 1;
        int[] seqs = checkpointSeq;
        int found = lo;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (seqs[mid] < fromSeqNum) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return checkpointIndex[found];
    }

    /** Queue index of the first entry after run {@code run}, or {@code Long.MAX_VALUE} for the last run. */
    long endIndex(int run, int runCount) {
        return run + 1 < runCount ? checkpointIndex[runFirstCheckpoint[run + 1]] : Long.MAX_VALUE;
    }
}
