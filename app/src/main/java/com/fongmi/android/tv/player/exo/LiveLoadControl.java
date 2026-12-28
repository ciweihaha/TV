package com.fongmi.android.tv.player.exo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.Allocator;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

import com.fongmi.android.tv.setting.PlayerSetting;

/**
 * LoadControl that caps live streaming buffers below the HLS window size.
 *
 * <p>The player engine is reused across live and VOD playback, so the buffer
 * durations cannot be chosen once at build time. This wrapper delegates to a
 * live configuration (min 15s / max 30s) when the timeline is live and to the
 * regular configuration (Media3 defaults scaled by the user's buffer setting)
 * otherwise. Both delegates share one allocator so switching between live and
 * VOD never changes the allocator handed to renderers and media sources.
 *
 * <p>Rationale (2026-12-27 live stutter probe): the live playlist window is
 * 36-48s, while the Media3 default min/max buffer is 50s. The player then
 * keeps trying to buffer past the live edge and rebuffers whenever ticket
 * fetching or the upstream stalls. 15s/30s keeps a cushion inside the window
 * without chasing the edge. Playback start (2.5s) and after-rebuffer (5s)
 * thresholds stay at the Media3 defaults.
 */
public final class LiveLoadControl implements LoadControl {

    static final int LIVE_MIN_BUFFER_MS = 15_000;
    static final int LIVE_MAX_BUFFER_MS = 30_000;

    private final DefaultLoadControl normal;
    private final DefaultLoadControl live;
    private final Timeline.Window window = new Timeline.Window();

    LiveLoadControl(int maxPreloadBufferBytes) {
        int buffer = PlayerSetting.getBuffer();
        DefaultAllocator allocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        normal = new DefaultLoadControl.Builder()
                .setAllocator(allocator)
                .setBufferDurationsMsForStreaming(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                .setBufferDurationsMsForLocalPlayback(DefaultLoadControl.DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS)
                .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, maxPreloadBufferBytes)
                .build();
        live = new DefaultLoadControl.Builder()
                .setAllocator(allocator)
                .setBufferDurationsMsForStreaming(LIVE_MIN_BUFFER_MS, LIVE_MAX_BUFFER_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                .setBufferDurationsMsForLocalPlayback(DefaultLoadControl.DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS)
                .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, maxPreloadBufferBytes)
                .build();
    }

    /**
     * Whether a rebuffering live player should jump back to the live edge
     * instead of chasing stale segments: it has fallen behind the edge by
     * more than half the window and is still behind the default position.
     * Non-seekable or unbounded live streams (e.g. FLV) report an unset
     * duration and never jump.
     */
    public static boolean shouldJumpToLiveEdge(long windowDurationMs, long positionMs, long defaultPositionMs) {
        if (windowDurationMs <= 0 || positionMs < 0) return false;
        if (defaultPositionMs != C.TIME_UNSET && positionMs >= defaultPositionMs) return false;
        return windowDurationMs - positionMs > windowDurationMs / 2;
    }

    private LoadControl delegate(@NonNull Parameters parameters) {
        // Preloading only ever targets the next VOD episode; live playback is
        // excluded from preload by PlayerManager.canPreloadNext().
        if (PlayerId.PRELOAD.equals(parameters.playerId)) return normal;
        return isLive(parameters.timeline) ? live : normal;
    }

    private boolean isLive(@Nullable Timeline timeline) {
        if (timeline == null) return false;
        for (int i = 0; i < timeline.getWindowCount(); i++) {
            if (timeline.getWindow(i, window).isLive()) return true;
        }
        return false;
    }

    @NonNull
    @Override
    public Allocator getAllocator(@NonNull PlayerId playerId) {
        return normal.getAllocator(playerId);
    }

    @Override
    public void onPrepared(@NonNull PlayerId playerId) {
        normal.onPrepared(playerId);
        live.onPrepared(playerId);
    }

    @Override
    public void onTracksSelected(@NonNull Parameters parameters, @NonNull TrackGroupArray trackGroups, @NonNull ExoTrackSelection[] trackSelections) {
        delegate(parameters).onTracksSelected(parameters, trackGroups, trackSelections);
    }

    @Override
    public void onStopped(@NonNull PlayerId playerId) {
        normal.onStopped(playerId);
        live.onStopped(playerId);
    }

    @Override
    public void onReleased(@NonNull PlayerId playerId) {
        normal.onReleased(playerId);
        live.onReleased(playerId);
    }

    @Override
    public boolean shouldContinueLoading(@NonNull Parameters parameters) {
        return delegate(parameters).shouldContinueLoading(parameters);
    }

    @Override
    public boolean shouldContinuePreloading(@NonNull PlayerId playerId, @NonNull Timeline timeline, @NonNull MediaSource.MediaPeriodId mediaPeriodId, long bufferedDurationUs) {
        return normal.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs);
    }

    @Override
    public boolean shouldStartPlayback(@NonNull Parameters parameters) {
        return delegate(parameters).shouldStartPlayback(parameters);
    }

    @Override
    public long getBackBufferDurationUs(@NonNull PlayerId playerId) {
        return normal.getBackBufferDurationUs(playerId);
    }

    @Override
    public boolean retainBackBufferFromKeyframe(@NonNull PlayerId playerId) {
        return normal.retainBackBufferFromKeyframe(playerId);
    }
}
