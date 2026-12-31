package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class RecentStoreTest {
    @Test
    public void formatDurationHandlesMinutesAndHours() {
        assertNull(RecentStore.formatDuration(0));
        assertNull(RecentStore.formatDuration(59_999));
        assertEquals("1m", RecentStore.formatDuration(60_000));
        assertEquals("45m", RecentStore.formatDuration(45 * 60_000L));
        assertEquals("1h", RecentStore.formatDuration(60 * 60_000L));
        assertEquals("2h 15m", RecentStore.formatDuration(135 * 60_000L));
    }

    @Test
    public void stripTimeLeftRemovesTrailingSuffix() {
        assertEquals("", RecentStore.stripTimeLeft(null));
        assertEquals("Netflix · Movie", RecentStore.stripTimeLeft("Netflix · Movie · 1h 20m left"));
        assertEquals("Netflix · Movie", RecentStore.stripTimeLeft("Netflix · Movie · 42m left"));
        assertEquals("YouTube", RecentStore.stripTimeLeft("YouTube"));
    }
}
