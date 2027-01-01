package com.fongmi.android.tv.player.exo;

import android.app.ActivityManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DecoderMode;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.libass.LibassConfiguration;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.libass.LibassSubtitleController;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.source.preload.PreloadException;
import androidx.media3.exoplayer.source.preload.PreloadManagerListener;
import androidx.media3.exoplayer.text.SecondaryTextOutput;
import androidx.media3.exoplayer.text.SubtitleTranscriptSession;
import androidx.media3.exoplayer.trackselection.DecodeTrackSelector;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.SecondaryTextTrackSelector;
import androidx.media3.exoplayer.trackselection.TrackSelectionUtil;
import androidx.media3.exoplayer.trackselection.TrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.player.subtitle.AndroidFontConfig;
import com.fongmi.android.tv.player.subtitle.ExternalFont;
import com.fongmi.android.tv.player.subtitle.SubtitleFileContent;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class ExoPlayerSession {

    private static final String TAG = ExoPlayerSession.class.getSimpleName();
    private static final int MAX_PRELOAD_BUFFER_BYTES = 64 * 1024 * 1024;
    private static final int LIBASS_MAX_RENDER_PIXELS = 3840 * 2160;
    private static final int LIBASS_LOW_RAM_MAX_RENDER_PIXELS = 1920 * 1080;
    private static final int LIBASS_MAX_BITMAP_CACHE_SIZE_MB = 48;
    private static final int LIBASS_MAX_GLYPH_COUNT = 4096;
    private static final long PRELOAD_DURATION_MS = 10_000;

    private final DecoderManager decoderManager;
    private final LibassSubtitleController libassSubtitleController;
    private final LibassPlaybackSession libassPlaybackSession;
    private final SubtitleTranscriptSession subtitleTranscriptSession;
    private final DefaultPreloadManager preloadManager;
    private final AtomicReference<AudioPreloadPreference> preloadAudioPreference = new AtomicReference<>();
    private final List<EpisodeTrackSelector> trackSelectors = new ArrayList<>(2);
    private boolean audioPassThrough;
    private @DolbyVisionOutputPolicy.Mode int dolbyVisionOutputPolicy;
    private final boolean decoderPrewarmingEnabled;
    private final int motionFps;
    private final ExoPlayer player;

    @Nullable
    private PreloadRequest preloadRequest;

    ExoPlayerSession(AudioProcessor audioProcessor) {
        this.audioPassThrough = OutputSetting.isAudioPassThrough();
        this.dolbyVisionOutputPolicy = OutputSetting.getDolbyVisionOutputPolicy();
        this.motionFps = OutputSetting.getMotionFps();
        this.decoderPrewarmingEnabled = PreloadSetting.shouldPrewarmDecoder();
        DecoderMode audioMode = DecoderMode.fromCommonDecoderMode(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_AUDIO));
        DecoderMode videoMode = DecoderMode.fromCommonDecoderMode(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_VIDEO));
        this.decoderManager = new DecoderManager(audioMode, videoMode);
        TrackSelector.Factory decodeTrackSelectorFactory = context -> createTrackSelector();
        SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory = new SecondaryTextTrackSelector.Factory(decodeTrackSelectorFactory);
        SecondaryTextOutput secondaryTextOutput = new SecondaryTextOutput();
        this.libassPlaybackSession = createLibassPlaybackSession();
        this.subtitleTranscriptSession = new SubtitleTranscriptSession();
        this.subtitleTranscriptSession.setLoader(new SubtitleFileContent());
        DefaultPreloadManager.Builder builder = createPreloadManagerBuilder(audioProcessor, secondaryTextTrackSelectorFactory, secondaryTextOutput);
        this.preloadManager = builder.build();
        this.preloadManager.addListener(new PreloadListener());
        this.player = ExoUtil.buildPlayer(builder);
        this.subtitleTranscriptSession.setPlayer(player);
        this.decoderManager.attach(player);
        this.libassSubtitleController = new LibassSubtitleController(player, libassPlaybackSession, secondaryTextTrackSelectorFactory, secondaryTextOutput);
    }

    ExoPlayer player() {
        return player;
    }

    LibassPlaybackSession libassPlaybackSession() {
        return libassPlaybackSession;
    }

    SubtitleTranscriptSession subtitleTranscriptSession() {
        return subtitleTranscriptSession;
    }

    LibassSubtitleController libassSubtitleController() {
        return libassSubtitleController;
    }

    boolean hasSettingsChanged() {
        return hasPlaybackSettingsChanged() || decoderPrewarmingEnabled != PreloadSetting.shouldPrewarmDecoder();
    }

    boolean hasPlaybackSettingsChanged() {
        boolean outputChanged = isTunnelingEnabled() != OutputSetting.isTunnelingEnabled() || audioPassThrough != OutputSetting.isAudioPassThrough() || dolbyVisionOutputPolicy != OutputSetting.getDolbyVisionOutputPolicy();
        return outputChanged || motionFps != OutputSetting.getMotionFps();
    }

    void setDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int policy) {
        // Fork note (round 139 / v5.9.16): the live setters on DefaultPreloadManager
        // and ExoPlayer exist only in FongMi's prebuilt AARs, not in the public
        // Media3 source. Deliberately a no-op that leaves dolbyVisionOutputPolicy
        // untouched, so hasPlaybackSettingsChanged() keeps reporting the change and
        // the engine is rebuilt with the new policy (via the renderers factory, as
        // in 5.9.15) instead of the setting being silently dropped.
    }

    void setAudioPassThrough(boolean enabled) {
        // Fork note (round 139 / v5.9.16): same as setDolbyVisionOutputPolicy
        // above — no live API on the public build. Leave audioPassThrough
        // untouched so the engine rebuilds with the new setting (the audio sink
        // honours it at build time, see ExoUtil.buildAudioSink).
    }

    void setTunnelingEnabled(boolean enabled) {
        for (DecodeTrackSelector selector : trackSelectors) selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(enabled));
    }

    private boolean isTunnelingEnabled() {
        return ((DefaultTrackSelector.Parameters) player.getTrackSelectionParameters()).tunnelingEnabled;
    }

    private DecodeTrackSelector createTrackSelector() {
        EpisodeTrackSelector selector = new EpisodeTrackSelector();
        decoderManager.registerTrackSelector(selector);
        ExoUtil.configureTrackSelector(selector);
        trackSelectors.add(selector);
        return selector;
    }

    @Nullable
    DecoderMode decoderMode(@C.TrackType int trackType) {
        return switch (trackType) {
            case C.TRACK_TYPE_AUDIO -> decoderManager.getAudioMode();
            case C.TRACK_TYPE_VIDEO -> decoderManager.getVideoMode();
            default -> null;
        };
    }

    void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
        if (trackType != C.TRACK_TYPE_AUDIO && trackType != C.TRACK_TYPE_VIDEO) return;
        clearPreload();
        if (trackType == C.TRACK_TYPE_AUDIO) decoderManager.selectAudioDecoder(mode);
        else decoderManager.selectVideoDecoder(mode);
    }

    void preload(MediaItem mediaItem, long startPositionMs, Runnable onReady, Runnable onError) {
        PreloadRequest request = new PreloadRequest(mediaItem, Math.max(0, startPositionMs), onReady, onError);
        clearPreload();
        preloadAudioPreference.set(findAudioPreference(mediaItem));
        preloadRequest = request;
        libassPlaybackSession.setPreloadMediaItem(mediaItem);
        subtitleTranscriptSession.setPreloadMediaItem(mediaItem);
        preloadManager.add(request.mediaItem(), 0);
        preloadManager.invalidate();
    }

    void updatePreloadAudioPreference() {
        PreloadRequest request = preloadRequest;
        if (request == null) return;
        preloadAudioPreference.set(findAudioPreference(request.mediaItem()));
        preloadManager.invalidate();
        for (EpisodeTrackSelector selector : trackSelectors) selector.invalidateEpisodeSelection();
    }

    @Nullable
    private AudioPreloadPreference findAudioPreference(MediaItem mediaItem) {
        Track track = Track.find(mediaItem.mediaId).stream().filter(item -> item.getType() == C.TRACK_TYPE_AUDIO && !item.isSecondary()).findFirst().orElse(null);
        return track == null ? null : new AudioPreloadPreference(mediaItem.requestMetadata, track);
    }

    @Nullable
    MediaSource usePreloadedMediaSource(MediaItem mediaItem) {
        PreloadRequest request = preloadRequest;
        if (request != null && mediaItem.equals(request.mediaItem())) return preloadManager.getMediaSource(request.mediaItem());
        clearPreload();
        return null;
    }

    MediaSource createMediaSource(MediaItem mediaItem) {
        MediaSource preloaded = usePreloadedMediaSource(mediaItem);
        return preloaded != null ? preloaded
                : ExoMediaSourceFactory.supplier(libassPlaybackSession, subtitleTranscriptSession)
                .get().createMediaSource(mediaItem);
    }

    void clearPreload() {
        PreloadRequest request = preloadRequest;
        libassPlaybackSession.setPreloadMediaItem(null);
        subtitleTranscriptSession.setPreloadMediaItem(null);
        if (request == null) return;
        preloadRequest = null;
        preloadManager.remove(request.mediaItem());
    }

    void clearPreloadAudioPreference() {
        preloadAudioPreference.set(null);
    }

    void onTrackRestoreRequested() {
        AudioPreloadPreference preference = preloadAudioPreference.get();
        if (preference != null && preference.matches(player.getCurrentMediaItem())) {
            player.createMessage((type, payload) -> preloadAudioPreference.compareAndSet(preference, null)).send();
        }
    }

    void release() {
        preloadRequest = null;
        libassSubtitleController.close();
        subtitleTranscriptSession.close();
        preloadManager.release();
        decoderManager.detach();
        player.release();
        libassPlaybackSession.close();
    }

    long getPreloadStartPositionMs() {
        return preloadRequest == null ? 0 : preloadRequest.startPositionMs();
    }

    private DefaultPreloadManager.Builder createPreloadManagerBuilder(AudioProcessor audioProcessor, SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory, SecondaryTextOutput secondaryTextOutput) {
        return new DefaultPreloadManager.Builder(App.get(), ignored -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(getPreloadStartPositionMs(), PRELOAD_DURATION_MS)).setMediaSourceFactorySupplier(ExoMediaSourceFactory.supplier(libassPlaybackSession, subtitleTranscriptSession)).setRenderersFactory(ExoUtil.buildRenderersFactory(audioProcessor, secondaryTextOutput, libassPlaybackSession, decoderManager, motionFps, decoderPrewarmingEnabled)).setTrackSelectorFactory(secondaryTextTrackSelectorFactory).setLoadControl(ExoUtil.buildLoadControl(MAX_PRELOAD_BUFFER_BYTES));
    }

    private static LibassPlaybackSession createLibassPlaybackSession() {
        File fontConfig = AndroidFontConfig.prepare();
        String fontConfigPath = fontConfig != null && fontConfig.length() > 0 ? fontConfig.getAbsolutePath() : null;
        ExternalFont.Item font = SubtitleSetting.getFont();
        String fontFamily = font == null ? null : font.familyName();
        String fontsDirectory = ExternalFont.getDirectory().getAbsolutePath();
        LibassConfiguration configuration = new LibassConfiguration.Builder().setFontConfig(fontConfigPath).setFontsDirectory(fontsDirectory).setDefaultFontFamily(fontFamily).setMaximumRenderPixels(getMaximumLibassRenderPixels()).setMaximumGlyphCount(LIBASS_MAX_GLYPH_COUNT).setMaximumBitmapCacheSizeMb(LIBASS_MAX_BITMAP_CACHE_SIZE_MB).build();
        // Fork note (round 139 / v5.9.16): upstream 5380d11 calls the one-arg
        // LibassPlaybackSession(configuration) from its private Media3 build. The
        // public build only offers (configuration, enabled); libass has no
        // on/off toggle in this fork any more, so it is always enabled.
        return new LibassPlaybackSession(configuration, true);
    }

    private final class PreloadListener implements PreloadManagerListener {

        @Override
        public void onCompleted(@NonNull MediaItem mediaItem) {
            onPreloadReady(mediaItem);
        }

        @Override
        public void onPreloadPaused(@NonNull MediaItem mediaItem) {
            onPreloadReady(mediaItem);
        }

        private void onPreloadReady(MediaItem mediaItem) {
            PreloadRequest request = preloadRequest;
            if (request == null || !mediaItem.equals(request.mediaItem())) return;
            Log.d(TAG, "Preload ready");
            request.onReady().run();
        }

        @Override
        public void onError(PreloadException exception) {
            PreloadRequest request = preloadRequest;
            if (request == null || !exception.mediaItem.equals(request.mediaItem())) return;
            Log.w(TAG, "Preload failed", exception);
            clearPreload();
            request.onError().run();
        }
    }

    // Fork note (round 139 / v5.9.16): upstream 9713711 overrides
    // resolveParametersForSelection here so a preloaded next episode selects the
    // audio track the user chose for it. That hook exists only in FongMi's
    // private DefaultTrackSelector (prebuilt AARs) — the public Media3 source has
    // no such method, and the selection flow passes no period/timeline the app
    // could use to reimplement it. The override is therefore omitted: the
    // preload may start on the default audio track, and the chosen track is
    // still restored at playback time via onTrackRestoreRequested() /
    // TrackUtil, exactly as 5.9.15 behaved.
    private final class EpisodeTrackSelector extends DecodeTrackSelector {

        EpisodeTrackSelector() {
            super(App.get());
        }

        void invalidateEpisodeSelection() {
            invalidate(null);
        }
    }

    private record AudioPreloadPreference(MediaItem.RequestMetadata requestMetadata, Track track) {

        boolean matches(@Nullable MediaItem mediaItem) {
            return mediaItem != null && mediaItem.requestMetadata == requestMetadata;
        }
    }

    private record PreloadRequest(MediaItem mediaItem, long startPositionMs, Runnable onReady, Runnable onError) {
    }


    private static int getMaximumLibassRenderPixels() {
        ActivityManager manager = App.get().getSystemService(ActivityManager.class);
        return manager != null && manager.isLowRamDevice() ? LIBASS_LOW_RAM_MAX_RENDER_PIXELS : LIBASS_MAX_RENDER_PIXELS;
    }
}
