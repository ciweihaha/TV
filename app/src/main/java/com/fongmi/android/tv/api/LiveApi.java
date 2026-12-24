package com.fongmi.android.tv.api;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.api.parser.EpgParser;
import com.fongmi.android.tv.api.parser.LiveParser;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.utils.EpgFetchGuard;
import com.fongmi.android.tv.utils.EpgRefreshPolicy;
import com.fongmi.android.tv.utils.Formatters;
import com.github.catvod.net.OkHttp;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Response;

public class LiveApi {

    private static final String TAG = LiveApi.class.getSimpleName();

    /** JSON EPG cache (P2): parsed data is valid for the whole day, so one
     * download per (channel, date) is enough. The XMLTV path already has a
     * 6h disk cache; this covers the JSON path (SCF output) which had none. */
    private static final Cache<String, String> epgJsonCache = CacheBuilder.newBuilder().expireAfterWrite(1, TimeUnit.DAYS).maximumSize(512).build();

    private static final EpgFetchGuard EPG_GUARD = new EpgFetchGuard();
    private static final String EPG_DATE = "{date}";
    private static final int XML_HISTORY_DAYS = 3;
    private static final long XML_HISTORY_BUDGET = TimeUnit.MILLISECONDS.toNanos(Constant.TIMEOUT_EPG - 500);

    public static void parse(@NonNull Live item) throws Exception {
        LiveParser.start(item.recent());
        item.getGroups().removeIf(Group::isEmpty);
        if (item.getGroups().isEmpty() || item.getGroups().get(0).isKeep()) return;
        item.getGroups().add(0, Group.create(R.string.keep));
        LiveConfig.get().applyKeepsToGroups(item.getGroups());
    }

    public static boolean parseXml(@NonNull Live item) {
        return parseXml(item, false);
    }

    /**
     * @param force bypass the 6h "already attempted" guard and the 6h disk
     * cache, so a scheduled refresh really re-downloads the server file.
     */
    public static boolean parseXml(@NonNull Live item, boolean force) {
        if (force) item.clearEpgXmlAttempted();
        item.markEpgXmlAttempt(System.currentTimeMillis());
        boolean parsed = false;
        for (String url : item.getEpgXml()) {
            if (item.tryMarkEpgXmlAttempted(url)) continue;
            if (startXml(item, url, force)) {
                parsed = true;
                item.markEpgXmlRefreshed(System.currentTimeMillis());
            } else item.markEpgXmlFailed(url);
        }
        return parsed;
    }

    /**
     * Decides whether the XMLTV guide must be re-downloaded (hourly, day
     * changed, or the current channel has no programme covering now).
     * Pure decision, no download: call this on the calling thread BEFORE
     * submitting any task. It must never run inside the XML task slot —
     * {@code ViewModelTaskRunner} cancels the previous task of the same
     * type, so submitting the check as an XML task interrupts the
     * in-flight initial download and the policy then (correctly) declines
     * the retry, leaving the guide empty (seen on the tablet 2026-11-19).
     */
    public static boolean isEpgRefreshDue(@NonNull Live item, @Nullable Channel channel, @NonNull ZoneId zoneId) {
        if (item.getEpgXml().isEmpty()) return false;
        long now = System.currentTimeMillis();
        boolean hasCurrent = channel != null && channel.getData(zoneId).getInRange() >= 0;
        boolean dayChanged = EpgRefreshPolicy.isDayChanged(item.getEpgXmlLastRefreshMs(), now, zoneId);
        boolean due = EpgRefreshPolicy.shouldRefresh(item.getEpgXmlLastRefreshMs(), item.getEpgXmlLastAttemptMs(), now, hasCurrent, dayChanged);
        if (due) Log.i(TAG, "Epg auto-refresh due channel=" + (channel == null ? "" : channel.getName()) + " hasCurrent=" + hasCurrent + " dayChanged=" + dayChanged + " lastRefresh=" + item.getEpgXmlLastRefreshMs());
        return due;
    }

    @NonNull
    public static Epg getEpg(@NonNull Channel item, @NonNull ZoneId zoneId) {
        String source = item.getEpg();
        if (source.startsWith("http")) loadEpg(item, source, zoneId);
        return item.getGuide(zoneId).selected();
    }

    @NonNull
    public static Result getUrl(@NonNull Channel item) throws Exception {
        Result result = resolveUrl(item);
        item.applyAuth(result);
        return result;
    }

    @NonNull
    public static Result getUrl(@NonNull Channel item, @NonNull EpgData data) throws Exception {
        Result result = resolveUrl(item);
        if (Source.isPush(result.getUrl().v())) return result;
        result.setTimeshift(null);
        result.setUrl(item.getCatchup().format(result.getRealUrl(), data));
        BaseLoader.get().requireProxy(result.getRealUrl());
        if (item.isRtsp()) result.getHeader().put("rtsp_range", data.getRange());
        item.applyAuth(result);
        return result;
    }

    private static Result resolveUrl(Channel item) throws Exception {
        Source.get().stop();
        Result result = item.result();
        result.setUrl(Source.get().fetch(result));
        return result;
    }

    private static boolean startXml(Live item, String url, boolean force) {
        try {
            EpgParser.start(item, url, force);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static void fetchEpgDay(@NonNull Channel item, @NonNull ZoneId zoneId, int offset) {
        String date = LocalDate.now(zoneId).plusDays(offset).format(Formatters.DATE);
        String url = item.getEpg().replace("{date}", date);
        if (!url.startsWith("http")) return;
        Epg existing = item.getDataList().stream().filter(epg -> epg.equal(date)).findFirst().orElse(null);
        boolean need = existing == null;
        if (!need && offset == 0 && isExpired(existing)) {
            // Today's cached day has fully ended (all programmes in the past)
            // but the server file is regenerated daily: drop it and refetch
            // instead of showing "no programme" until the app restarts.
            Log.i(TAG, "Epg day expired, refetching channel=" + item.getName() + " date=" + date);
            epgJsonCache.invalidate(item.getTvgId() + "|" + date);
            item.removeData(date);
            need = true;
        }
        if (!need) return;
        String cacheKey = item.getTvgId() + "|" + date;
        String json = epgJsonCache.getIfPresent(cacheKey);
        if (json == null) {
            // A dead EPG server must never take down the caller: getEpg is
            // also reached from the media-browse path (LiveBrowse
            // .loadMetadata), which has no error handler. A failed day is
            // remembered for a few minutes so rapid channel zapping does
            // not re-issue the same failing request.
            if (!EPG_GUARD.shouldFetch(cacheKey)) return;
            try {
                json = OkHttp.string(url);
                epgJsonCache.put(cacheKey, json);
                EPG_GUARD.recordSuccess(cacheKey);
            } catch (Exception e) {
                EPG_GUARD.recordFailure(cacheKey);
                e.printStackTrace();
                return;
            }
        }
        item.setData(Epg.objectFrom(json, item.getTvgId(), date, zoneId));
    }

    /** A cached day is expired when it has programmes and the last one already ended. */
    private static boolean isExpired(Epg existing) {
        if (existing == null || existing.getList().isEmpty()) return false;
        long now = System.currentTimeMillis();
        long lastEnd = 0;
        for (EpgData data : existing.getList()) lastEnd = Math.max(lastEnd, data.getEndTime());
        return lastEnd > 0 && lastEnd <= now;
    }

    private static void loadEpg(Channel item, String source, ZoneId zoneId) {
        LocalDate today = LocalDate.now(zoneId);
        if (source.contains(EPG_DATE)) loadDatedEpg(item, source, today, zoneId);
        else loadSharedEpg(item, source, today, zoneId);
    }

    private static void loadDatedEpg(Channel item, String source, LocalDate today, ZoneId zoneId) {
        long historyDeadline = System.nanoTime() + XML_HISTORY_BUDGET;
        for (int offset = -1; offset <= 1; offset++) {
            if (Thread.currentThread().isInterrupted()) return;
            String date = today.plusDays(offset).format(Formatters.DATE);
            if (!hasEpgDay(item, date)) loadEpgDay(item, source, date, zoneId);
        }
        if (item.hasXmlEpgApi(source)) loadXmlHistory(item, source, today, zoneId, historyDeadline);
    }

    private static void loadEpgDay(Channel item, String source, String date, ZoneId zoneId) {
        List<Epg> days = Epg.parseDays(OkHttp.string(source.replace(EPG_DATE, date)), item.getTvgId(), zoneId);
        if (days.isEmpty() || Thread.currentThread().isInterrupted()) return;
        if (!days.get(0).isXml()) {
            item.setData(days.get(0));
            return;
        }
        item.setXmlEpgApi(source);
        for (Epg epg : days) if (epg.equal(date)) item.setData(epg);
    }

    private static void loadSharedEpg(Channel item, String source, LocalDate today, ZoneId zoneId) {
        if (Thread.currentThread().isInterrupted() || hasEpgWindow(item, today)) return;
        List<Epg> days = Epg.parseDays(OkHttp.string(source), item.getTvgId(), zoneId);
        if (days.isEmpty() || Thread.currentThread().isInterrupted()) return;
        if (days.get(0).isXml()) item.setXmlData(days, false);
        else item.setData(days.get(0));
    }

    private static boolean hasEpgWindow(Channel item, LocalDate today) {
        for (int offset = -1; offset <= 1; offset++) if (!hasEpgDay(item, today.plusDays(offset).format(Formatters.DATE))) return false;
        return true;
    }

    private static void loadXmlHistory(Channel item, String source, LocalDate today, ZoneId zoneId, long deadline) {
        for (int offset = -2; offset >= -XML_HISTORY_DAYS; offset--) {
            if (deadline - System.nanoTime() <= 0 || Thread.currentThread().isInterrupted()) return;
            String date = today.plusDays(offset).format(Formatters.DATE);
            if (hasEpgDay(item, date)) continue;
            String xml = readXmlHistory(source.replace(EPG_DATE, date), deadline);
            if (xml.isEmpty()) continue;
            Epg epg = EpgParser.getEpgDays(xml, item.getTvgId(), zoneId).get(date);
            if (Thread.currentThread().isInterrupted()) return;
            if (epg != null) item.setData(epg);
        }
    }

    private static String readXmlHistory(String url, long deadline) {
        Call call = OkHttp.newCall(url);
        call.timeout().deadlineNanoTime(deadline);
        try (Response response = call.execute()) {
            return response.body().string();
        } catch (IOException e) {
            Log.w(TAG, "XML EPG history request failed", e);
            return "";
        }
    }

    private static boolean hasEpgDay(Channel item, String date) {
        return item.getDataList().stream().anyMatch(epg -> epg.equal(date));
    }
}
