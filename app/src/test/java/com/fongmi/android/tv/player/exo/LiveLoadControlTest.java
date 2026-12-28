package com.fongmi.android.tv.player.exo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;

import org.junit.Test;

public class LiveLoadControlTest {

    @Test
    public void liveBufferCapsStayInsidePlaylistWindow() {
        // Live HLS window measured 36-48s; caps must stay below it so the
        // player does not chase the live edge like the 50s Media3 default.
        assertEquals(15_000, LiveLoadControl.LIVE_MIN_BUFFER_MS);
        assertEquals(30_000, LiveLoadControl.LIVE_MAX_BUFFER_MS);
        assertTrue(LiveLoadControl.LIVE_MIN_BUFFER_MS < LiveLoadControl.LIVE_MAX_BUFFER_MS);
        assertTrue(LiveLoadControl.LIVE_MAX_BUFFER_MS < 36_000);
    }

    @Test
    public void jumpsWhenBehindEdgeByMoreThanHalfWindow() {
        // 42s window, default position 24s, playback fell back to 10s:
        // 32s behind the edge, more than half the window.
        assertTrue(LiveLoadControl.shouldJumpToLiveEdge(42_000, 10_000, 24_000));
        // Exactly half the window behind is not enough.
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(42_000, 21_000, 24_000));
        // Just past half jumps.
        assertTrue(LiveLoadControl.shouldJumpToLiveEdge(42_000, 20_999, 24_000));
    }

    @Test
    public void doesNotJumpAtOrAheadOfDefaultPosition() {
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(42_000, 24_000, 24_000));
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(42_000, 30_000, 24_000));
        // Near the edge, normal rebuffering recovers without a seek.
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(42_000, 36_000, 24_000));
    }

    @Test
    public void doesNotJumpForUnboundedOrInvalidWindows() {
        // FLV live reports an unset duration; never seek on those streams.
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(C.TIME_UNSET, 10_000, C.TIME_UNSET));
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(0, 0, 0));
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(42_000, C.TIME_UNSET, 24_000));
    }

    @Test
    public void jumpsWithUnsetDefaultPositionWhenFarBehind() {
        assertTrue(LiveLoadControl.shouldJumpToLiveEdge(36_000, 5_000, C.TIME_UNSET));
        assertFalse(LiveLoadControl.shouldJumpToLiveEdge(36_000, 30_000, C.TIME_UNSET));
    }
}
