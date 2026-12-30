package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;
import androidx.media3.common.MediaMetadata;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.SkipSegment;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.playback.PlaybackResult;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.SourceUrl;
import com.github.catvod.utils.Task;
import com.github.catvod.utils.Trans;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class VodPlaybackController {

    private static final String PUSH_PREFIX = "push://";
    private static final String SEARCH_PREFIX = "msearch:";

    private final VodPlaybackHost host;
    private final VodDataSource dataSource;
    private final VodPlaybackState state;
    private final VodHistoryPolicy historyPolicy;
    private final VodFallbackPolicy fallbackPolicy;
    private final VodPreloader preloader;
    private History lastHistory;
    private SkipSegment activeSkip;
    private boolean manualEndingTriggered;

    public VodPlaybackController(VodPlaybackHost host, VodDataSource dataSource, VodPlaybackState state) {
        this.host = host;
        this.dataSource = dataSource;
        this.state = state;
        this.historyPolicy = new VodHistoryPolicy();
        this.fallbackPolicy = new VodFallbackPolicy(this, state, host, dataSource);
        this.preloader = new VodPreloader(host, dataSource, state);
    }

    public void reset() {
        dataSource.cancelContent();
        preloader.clear();
        state.reset();
        clearSkipState();
    }

    private void clearSkipState() {
        activeSkip = null;
        manualEndingTriggered = false;
    }

    public void checkId() {
        String id = resolveVodId();
        if (id.isEmpty() || id.startsWith(SEARCH_PREFIX)) detailEmpty();
        else if (!state.isDetailRequested(host.getVodKey(), id)) requestDetail();
    }

    private String resolveVodId() {
        String id = host.getVodId();
        if (!Source.isPush(id)) return id;
        host.usePushId(id);
        return host.getVodId();
    }

    public void requestDetail() {
        String key = host.getVodKey();
        String id = host.getVodId();
        state.setDetailRequest(key, id);
        state.setBuiltin(SiteApi.PUSH.equals(key) && Source.isBuiltin(id));
        dataSource.detailContent(key, id, state.isBuiltin());
    }

    public void onDetailResult(VodDetailResult detail) {
        if (detail == null || !detail.matches(host.getVodKey(), host.getVodId())) return;
        Result result = detail.result();
        if (result.getList().isEmpty()) {
            detailEmpty();
            // 失败要让用户看见：有报错信息就显示它，没有（纯超时/断网）就显示通用加载失败；
            // 再走宿主的错误重试入口（详情页留住，不退出）。
            String msg = result.hasMsg() ? result.getMsg() : ResUtil.getString(R.string.error_load_failed);
            host.showDetailMessage(msg);
            host.onDetailFailed(msg);
        } else {
            detailLoaded(result.getVod(), detail.history());
            host.showDetailMessage(result.getMsg());
        }
    }

    private void updateVod(Vod item) {
        History history = state.getHistory();
        if (history == null) return;
        replaceVodId(history, item.getId());
        mergeFlags(item.getFlags());
        if (!item.getName().isEmpty()) item.checkName(history.getVodName());
        updateHistory(history, item);
        host.renderVodUpdate(item);
        publishActivePlaybackMetadata();
    }

    private void updateHistory(History history, Vod item) {
        String pic = item.getPic();
        String name = item.getName();
        boolean hasPic = !pic.isEmpty();
        boolean hasName = !name.isEmpty();
        if (hasPic) history.setVodPic(pic);
        if (hasName) history.setVodName(name);
        if (hasName || hasPic) historyPolicy.saveCurrent(history);
    }

    private void publishActivePlaybackMetadata() {
        Episode episode = findEpisode(state.getActiveRequest());
        if (episode != null) publishPlaybackMetadata(episode);
    }

    private void replaceVodId(History history, String id) {
        if (id.isEmpty()) return;
        if (Source.isPush(host.getVodId()) && !Source.isPush(id)) id = PUSH_PREFIX + id;
        if (id.equals(host.getVodId())) return;
        String oldKey = host.getHistoryKey();
        preloader.clear();
        host.setVodId(id);
        String newKey = host.getHistoryKey();
        int cid = history.getCid();
        Task.executeSerial(() -> {
            History.delete(cid, oldKey);
            Keep.replace(oldKey, newKey);
        });
        history.setKey(newKey);
    }

    public void onPlaybackResult(PlaybackResult<VodPlayRequest> playback) {
        if (playback == null || playback.result() == null || cannotApply(playback)) return;
        applyPlaybackResult(playback.result(), playback.request());
    }

    public boolean isCurrentResult(Result result) {
        return !host.isHostFinishing() && state.getPendingRequest() == null && state.getQuality() == result;
    }

    private boolean redirectPush(Result result) {
        if (result.hasMsg() || !Source.isPush(result.getUrl().v())) return false;
        redirectPush(result.getUrl().v());
        return true;
    }

    public void redirectPush(String url) {
        String target = url.substring(PUSH_PREFIX.length());
        dataSource.cancelContent();
        preloader.clear();
        state.clearPlayRequest();
        String id = host.getVodId();
        boolean sameVideo = SiteApi.PUSH.equals(host.getVodKey()) && Source.isPush(id) && id.substring(PUSH_PREFIX.length()).equals(target);
        if (target.isEmpty() || sameVideo) playbackError(ResUtil.getString(R.string.error_play_url));
        else host.openPush(target);
    }

    private void applyPlaybackResult(Result result, VodPlayRequest request) {
        Episode episode = findEpisode(request);
        if (episode == null) return;
        result.getUrl().set(request.getQualityPosition());
        if (redirectPush(result)) return;
        if (!result.getResolvedEpisodes().isEmpty()) {
            resolveEpisodes(result, request);
            return;
        }
        long position = requestedStartPositionMs(result, request);
        applyPlaybackState(result, request, position);
        renderPlaybackResult(result, episode);
        startPlayback(result, position == C.TIME_UNSET ? startPositionMs() : position, episode);
        preloader.update(result);
    }

    private void resolveEpisodes(Result result, VodPlayRequest request) {
        updateResolvedVod(result);
        Flag flag = state.findFlag(host.getVodKey(), request);
        // The user may have switched episode/flag while the resolve was in
        // flight: a missing flag or history means this result is stale,
        // not a reason to crash the player.
        if (flag == null || state.getHistory() == null) return;
        Episode selected = updateResolvedEpisodes(flag, request.getId(), result.getResolvedEpisodes());
        if (selected == null) return;
        selectResolvedEpisode(flag, selected);
        requestResolvedPlayback(flag, selected, result, request);
    }

    private void updateResolvedVod(Result result) {
        if (result.getList().isEmpty()) return;
        updateVod(result.getVod());
        result.setList(List.of());
    }

    private Episode updateResolvedEpisodes(Flag flag, String id, List<Episode> items) {
        List<Episode> episodes = new ArrayList<>(items);
        if (episodes.isEmpty()) return null;
        Episode selected = episodes.stream().filter(Episode::isSelected).findFirst().orElse(episodes.get(0));
        History history = state.getHistory();
        if (history != null && history.isRevSort()) Collections.reverse(episodes);
        if (!replaceResolvedEpisodes(flag, SourceUrl.original(id), episodes)) return null;
        return selected;
    }

    private void requestResolvedPlayback(Flag flag, Episode episode, Result result, VodPlayRequest request) {
        VodPlayRequest next = request.withEpisode(episode);
        state.setPendingRequest(next);
        host.renderEpisodes(flag.getEpisodes());
        host.renderEpisodeSelection(episode);
        dataSource.resolveContent(next, result);
        host.onPlaybackRequested();
    }

    private void selectResolvedEpisode(Flag flag, Episode episode) {
        flag.toggle(true, episode);
        preloader.clear();
        History history = state.getHistory();
        long position = history.getPosition();
        long duration = history.getDuration();
        historyPolicy.updateEpisode(history, flag, episode);
        history.setPosition(position);
        history.setDuration(duration);
    }

    private boolean replaceResolvedEpisodes(Flag flag, String id, List<Episode> episodes) {
        List<Episode> current = flag.getEpisodes();
        int position = -1;
        for (int i = current.size() - 1; i >= 0; i--) {
            if (!SourceUrl.original(current.get(i).getUrl()).equals(id)) continue;
            position = i;
            current.remove(i);
        }
        // The source episode vanished while resolving (the user switched
        // away mid-resolve): abort the resolve instead of crashing.
        if (position < 0) return false;
        current.addAll(position, episodes);
        return true;
    }

    private void renderPlaybackResult(Result result, Episode episode) {
        History history = state.getHistory();
        host.renderUseParse(state.isUseParse());
        host.renderQuality(result, result.getUrl().isMulti());
        if (result.hasDesc()) host.renderDescription(result.getDesc());
        host.renderArtwork(VodPlaybackMedia.artwork(history, result));
        host.loadDanmaku(result, history, episode);
    }

    private long requestedStartPositionMs(Result result, VodPlayRequest request) {
        if (request.isReplay()) return Math.max(0, VodSkipPolicy.startPositionMs(state.getHistory(), result, C.TIME_UNSET));
        return request.getStartPositionMs();
    }

    private void applyPlaybackState(Result result, VodPlayRequest request, long startPositionMs) {
        clearSkipState();
        state.setQuality(result);
        state.setPlayingRequest(request);
        state.setUseParse(result.isUseParse());
        state.setQualityPosition(request.getQualityPosition());
        History history = state.getHistory();
        if (history != null) {
            if (startPositionMs != C.TIME_UNSET) history.setPosition(startPositionMs);
            else if (result.hasPosition()) history.setPosition(result.getPosition());
        }
        if (!result.getList().isEmpty()) updateVod(result.getVod());
    }

    private void startPlayback(Result result, long startPositionMs, Episode episode) {
        MediaMetadata metadata = publishPlaybackMetadata(episode);
        host.setPlaybackEnding(state.getHistory() == null ? 0 : state.getHistory().getEnding());
        host.startPlayback(result, state.isUseParse(), startPositionMs, metadata);
    }

    public void onSearchResult(Result result) {
        fallbackPolicy.onSearchResult(result);
    }

    public void selectFlag(Flag item) {
        selectFlag(item, false);
    }

    private void selectFlag(Flag item, boolean force) {
        if (!state.hasFlags()) return;
        Flag selected = resolveFlag(item);
        if (!force && selected.isSelected()) return;
        preloader.clear();
        bindFlag(selected);
        seamless(selected);
    }

    private void bindFlag(Flag selected) {
        for (Flag flag : state.getFlags()) flag.setSelected(selected);
        host.renderFlagSelection(selected);
        host.renderEpisodes(selected.getEpisodes());
        host.renderQualityVisible(false);
    }

    public void selectEpisode(Episode item) {
        if (!state.hasFlags()) return;
        boolean explicit = !host.getVodPlayId().isEmpty();
        if (explicit) host.clearVodPlayId();
        if (preloader.seek(item)) return;
        saveCurrentHistory();
        Flag selected = state.getFlag();
        for (Flag flag : state.getFlags()) flag.toggle(flag == selected, item);
        historyPolicy.updateEpisode(state.getHistory(), selected, item, explicit);
        host.renderEpisodeSelection(item);
        playEpisode(item);
    }

    public void onPreloadError(VodPlayRequest request) {
        preloader.onError(request);
    }

    public void onPreloadTransition(VodPlayRequest request, long oldPositionMs, long oldDurationMs) {
        VodPlaybackState.PreloadEntry preload = state.getPreload();
        if (preload == null || preload.isPending() || preload.request() != request) return;
        Flag selected = state.findFlag(host.getVodKey(), request);
        Episode episode = state.findEpisode(host.getVodKey(), selected, request);
        if (episode == null) return;
        saveHistory(false, System.currentTimeMillis(), oldPositionMs, oldDurationMs);
        state.consumePreload(host.getVodKey(), selected, episode);
        for (Flag flag : state.getFlags()) flag.toggle(flag == selected, episode);
        historyPolicy.updateEpisode(state.getHistory(), selected, episode);
        host.renderEpisodeSelection(episode);
        applyPlaybackState(preload.result(), request, requestedStartPositionMs(preload.result(), request));
        renderPlaybackResult(preload.result(), episode);
        publishPlaybackMetadata(episode);
        preloader.update(preload.result());
    }

    private void playEpisode(Episode item) {
        VodPlaybackState.PreloadEntry preload = preloader.consume(item);
        host.stopPlaybackForRefresh();
        if (preload == null) {
            requestSelectedEpisode();
            return;
        }
        applyPlaybackResult(preload.result(), preload.request());
    }

    public void selectQuality(Result result) {
        if (!state.hasEpisode()) return;
        if (redirectPush(result)) return;
        long position = host.getPlayerPosition();
        saveCurrentHistory();
        state.setQualityPosition(result.getUrl().getPosition());
        preloader.clear();
        host.stopPlaybackForRefresh();
        requestPlayer(state.getFlag(), state.getEpisode(), position);
    }

    public void selectParse(Parse item) {
        VodConfig.get().setParse(item);
        refresh();
    }

    private void mergeFlags(List<Flag> items) {
        if (items.isEmpty()) return;
        if (state.hasFlags()) {
            Flag activated = state.getFlag();
            for (Flag item : items) mergeFlag(activated, item);
        } else {
            state.setFlags(items);
        }
        host.renderFlags(state.getFlags());
    }

    public void selectSource(Vod item) {
        switchSource(item, false);
    }

    void fallbackSource(Vod item) {
        switchSource(item, true);
    }

    private void switchSource(Vod item, boolean autoFallback) {
        state.setAutoFallback(autoFallback);
        saveCurrentHistory();
        preloader.clear();
        state.clearPlayRequest();
        host.prepareSource(item);
        requestDetail();
    }

    public void search(String keyword) {
        fallbackPolicy.search(keyword, false);
    }

    public void manualSwitchSource() {
        fallbackPolicy.manualSwitchSource();
    }

    public void playbackError(String msg) {
        if (state.getPendingRequest() != null) return;
        // Last episode already inside the ending (credits) zone: a tail
        // segment error here must not fall back to another line/source and
        // re-parse; the episode is effectively finished, return to list.
        if (isLastEpisode() && VodSkipPolicy.shouldSkipEnding(state.getHistory(), host.getPlayerPosition(), host.getPlayerDuration())) {
            host.finishVod();
            return;
        }
        preloader.clear();
        if (isResolvedPlayback()) cancelResolvedPlayback();
        host.resetPlaybackForError(msg);
        fallbackPolicy.playbackError();
    }

    private boolean isResolvedPlayback() {
        History history = state.getHistory();
        return history != null && SourceUrl.isResolved(history.getEpisodeUrl());
    }

    private void cancelResolvedPlayback() {
        dataSource.cancelContent();
        state.clearPlayRequest();
        Source.get().exit();
    }

    public void playbackEnded() {
        if (state.getPendingRequest() != null) return;
        // Last episode / movie finished (natural STATE_ENDED or the ending
        // marker via finishPlaybackAtEnding): return to the detail/episode
        // list instead of staying on the player with a "no next" toast.
        // getRelativeEpisode clamps at the boundary, so nextEpisode would
        // re-select the current episode; never parse a next episode here.
        if (isLastEpisode()) {
            host.finishVod();
            return;
        }
        nextEpisode(true);
    }

    private boolean isLastEpisode() {
        if (!state.hasEpisode()) return false;
        boolean reversed = state.getHistory() != null && state.getHistory().isRevPlay();
        return !state.hasRelativeEpisode(reversed ? -1 : 1);
    }

    private boolean isPlaybackResolutionFailed() {
        Result result = state.getQuality();
        return result.hasMsg() && result.getUrl().isEmpty();
    }

    public void replay() {
        History history = state.getHistory();
        if (history != null) history.setPosition(C.TIME_UNSET);
        if (isResolvedPlayback() || isPlaybackResolutionFailed() || host.isPlayerEmpty()) reloadForReplay();
        else host.replay(openingPositionMs());
    }

    public void refresh() {
        saveCurrentHistory();
        reloadPlayback();
    }

    private void reloadPlayback() {
        preloader.clear();
        host.stopPlaybackForRefresh();
        restorePlaybackSelection(state.getPlayingRequest());
        requestSelectedEpisode();
    }

    private void reloadForReplay() {
        preloader.clear();
        host.stopPlaybackForRefresh();
        restorePlaybackSelection(state.getPlayingRequest());
        History history = state.getHistory();
        if (state.hasFlags() && history != null && SourceUrl.isResolved(history.getEpisodeUrl())) {
            VodPlayRequest request = VodPlayRequest.create(host.getVodKey(), history.getFlag(), history.getEpisode());
            if (restorePlaybackSelection(request)) requestPlayer(state.getFlag(), state.getEpisode(), request.asReplay());
            else showMissingEpisode(history, R.string.error_episode_missing);
        } else if (state.hasEpisode()) {
            VodPlayRequest request = VodPlayRequest.create(host.getVodKey(), state.getFlag(), state.getEpisode());
            requestPlayer(state.getFlag(), state.getEpisode(), request.asReplay());
        }
    }

    public void onPlaybackServiceReady() {
        MediaMetadata metadata = state.getPlaybackMetadata();
        if (metadata != null) host.renderPlaybackMetadata(metadata);
        VodPlayRequest request = state.getPlayingRequest();
        if (request == null) return;
        if (host.hasPlaybackSession()) {
            if (state.getPreload() == null) preloader.update(state.getQuality());
            return;
        }
        restorePlaybackSelection(request);
        requestSelectedEpisode();
    }

    private void requestSelectedEpisode() {
        History history = state.getHistory();
        if (state.hasFlags() && history != null && SourceUrl.isResolved(history.getEpisodeUrl())) requestSavedEpisode(history);
        else if (state.hasEpisode()) requestPlayer(state.getFlag(), state.getEpisode(), C.TIME_UNSET);
    }

    public void nextEpisode(boolean notify) {
        boolean reversed = state.getHistory() != null && state.getHistory().isRevPlay();
        moveEpisode(reversed ? -1 : 1, notify, reversed);
    }

    public void prevEpisode(boolean notify) {
        boolean reversed = state.getHistory() != null && state.getHistory().isRevPlay();
        moveEpisode(reversed ? 1 : -1, notify, reversed);
    }

    private void moveEpisode(int offset, boolean notify, boolean reversed) {
        if (!state.hasEpisode()) return;
        Episode item = state.getRelativeEpisode(offset);
        if (item == null) return;
        if (!item.isSelected()) selectEpisode(item);
        else if (notify && offset > 0) host.showNoNext(reversed);
        else if (notify) host.showNoPrev(reversed);
    }

    public void reverseEpisode(boolean scroll) {
        if (!state.hasFlags()) return;
        for (Flag flag : state.getFlags()) reverseEpisodes(flag);
        host.renderReverseEpisodes(state.getFlag().getEpisodes(), scroll);
        if (state.getPlayingRequest() != null) preloader.update(state.getQuality());
    }

    private void reverseEpisodes(Flag flag) {
        List<Episode> episodes = flag.getEpisodes();
        int position = flag.getPosition();
        Collections.reverse(episodes);
        if (position >= 0 && position < episodes.size()) flag.setPosition(episodes.size() - position - 1);
    }

    private void saveCurrentHistory() {
        if (state.getPlayingRequest() == null || !host.canTrackPlaybackProgress()) historyPolicy.save(currentHistory());
        else saveHistory(false, System.currentTimeMillis(), host.getPlayerPosition(), host.getPlayerDuration());
    }

    public void saveHistory(boolean exit, long time, long position, long duration) {
        History history = exit ? historyForExit() : currentHistory();
        if (host.isLivePlayback()) historyPolicy.saveVisit(history, exit, time);
        else if (host.isIsoNavigationPlayback()) historyPolicy.saveDiscVisit(history, exit, time);
        else historyPolicy.saveProgress(history, exit, time, position, duration);
    }

    public void onPlayingChanged(boolean playing) {
        preloader.onPlayingChanged(playing);
    }

    public void onPlaybackSeek() {
        preloader.onPlayingChanged(host.isPlayerPlaying());
    }

    public void onTimeChanged(long time, long position, long duration) {
        VodPlayRequest request = state.getPlayingRequest();
        if (request == null) return;
        preloader.onTimeChanged();
        History history = currentHistory();
        host.setPlaybackEnding(duration > 0 ? VodSkipPolicy.effectiveEndingMs(history, duration) : history == null ? 0 : history.getEnding());
        historyPolicy.updateProgress(history, time, position, duration);
        if (VodSkipPolicy.shouldSkipEnding(history, position, duration)) {
            skipEnding(history, duration, request);
            return;
        }
        manualEndingTriggered = false;
        skipSegment(history, position, duration, request);
    }

    private void skipEnding(History history, long duration, VodPlayRequest request) {
        // Do not defer to the player's end-trim alone: the trim only clips the
        // timeline for single-period known-duration sources, and a clipped
        // timeline does not always deliver STATE_ENDED (e.g. setting the
        // ending while already inside the credits, multi-period HLS, MPV).
        // The manual jump is the reliable path; if the trim already advanced
        // to the preloaded next episode, the playing request has changed and
        // this tick belongs to the new episode, whose position is outside
        // the ending zone, so no double skip occurs.
        if (!manualEndingTriggered) {
            boolean triggered = skipToEnd(history, duration);
            if (state.getPlayingRequest() == request) manualEndingTriggered = triggered;
        }
    }

    private void skipSegment(History history, long position, long duration, VodPlayRequest request) {
        SkipSegment segment = VodSkipPolicy.activeSegment(history, state.getQuality(), position);
        if (segment == null) {
            activeSkip = null;
            return;
        }
        if (segment == activeSkip) return;
        if (!segment.isToEnd()) {
            activeSkip = segment;
            host.seekPlayback(segment.getEnd());
            return;
        }
        if (skipToEnd(history, duration) && state.getPlayingRequest() == request) activeSkip = segment;
    }

    private boolean skipToEnd(History history, long duration) {
        if (!state.hasEpisode()) return false;
        boolean reversed = history != null && history.isRevPlay();
        Episode relative = state.getRelativeEpisode(reversed ? -1 : 1);
        if (relative == null || !state.hasRelativeEpisode(reversed ? -1 : 1)) {
            // Last episode / movie (getRelativeEpisode clamps to the current
            // episode at the boundary, so it never returns null there):
            // finish directly instead of seeking to the exact duration,
            // which can land in broken tail segments and timeout without
            // ever delivering STATE_ENDED.
            if (duration <= 0) return false;
            host.finishPlaybackAtEnding(duration);
            return true;
        }
        if (!relative.isSelected()) {
            nextEpisode(false);
            return true;
        }
        if (duration <= 0) return false;
        host.seekPlayback(duration);
        return true;
    }

    public long startPositionMs() {
        History history = state.getHistory();
        // Reopening a finished last episode/movie: the saved position sits
        // in the ending zone (or at duration), which would instantly end
        // playback again. Restart from the opening instead.
        if (history != null && isLastEpisode() && history.getDuration() > 0 && history.getPosition() >= 0
                && history.getPosition() >= history.getDuration() - Math.max(VodSkipPolicy.effectiveEndingMs(history, history.getDuration()), 1000)) {
            return openingPositionMs();
        }
        return VodSkipPolicy.startPositionMs(history, state.getQuality(), history == null ? C.TIME_UNSET : history.getPosition());
    }

    public long openingPositionMs() {
        return Math.max(0, VodSkipPolicy.startPositionMs(state.getHistory(), state.getQuality(), C.TIME_UNSET));
    }

    private History currentHistory() {
        History history = state.getHistory();
        if (history != null) lastHistory = history;
        return history;
    }

    private History historyForExit() {
        History history = currentHistory();
        return history == null ? lastHistory : history;
    }

    public void onPreloadResult(PlaybackResult<VodPlayRequest> preload) {
        preloader.onResult(preload);
    }

    public void setOpening(long opening) {
        if (state.getHistory() != null) state.getHistory().setOpening(opening);
        activeSkip = null;
        preloader.onOpeningChanged();
    }

    public void setEnding(long ending) {
        if (state.getHistory() != null) state.getHistory().setEnding(ending);
        clearSkipState();
        host.setPlaybackEnding(ending);
    }

    public void setScale(int scale) {
        if (state.getHistory() != null) state.getHistory().setScale(scale);
    }

    public void setSpeed(float speed) {
        History history = state.getHistory();
        if (history == null || !host.getHistoryKey().equals(history.getKey()) || history.getSpeed() == speed) return;
        history.setSpeed(speed);
        historyPolicy.saveCurrent(history);
    }

    public void setRevSort(boolean revSort) {
        if (state.getHistory() != null) state.getHistory().setRevSort(revSort);
    }

    public void setRevPlay(boolean revPlay) {
        if (state.getHistory() != null) state.getHistory().setRevPlay(revPlay);
        if (state.getPlayingRequest() != null) preloader.update(state.getQuality());
    }

    private void detailEmpty() {
        if (!host.getVodPlayId().isEmpty()) {
            showMissingEpisode(state.getHistory(), R.string.error_episode_not_found);
            return;
        }
        // 详情加载失败（超时/断网/爬虫加载失败）不再直接退出页面：以前有报错信息
        // 或来自收藏时直接 finish，慢网下爬虫加载失败也会触发，详情页转半天后
        // 无声退出。改成留在详情页显示错误（见 onDetailResult 的 onDetailFailed），
        // 用户可点错误提示重新加载、按换源试其他源，或按返回离开。
        String name = host.getVodName();
        if (name.isEmpty()) {
            host.renderEmptyDetail();
        } else {
            host.renderFallbackName(name);
            host.onDetailFallbackScheduled();
            fallbackPolicy.emptyDetail();
        }
    }

    private void detailLoaded(Vod item, History preloaded) {
        VodPlayRequest activeRequest = state.getActiveRequest();
        History history = applyDetail(item, preloaded);
        if (state.hasFlags()) restoreDetail(activeRequest, history);
        else if (!host.getVodPlayId().isEmpty()) showMissingEpisode(history, R.string.error_episode_not_found);
        else fallbackPolicy.emptyFlag();
    }

    private History applyDetail(Vod item, History preloaded) {
        item.checkPic(host.getVodPic());
        item.checkName(host.getVodName());
        List<Flag> flags = item.getFlags();
        if (host.getVodPlayId().isEmpty()) for (Flag flag : flags) restoreExpandedEpisodes(flag);
        state.setFlags(flags);
        History history = findHistory(item, preloaded);
        state.setHistory(history);
        restoreSavedEpisode(history);
        lastHistory = history;
        host.renderDetail(item, history);
        host.renderFlags(flags);
        host.renderHistory(history);
        host.onDetailFallbackCancelled();
        return history;
    }

    private History findHistory(Vod item, History preloaded) {
        String key = host.getHistoryKey();
        History history = host.takeCastHistory();
        History current = state.getHistory();
        if (history == null && current != null && key.equals(current.getKey())) history = current;
        if (history == null && preloaded != null && key.equals(preloaded.getKey())) history = preloaded;
        String mark = host.getVodPlayId().isEmpty() ? host.getVodMark() : "";
        return historyPolicy.findOrCreate(key, mark, item, history);
    }

    private void restoreExpandedEpisodes(Flag flag) {
        Flag previous = findFlag(flag);
        if (previous == null || previous == flag) return;
        Map<String, List<Episode>> resolved = new HashMap<>();
        for (Episode episode : previous.getEpisodes()) {
            if (!SourceUrl.isResolved(episode.getUrl())) continue;
            resolved.computeIfAbsent(SourceUrl.original(episode.getUrl()), k -> new ArrayList<>()).add(episode);
        }
        for (int i = flag.getEpisodes().size() - 1; i >= 0; i--) restoreExpandedEpisode(flag, resolved, i);
    }

    private void restoreExpandedEpisode(Flag flag, Map<String, List<Episode>> resolved, int position) {
        String id = flag.getEpisodes().get(position).getUrl();
        if (SourceUrl.isResolved(id)) return;
        List<Episode> episodes = resolved.get(id);
        if (episodes == null || episodes.isEmpty()) return;
        List<Episode> insert = episodes;
        if (state.getHistory() != null && state.getHistory().isRevSort()) {
            insert = new ArrayList<>(episodes);
            Collections.reverse(insert);
        }
        flag.getEpisodes().remove(position);
        flag.getEpisodes().addAll(position, insert);
    }

    private void restoreSavedEpisode(History history) {
        if (!host.getVodPlayId().isEmpty() || !host.getVodMark().isEmpty()) return;
        String saved = history.getEpisodeUrl();
        Flag flag = state.getFlags().stream().filter(item -> item.getFlag().equals(history.getVodFlag())).findFirst().orElse(null);
        if (flag == null) return;
        for (int i = 0; i < flag.getEpisodes().size(); i++) if (restoreResolvedSelection(flag, history, saved, i)) return;
    }

    private boolean restoreResolvedSelection(Flag flag, History history, String saved, int position) {
        Episode episode = flag.getEpisodes().get(position);
        String selected = SourceUrl.restore(saved, episode.getUrl());
        if (selected == null) return false;
        history.setEpisodeUrl(selected);
        flag.getEpisodes().set(position, Episode.create(history.getVodRemarks(), episode.getDesc(), selected));
        return true;
    }

    private void restoreDetail(VodPlayRequest activeRequest, History history) {
        if (!host.getVodPlayId().isEmpty()) requestPlayId(history);
        else if (restorePlaybackSelection(activeRequest)) publishPlaybackMetadata(state.getEpisode());
        else if (host.getVodMark().isEmpty() && SourceUrl.isResolved(history.getEpisodeUrl())) requestSavedEpisode(history);
        else selectFlag(history.getFlag(), true);
        if (history.isRevSort()) reverseEpisode(true);
        if (state.getPlayingRequest() != null && !host.hasPlaybackSession()) requestSelectedEpisode();
    }

    private void requestSavedEpisode(History history) {
        VodPlayRequest request = VodPlayRequest.create(host.getVodKey(), history.getFlag(), history.getEpisode());
        if (restorePlaybackSelection(request)) requestPlayer(state.getFlag(), state.getEpisode(), C.TIME_UNSET);
        else showMissingEpisode(history, R.string.error_episode_missing);
    }

    private void requestPlayId(History history) {
        String value = host.getVodPlayId();
        Flag preferred = resolveFlag(history.getFlag());
        if (requestPlayId(preferred, value, true)) return;
        if (requestPlayId(preferred, Trans.s2t(value), false)) return;
        showMissingEpisode(history, R.string.error_episode_not_found);
    }

    private boolean requestPlayId(Flag preferred, String value, boolean matchId) {
        if (selectPlayId(preferred, value, matchId)) return true;
        for (Flag flag : state.getFlags()) if (flag != preferred && selectPlayId(flag, value, matchId)) return true;
        return false;
    }

    private boolean selectPlayId(Flag flag, String value, boolean matchId) {
        Episode episode = matchId ? flag.getEpisodes().stream().filter(item -> item.getUrl().equals(value)).findFirst().orElse(null) : flag.findByName(value);
        if (episode == null) return false;
        bindFlag(flag);
        selectEpisode(episode);
        return true;
    }

    private void showMissingEpisode(History history, int message) {
        if (history != null && state.hasFlags()) bindFlag(resolveFlag(history.getFlag()));
        preloader.clear();
        cancelResolvedPlayback();
        host.resetPlaybackForError(ResUtil.getString(message));
    }

    private boolean restorePlaybackSelection(VodPlayRequest request) {
        Flag flag = state.findFlag(host.getVodKey(), request);
        Episode episode = state.findEpisode(host.getVodKey(), flag, request);
        if (flag == null || episode == null) return false;
        for (Flag item : state.getFlags()) item.setSelected(flag);
        for (Flag item : state.getFlags()) item.toggle(item == flag, episode);
        historyPolicy.updateEpisode(state.getHistory(), flag, episode);
        host.renderFlagSelection(flag);
        host.renderEpisodes(flag.getEpisodes());
        host.renderEpisodeSelection(episode);
        host.renderQualityVisible(state.getQuality().getUrl().isMulti());
        return true;
    }

    private void requestPlayer(Flag flag, Episode episode, long startPositionMs) {
        requestPlayer(flag, episode, VodPlayRequest.create(host.getVodKey(), flag, episode, state.isBuiltin(), state.getQualityPosition(), startPositionMs));
    }

    private void requestPlayer(Flag flag, Episode episode, VodPlayRequest request) {
        clearSkipState();
        historyPolicy.updateEpisode(state.getHistory(), flag, episode);
        state.setPendingRequest(request);
        publishPlaybackMetadata(episode);
        dataSource.playerContent(request);
        host.onPlaybackRequested();
    }

    private Episode findEpisode(VodPlayRequest request) {
        return state.findEpisode(host.getVodKey(), request);
    }

    private MediaMetadata publishPlaybackMetadata(Episode episode) {
        History history = state.getHistory();
        Result result = state.getPlayingRequest() == null ? null : state.getQuality();
        VodPlaybackInfo.update(history, state.getFlag(), episode);
        MediaMetadata metadata = VodPlaybackMedia.metadata(history, episode, result);
        state.setPlaybackMetadata(metadata);
        host.renderPlaybackMetadata(metadata);
        return metadata;
    }

    private void seamless(Flag flag) {
        History history = state.getHistory();
        Episode episode = findHistoryEpisode(flag, history);
        host.renderQualityVisible(episode != null && episode.isSelected() && state.getQuality().getUrl().isMulti());
        if (episode == null || episode.isSelected()) return;
        history.setVodRemarks(episode.getName());
        selectEpisode(episode);
    }

    private Episode findHistoryEpisode(Flag flag, History history) {
        if (history == null) return null;
        boolean strict = host.getVodMark().isEmpty();
        if (strict && flag.getFlag().equals(history.getVodFlag()) && SourceUrl.isResolved(history.getEpisodeUrl())) return flag.getEpisodes().stream().filter(episode -> episode.getUrl().equals(history.getEpisodeUrl())).findFirst().orElse(null);
        return flag.find(history.getVodRemarks(), strict);
    }

    private void mergeFlag(Flag activated, Flag item) {
        Flag target = findFlag(item);
        if (target == null) {
            state.getFlags().add(item);
        } else {
            restoreExpandedEpisodes(item);
            target.mergeEpisodes(item.getEpisodes(), state.getHistory() != null && state.getHistory().isRevSort());
            if (target.equals(activated)) host.renderEpisodes(target.getEpisodes());
        }
    }

    private Flag resolveFlag(Flag item) {
        Flag flag = findFlag(item);
        return flag == null ? state.getFlags().get(0) : flag;
    }

    private Flag findFlag(Flag item) {
        if (item != null) for (Flag flag : state.getFlags()) if (flag.equals(item)) return flag;
        return null;
    }

    private boolean cannotApply(PlaybackResult<VodPlayRequest> playback) {
        VodPlayRequest pending = state.getPendingRequest();
        VodPlayRequest request = playback.request();
        if (host.isHostFinishing() || pending == null || request == null) return true;
        return pending != request || findEpisode(request) == null || !request.accepts(playback.result());
    }
}
