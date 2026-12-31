package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WatchServiceTest {
    @Test
    public void isTooShortFlagsClipsUnderTwoMinutes() {
        assertFalse(WatchService.isTooShort(-1));
        assertFalse(WatchService.isTooShort(0));
        assertTrue(WatchService.isTooShort(15_000));
        assertTrue(WatchService.isTooShort(119_999));
        assertFalse(WatchService.isTooShort(120_000));
        assertFalse(WatchService.isTooShort(3_600_000));
    }

    @Test
    public void isFinishedRespectsPercentAndTailThresholds() {
        assertFalse(WatchService.isFinished(10_000, 9_500));
        assertFalse(WatchService.isFinished(600_000, 0));
        assertFalse(WatchService.isFinished(600_000, 700_000));
        assertFalse(WatchService.isFinished(600_000, 500_000));
        assertTrue(WatchService.isFinished(600_000, 558_000));   // exactly 93%
        assertTrue(WatchService.isFinished(600_000, 595_000));   // 5s remaining
        assertTrue(WatchService.isFinished(60_000, 52_500));     // <=8s remaining
    }
}
