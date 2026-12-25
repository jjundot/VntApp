package com.rustvnt.vntapp;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 检测设备是否具备可用的 su（用于系统级 Wi‑Fi 子网接管选项）。 */
final class RootAccess {
    private static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/local/tmp/su",
            "/data/adb/magisk/busybox",
    };

    private static Boolean presentCache;

    private RootAccess() {}

    /** 仅检查常见 su/Magisk 路径，不弹授权框；用于 UI 置灰。 */
    static synchronized boolean isPresent() {
        if (presentCache != null) return presentCache;
        for (String path : SU_PATHS) {
            if (new File(path).exists()) {
                presentCache = true;
                return true;
            }
        }
        presentCache = whichSu() != null;
        return presentCache;
    }

    /** 真正执行一次 `su -c id`，可能弹出 Magisk/SuperSU 授权。 */
    static boolean canExecute() {
        if (!isPresent()) return false;
        try {
            Process process = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            if (!waitForExit(process, 8_000)) {
                process.destroy();
                return false;
            }
            String out = readUtf8(process.getInputStream());
            return process.exitValue() == 0 && out.contains("uid=0");
        } catch (Exception ignored) {
            return false;
        }
    }

    static String runSu(String command) throws Exception {
        Process process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
        return awaitSu(process, 15_000);
    }

    /**
     * 把脚本交给 {@code su -c sh -s} 的标准输入。部分 su 只执行 {@code -c} 的第一行，
     * 多行规则必须从 stdin 喂给 shell。
     */
    static String runSuScript(String script) throws Exception {
        byte[] body = script.endsWith("\n") ? script.getBytes(StandardCharsets.UTF_8)
                : (script + "\n").getBytes(StandardCharsets.UTF_8);
        Process process = new ProcessBuilder("su", "-c", "sh -s").redirectErrorStream(true).start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(body);
        }
        return awaitSu(process, 20_000);
    }

    /** Runs a root command whose cleanup is triggered by closing its stdin. */
    static Session openSession(String script) throws Exception {
        Process process = new ProcessBuilder("su", "-c", "sh -s")
                .redirectErrorStream(true).start();
        Session session = new Session(process);
        FutureTask<Void> ready = new FutureTask<>(() -> {
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder output = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.equals("VNT_ROOT_READY")) return null;
                output.append(line).append('\n');
            }
            throw new IOException("root 规则未安装：" + output.toString().trim());
        });
        new Thread(ready, "vnt-root-ready").start();
        try {
            OutputStream stdin = process.getOutputStream();
            stdin.write((script + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            ready.get(15, TimeUnit.SECONDS);
            return session;
        } catch (Exception error) {
            try {
                session.close();
            } catch (Exception cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    static final class Session implements AutoCloseable {
        private final Process process;

        private Session(Process process) { this.process = process; }

        boolean isAlive() {
            try {
                process.exitValue();
                return false;
            } catch (IllegalThreadStateException running) {
                return true;
            }
        }

        @Override public void close() throws Exception {
            process.getOutputStream().close();
            if (!waitForExit(process, 5_000)) throw new IOException("root 规则清理超时");
            if (process.exitValue() != 0) throw new IOException("root 规则进程退出码 " + process.exitValue());
        }
    }

    private static String awaitSu(Process process, long timeoutMs) throws Exception {
        if (!waitForExit(process, timeoutMs)) {
            process.destroy();
            throw new IllegalStateException("su 命令超时");
        }
        String out = readUtf8(process.getInputStream());
        if (process.exitValue() != 0) {
            throw new IllegalStateException(out.isBlank() ? ("su 失败，退出码 " + process.exitValue()) : out.trim());
        }
        return out;
    }

    private static String whichSu() {
        try {
            Process process = new ProcessBuilder("sh", "-c", "command -v su").redirectErrorStream(true).start();
            if (!waitForExit(process, 3_000)) {
                process.destroy();
                return null;
            }
            String out = readUtf8(process.getInputStream()).trim();
            return process.exitValue() == 0 && !out.isEmpty() ? out : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** {@link Process#waitFor(long, TimeUnit)} is API 26; minSdk is 24. */
    private static boolean waitForExit(Process process, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException stillRunning) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) return false;
                Thread.sleep(Math.min(50L, remainingMs));
            }
        }
    }

    /** {@link InputStream#readAllBytes()} is API 33. */
    private static String readUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        try (InputStream source = in) {
            int count;
            while ((count = source.read(chunk)) != -1) buffer.write(chunk, 0, count);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }
}
