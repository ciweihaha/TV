package com.fongmi.android.tv.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class LegacyDomainTest {

    @Test
    public void migratesLegacyHostAndSubdomain() {
        assertEquals("https://live.ciweihaha.dpdns.org/vod.json",
                LegacyDomain.migrate("https://live.ciweihaha.win/vod.json"));
        assertEquals("https://ciweihaha.dpdns.org/agg",
                LegacyDomain.migrate("https://ciweihaha.win/agg"));
        assertEquals("https://live.ciweihaha.dpdns.org:8443/live.m3u",
                LegacyDomain.migrate("https://live.ciweihaha.win:8443/live.m3u"));
    }

    @Test
    public void leavesSpoofHostsAndPathOccurrencesAlone() {
        assertEquals("https://ciweihaha.win.evil.com/live.m3u",
                LegacyDomain.migrate("https://ciweihaha.win.evil.com/live.m3u"));
        assertEquals("https://evilciweihaha.win/live.m3u",
                LegacyDomain.migrate("https://evilciweihaha.win/live.m3u"));
        assertEquals("https://example.com/.ciweihaha.win/live.m3u?u=//ciweihaha.win",
                LegacyDomain.migrate("https://example.com/.ciweihaha.win/live.m3u?u=//ciweihaha.win"));
    }

    @Test
    public void leavesNewDomainAndNullAlone() {
        assertEquals("https://live.ciweihaha.dpdns.org/vod.json",
                LegacyDomain.migrate("https://live.ciweihaha.dpdns.org/vod.json"));
        assertNull(LegacyDomain.migrate(null));
    }
}
