package com.fongmi.android.tv.utils;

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
}
