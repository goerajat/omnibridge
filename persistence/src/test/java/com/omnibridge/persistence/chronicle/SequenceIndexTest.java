package com.omnibridge.persistence.chronicle;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The index on its own: runs start where the numbers go down, a lookup starts at the last
 * checkpoint below the number asked for, and the index gives up when it would grow without bound.
 */
class SequenceIndexTest {

    @Test
    void emptyIndexHasNoRunsAndNoLastEntry() {
        SequenceIndex index = new SequenceIndex();
        assertEquals(0, index.runs());
        assertEquals(0, index.checkpoints());
        assertEquals(-1, index.lastIndex());
        assertFalse(index.isOverflowed());
    }

    @Test
    void oneNumberingIsOneRunWithACheckpointEveryInterval() {
        SequenceIndex index = new SequenceIndex(10, 1000);
        for (int seq = 1; seq <= 95; seq++) {
            index.add(seq, 1000 + seq);
        }
        assertEquals(1, index.runs());
        // the first entry, then every tenth after it: 1, 11, 21, ... 91
        assertEquals(10, index.checkpoints());
        assertEquals(1095, index.lastIndex());

        int runs = index.runs();
        int checkpoints = index.checkpoints();
        assertEquals(1001, index.startIndex(0, runs, checkpoints, 1), "nothing is below 1: the first entry");
        assertEquals(1001, index.startIndex(0, runs, checkpoints, 11), "11 is a checkpoint, not below 11");
        assertEquals(1011, index.startIndex(0, runs, checkpoints, 12));
        assertEquals(1041, index.startIndex(0, runs, checkpoints, 50));
        assertEquals(1091, index.startIndex(0, runs, checkpoints, 5000));
        assertEquals(Long.MAX_VALUE, index.endIndex(0, runs));
    }

    @Test
    void numbersGoingDownStartANewRun() {
        SequenceIndex index = new SequenceIndex(10, 1000);
        for (int seq = 1; seq <= 25; seq++) {
            index.add(seq, 100 + seq);          // run 0: 1..25 at 101..125
        }
        for (int seq = 1; seq <= 7; seq++) {
            index.add(seq, 200 + seq);          // run 1: 1..7 at 201..207
        }
        index.add(40, 300);                     // still run 1: a jump forward
        index.add(3, 400);                      // run 2

        int runs = index.runs();
        int checkpoints = index.checkpoints();
        assertEquals(3, runs);
        assertEquals(201, index.endIndex(0, runs), "run 0 ends where run 1 starts");
        assertEquals(400, index.endIndex(1, runs));
        assertEquals(201, index.startIndex(1, runs, checkpoints, 5));

        assertTrue(index.runMayHold(0, runs, 20, 30));
        assertFalse(index.runMayHold(0, runs, 26, 30), "run 0 ended at 25");
        assertTrue(index.runMayHold(1, runs, 26, 60), "run 1 ended at 40");
        assertFalse(index.runMayHold(1, runs, 41, 0));
        assertTrue(index.runMayHold(2, runs, 5000, 0), "the last run's end is not known");
        assertFalse(index.runMayHold(2, runs, 0, 2), "run 2 starts at 3");
    }

    @Test
    void repeatedNumbersStayInOneRun() {
        SequenceIndex index = new SequenceIndex(10, 1000);
        for (int i = 0; i < 100; i++) {
            index.add(0, i);
        }
        assertEquals(1, index.runs());
        assertEquals(10, index.checkpoints());
        assertEquals(0, index.startIndex(0, index.runs(), index.checkpoints(), 0));
    }

    @Test
    void givesUpWhenItWouldGrowWithoutBound() {
        SequenceIndex index = new SequenceIndex(10, 16);
        for (int i = 0; i < 100; i++) {
            index.add(i % 2 == 0 ? 5 : 1, i);   // down, up, down, up: a run every other entry
        }
        assertTrue(index.isOverflowed());
        assertTrue(index.checkpoints() <= 16);
        assertEquals(99, index.lastIndex(), "the last entry is still tracked");
    }

    @Test
    void growsPastItsFirstArrays() {
        SequenceIndex index = new SequenceIndex(1, 1 << 20);
        for (int seq = 1; seq <= 5000; seq++) {
            index.add(seq, seq * 10L);
        }
        assertEquals(1, index.runs());
        assertEquals(5000, index.checkpoints());
        assertEquals(41990, index.startIndex(0, 1, 5000, 4200));
        for (int run = 0; run < 100; run++) {
            index.add(1, 100_000 + run * 2);
            index.add(2, 100_001 + run * 2);
        }
        assertEquals(101, index.runs());
        assertEquals(100_198, index.startIndex(100, index.runs(), index.checkpoints(), 1));
    }
}
