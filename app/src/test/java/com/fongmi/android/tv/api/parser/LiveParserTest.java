package com.fongmi.android.tv.api.parser;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LiveParserTest {

    @Test
    public void detectsM3uHeader() {
        assertTrue(LiveParser.isM3u("#EXTM3U\n#EXTINF:-1,CCTV-1\nhttps://example.com/1.m3u8"));
        assertTrue(LiveParser.isM3u("\r\n#EXTM3U x-tvg-url=\"https://example.com/epg.xml\"\r\n"));
    }

    @Test
    public void rejectsTxtGenreFormat() {
        assertFalse(LiveParser.isM3u("央视,#genre#\nCCTV-1,https://example.com/1.m3u8"));
        assertFalse(LiveParser.isM3u("#EXTM3U #genre#\n"));
        assertFalse(LiveParser.isM3u(""));
    }
}
