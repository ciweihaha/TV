package com.fongmi.android.tv.playback.vod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.android.tv.bean.History;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

public class VodSkipPolicyTest {

    private static History historyWithEnding(long endingMs) {
        History history = new History();
        history.setEnding(endingMs);
        return history;
    }

    @Test
    public void skipsWhenPositionReachesEndingZone() {
        long duration = TimeUnit.MINUTES.toMillis(45);
        History history = historyWithEnding(TimeUnit.SECONDS.toMillis(90));
        assertFalse(VodSkipPolicy.shouldSkipEnding(history, duration - TimeUnit.SECONDS.toMillis(91), duration));
        assertTrue(VodSkipPolicy.shouldSkipEnding(history, duration - TimeUnit.SECONDS.toMillis(90), duration));
        assertTrue(VodSkipPolicy.shouldSkipEnding(history, duration - 1000, duration));
    }

    @Test
    public void noSkipWithoutManualEnding() {
        long duration = TimeUnit.MINUTES.toMillis(45);
        assertFalse(VodSkipPolicy.shouldSkipEnding(null, duration - 1000, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(historyWithEnding(0), duration - 1000, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(historyWithEnding(History.AUTO_SKIP), duration - 1000, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(historyWithEnding(90_000), duration - 1000, 0));
    }

    @Test
    public void oversizedStoredEndingIsClampedToLimit() {
        long duration = TimeUnit.MINUTES.toMillis(45);
        // Older builds let the +/- buttons store an ending longer than the
        // whole episode; that used to disable skipping entirely.
        History history = historyWithEnding(duration * 2);
        assertEquals(TimeUnit.MINUTES.toMillis(10), VodSkipPolicy.effectiveEndingMs(history, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(history, 0, duration));
        assertTrue(VodSkipPolicy.shouldSkipEnding(history, duration - TimeUnit.MINUTES.toMillis(10), duration));
    }

    @Test
    public void veryShortEpisodeEndingNeverCoversWholeEpisode() {
        long duration = TimeUnit.MINUTES.toMillis(2);
        History history = historyWithEnding(TimeUnit.MINUTES.toMillis(3));
        assertEquals(TimeUnit.MINUTES.toMillis(1), VodSkipPolicy.effectiveEndingMs(history, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(history, 0, duration));
        assertTrue(VodSkipPolicy.shouldSkipEnding(history, TimeUnit.MINUTES.toMillis(1), duration));
    }

    @Test
    public void shortEpisodeEndingClampedToThreeMinutes() {
        long duration = TimeUnit.MINUTES.toMillis(10);
        History history = historyWithEnding(TimeUnit.MINUTES.toMillis(9));
        assertEquals(TimeUnit.MINUTES.toMillis(3), VodSkipPolicy.effectiveEndingMs(history, duration));
        assertFalse(VodSkipPolicy.shouldSkipEnding(history, TimeUnit.MINUTES.toMillis(5), duration));
        assertTrue(VodSkipPolicy.shouldSkipEnding(history, TimeUnit.MINUTES.toMillis(7), duration));
    }
}
