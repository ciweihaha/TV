package com.fongmi.android.tv.utils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 域名迁移（2026-12-15）：旧域名 ciweihaha.win 已过期，已存的点播/直播
 * 地址若在旧域名下，读出时改写到新域名 ciweihaha.dpdns.org，子域名与
 * 路径不变；用户自己的其他地址原样返回。
 *
 * 只改主机名部分（与 mytv / OrionTV 同款）：原先整串 replace 会把
 * 路径/参数里出现的 ".ciweihaha.win" 也改掉，还会把
 * ciweihaha.win.evil.com 这类仿冒主机改成 ciweihaha.dpdns.org.evil.com
 * （仍是别人的站，却看着像自家的）。主机名恰为旧域名或其子域名才改，
 * userinfo 与端口原样保留。
 */
public final class LegacyDomain {

    /** 点播主配置（2026-12-28）：vod.ciweihaha.dpdns.org 已断开（空响应），
     * 默认点播改走 okys-agg 的 workers.dev 地址，不依赖 dpdns 子域名；
     * 该配置内主站 api 同为 workers.dev/agg，备站为 ysp dpdns/agg。 */
    public static final String PRIMARY_VOD_URL = "https://okys-agg.208526382.workers.dev/vod.json";
    /** 点播备配置：主配置拉取失败时自动切换（原默认 live dpdns/vod.json，实测可用）。 */
    public static final String BACKUP_VOD_URL = "https://live.ciweihaha.dpdns.org/vod.json";

    private static final Pattern URL_HOST =
            Pattern.compile("(?i)(://(?:[^/@\\s\"']*@)?)([a-z0-9.-]+)");

    private LegacyDomain() {
    }

    public static String migrate(String url) {
        if (url == null) return null;
        Matcher matcher = URL_HOST.matcher(url);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String host = matcher.group(2).toLowerCase();
            String newHost;
            if (host.equals("ciweihaha.win")) {
                newHost = "ciweihaha.dpdns.org";
            } else if (host.endsWith(".ciweihaha.win")) {
                newHost = host.substring(0, host.length() - ".ciweihaha.win".length())
                        + ".ciweihaha.dpdns.org";
            } else {
                newHost = matcher.group(2);
            }
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(matcher.group(1) + newHost));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        Matcher matcher = URL_HOST.matcher(url);
        return matcher.find() ? matcher.group(2).toLowerCase() : "";
    }

    /**
     * 点播地址迁移：已断开的 vod 子域名（dpdns/win 两种写法）与旧默认
     * live dpdns/vod.json 一律改到主配置；用户自填的其他地址不动。
     */
    public static String migrateVod(String url) {
        if (url == null) return null;
        String migrated = migrate(url);
        if (hostOf(migrated).equals("vod.ciweihaha.dpdns.org")) return PRIMARY_VOD_URL;
        if (migrated.equals(BACKUP_VOD_URL)) return PRIMARY_VOD_URL;
        return migrated;
    }

    /**
     * 点播配置候选（备用切换）：自家主/备/坏源地址按 [主, 备] 顺序试，
     * 主源恢复后下次仍先试主源；用户自填地址只试它自己，不擅自换源。
     */
    public static List<String> vodCandidates(String url) {
        if (url == null) return List.of(PRIMARY_VOD_URL, BACKUP_VOD_URL);
        String migrated = migrateVod(url);
        if (migrated.equals(PRIMARY_VOD_URL)) return List.of(PRIMARY_VOD_URL, BACKUP_VOD_URL);
        return List.of(url);
    }
}
