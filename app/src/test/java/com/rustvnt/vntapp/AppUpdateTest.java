package com.rustvnt.vntapp;

import org.junit.Test;
import java.io.IOException;
import java.util.*;
import static org.junit.Assert.*;

public class AppUpdateTest {
    @Test public void mirrorsThenOfficial() throws Exception {
        List<String> attempts = new ArrayList<>();
        String result = AppUpdate.firstAvailable((prefix, label) -> {
            attempts.add(prefix);
            if (!prefix.isEmpty()) throw new IOException();
            return label;
        });
        assertEquals(Arrays.asList(
                "https://gh.yc.dotx.online/",
                "https://v6.gh-proxy.com/",
                "https://gh-proxy.com/",
                "https://edgeone.gh-proxy.com/",
                "https://ghproxy.net/",
                ""), attempts);
        assertEquals("GitHub", result);
    }

    @Test public void stopsOnSuccess() throws Exception {
        List<String> attempts = new ArrayList<>();
        AppUpdate.firstAvailable((prefix, label) -> attempts.add(prefix));
        assertEquals(1, attempts.size());
    }

    @Test public void preferredArchitecture() {
        assertEquals("arm64-v8a", AppUpdate.abi(new String[]{"arm64-v8a", "armeabi-v7a"}));
        assertEquals("x86_64", AppUpdate.abi(new String[]{"x86_64"}));
        assertEquals("universal", AppUpdate.abi(new String[]{"x86"}));
    }

    @Test(expected = IOException.class) public void invalidRelease() throws Exception {
        new AppUpdate("../other", 42);
    }
}
