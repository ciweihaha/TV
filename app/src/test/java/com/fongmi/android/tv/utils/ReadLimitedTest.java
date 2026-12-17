package com.fongmi.android.tv.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.github.catvod.net.OkHttp;

import org.junit.Test;

import java.io.IOException;

import okhttp3.MediaType;
import okhttp3.ResponseBody;

public class ReadLimitedTest {

    @Test
    public void readsWithinLimit() throws IOException {
        ResponseBody body = ResponseBody.create("节目单", MediaType.get("text/plain; charset=utf-8"));
        assertEquals("节目单", OkHttp.readLimitedString(body, 1024));
    }

    @Test
    public void rejectsOverLimit() {
        ResponseBody body = ResponseBody.create(new byte[100_000], MediaType.get("application/octet-stream"));
        assertThrows(IOException.class, () -> OkHttp.readLimitedString(body, 1024));
    }

    @Test
    public void nullBodyReadsAsEmpty() throws IOException {
        assertEquals("", OkHttp.readLimitedString(null, 1024));
    }
}
