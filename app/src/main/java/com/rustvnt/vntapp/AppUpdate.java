package com.rustvnt.vntapp;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.core.content.pm.PackageInfoCompat;
import org.json.JSONObject;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.net.ssl.HttpsURLConnection;

final class AppUpdate {
    private static final String[] SOURCES = {
        "https://gh.yc.dotx.online/",
        "https://v6.gh-proxy.com/",
        "https://gh-proxy.com/",
        "https://edgeone.gh-proxy.com/",
        "https://ghproxy.net/",
        ""
    };
    private static final String RELEASES = "https://github.com/jjundot/VntApp/releases/";
    final String tag;
    final long code;

    AppUpdate(String tag, long code) throws IOException {
        if (!tag.matches("v[0-9]+[.][0-9]+[.][0-9]+") || code <= 0)
            throw new IOException("版本信息无效");
        this.tag = tag;
        this.code = code;
    }

    interface Progress { void show(String text); }
    interface Attempt<T> { T run(String prefix, String source) throws Exception; }

    static <T> T firstAvailable(Attempt<T> action) throws Exception {
        Exception last = null;
        for (int i = 0; i < SOURCES.length; i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                return action.run(SOURCES[i], SOURCES[i].isEmpty() ? "GitHub" : "镜像 " + (i + 1));
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException("所有线路均失败，请稍后重试", last);
    }

    private static void copy(String url, OutputStream out, int limit, Progress progress)
            throws Exception {
        HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(6000);
            c.setReadTimeout(progress == null ? 6000 : 15000);
            c.setUseCaches(false);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("User-Agent", "VNT-Android");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (c.getResponseCode() != 200 || !"https".equals(c.getURL().getProtocol()))
                throw new IOException("下载失败");
            long size = c.getContentLengthLong();
            if (size > limit) throw new IOException("文件过大");
            long start = System.nanoTime();
            int total = 0, next = 0;
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[32768];
                for (int n; (n = in.read(buf)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (System.nanoTime() - start > (progress == null ? 10L : 300L) * 1000000000L)
                        throw new IOException("下载超时");
                    total += n;
                    if (total > limit) throw new IOException("文件过大");
                    out.write(buf, 0, n);
                    if (progress != null && total >= next) {
                        progress.show(size > 0 ? total * 100L / size + "%" : total / 1024 + " KB");
                        next = total + 262144;
                    }
                }
            }
            if (size >= 0 && total != size) throw new IOException("文件不完整");
        } finally {
            c.disconnect();
        }
    }

    static AppUpdate latest(Progress progress) throws Exception {
        return firstAvailable((prefix, source) -> {
            progress.show(source + " · 检查中…");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long ts = System.currentTimeMillis() / 1000L;
            copy(prefix + RELEASES + "latest/download/android-update.json?t=" + ts, out, 16384, null);
            JSONObject json = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            return new AppUpdate(json.getString("tag"), json.getLong("versionCode"));
        });
    }

    static String abi(String[] supported) {
        for (String s : supported)
            if ("arm64-v8a".equals(s) || "armeabi-v7a".equals(s) || "x86_64".equals(s)) return s;
        return "universal";
    }

    File download(Context context, Progress progress) throws Exception {
        String name = "VNT-Android-" + tag + "-" + abi(Build.SUPPORTED_ABIS) + ".apk";
        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建下载目录");
        return firstAvailable((prefix, source) -> {
            progress.show(source + " · 正在连接…");
            File file = File.createTempFile("update-", ".apk", dir);
            try {
                try (OutputStream out = new FileOutputStream(file)) {
                    copy(prefix + RELEASES + "download/" + tag + "/" + name + "?b=" + code, out, 128 << 20,
                            amount -> progress.show(source + " · " + amount));
                }
                progress.show("正在验证安装包…");
                verify(context, file);
                return file;
            } catch (Exception e) {
                file.delete();
                throw e;
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void verify(Context context, File file) throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo current = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
        PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNATURES);
        if (apk == null || !current.packageName.equals(apk.packageName)
                || current.signatures == null || current.signatures.length == 0
                || !Arrays.equals(current.signatures, apk.signatures)
                || PackageInfoCompat.getLongVersionCode(apk) != code
                || code <= PackageInfoCompat.getLongVersionCode(current)
                || !tag.substring(1).equals(apk.versionName))
            throw new IOException("安装包身份或版本不匹配");
    }
}
