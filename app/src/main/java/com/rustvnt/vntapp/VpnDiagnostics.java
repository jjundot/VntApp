package com.rustvnt.vntapp;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Process-local snapshots survive service stops. Never run probes on the VPN or UI thread. */
final class VpnDiagnostics {
    private VpnDiagnostics() {}
    private static final ArrayDeque<String> history = new ArrayDeque<>();
    private static final ThreadPoolExecutor probes = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(6), r -> new Thread(r, "vnt-route-diagnostics"));
    private static final Pattern SERVER = Pattern.compile(
            "^/?((?:[0-9]{1,3}\\.){3}[0-9]{1,3}|[a-fA-F0-9]*:[a-fA-F0-9:]+)(?:%\\w+)?(?:\\s|$)");

    private static final java.util.Map<RootRouteMode, String> lastReload =
            new java.util.EnumMap<>(RootRouteMode.class);

    static synchronized void remember(String phase, RootRouteMode mode, String text) {
        if (phase.startsWith("runtime-")) lastReload.put(mode, text);
        if (phase.equals("cold-start")) {
            String hot = lastReload.remove(mode);
            if (hot != null) text += compare(hot, text);
        }
        if (history.size() == 16) history.removeFirst();
        history.addLast(text);
    }

    static String compare(String hot, String cold) {
        TreeSet<String> before = comparisonLines(hot), after = comparisonLines(cold);
        StringBuilder diff = new StringBuilder("\nCompared with last reload of this mode (- reload / + cold)\n");
        for (String line : before) if (!after.contains(line)) diff.append("- ").append(line).append('\n');
        for (String line : after) if (!before.contains(line)) diff.append("+ ").append(line).append('\n');
        if (before.equals(after)) diff.append("No differences in visible fields\n");
        return diff.toString();
    }

    private static TreeSet<String> comparisonLines(String snapshot) {
        TreeSet<String> lines = new TreeSet<>();
        String section = "";
        for (String line : snapshot.split("\n")) {
            if (line.isEmpty() || line.startsWith("---")) continue;
            if (line.startsWith("/system/bin/")) {
                section = line + " ";
                continue;
            }
            lines.add(section + line.replaceFirst("^Builder source=\\S+ ", "Builder ")
                    .replaceAll("expires [0-9]+sec", "expires"));
        }
        return lines;
    }

    static synchronized String historyText() {
        return String.join("\n", history);
    }

    static void capture(Context context, String phase, RootRouteMode mode, String details) {
        Context app = context.getApplicationContext();
        long requested = System.currentTimeMillis();
        try {
            probes.execute(() -> remember(phase, mode, snapshot(app,
                    phase + " mode=" + mode + " requested=" + requested, details)));
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            NetworkDiagnostics.record("VPN snapshot skipped (queue full): " + phase);
        }
    }

    // Called from the export thread only. Do not hold the network event lock during I/O.
    static String report(Context app) {
        String warning = "";
        try {
            // Wait for earlier captures, including a just-completed cold reconnect.
            probes.submit(() -> {}).get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            warning = "Earlier captures may still be pending.\n";
        }
        String now = snapshot(app, "export", "");
        return "\nVPN diagnostics (Unix ms, app-visible networks only)\n"
                + warning + historyText() + "\n" + now;
    }

    private static boolean hasPrefix(List<String> routes, String prefix) {
        for (String route : routes) if (route.equals(prefix) || route.startsWith(prefix + ",")) return true;
        return false;
    }

    static String summarize(List<String> entries) {
        List<String> sorted = new ArrayList<>(entries);
        Collections.sort(sorted);
        return "count=" + sorted.size() + " hash=" + Integer.toHexString(sorted.hashCode())
                + " default4=" + hasPrefix(sorted, "0.0.0.0/0") + " default6=" + sorted.contains("::/0")
                + " virtualDnsHostRoute=" + hasPrefix(sorted, "198.18.0.2/32")
                + " " + sorted.subList(0, Math.min(64, sorted.size()))
                + (sorted.size() > 64 ? " (first 64)" : "");
    }

    @SuppressWarnings("deprecation")
    private static String snapshot(Context app, String phase, String details) {
        StringBuilder log = new StringBuilder("\n--- ").append(phase)
                .append(" observed=").append(System.currentTimeMillis()).append(" ---\n").append(details).append('\n');
        try {
            log.append("private_dns_mode=").append(Settings.Global.getString(
                    app.getContentResolver(), "private_dns_mode")).append('\n');
        } catch (RuntimeException e) { log.append("private DNS unavailable\n"); }
        try {
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            Network active = cm.getActiveNetwork();
            log.append("appDefault=").append(active).append(" (VNT excludes its own UID)\n");
            boolean vpn = false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);
                if (caps == null || lp == null) continue;
                boolean isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                vpn |= isVpn;
                log.append("network=").append(n).append(" interface=").append(lp.getInterfaceName())
                        .append(" VPN=").append(isVpn)
                        .append(" WIFI=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                        .append(" CELLULAR=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                        .append(" INTERNET=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                        .append(" VALIDATED=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
                if (Build.VERSION.SDK_INT >= 29) log.append(" MTU=").append(lp.getMtu());
                log.append(" addresses=").append(lp.getLinkAddresses())
                        .append(" DNS=").append(lp.getDnsServers());
                if (Build.VERSION.SDK_INT >= 28) log.append(" privateDnsActive=").append(lp.isPrivateDnsActive());
                log.append('\n');
                List<String> routes = new ArrayList<>();
                for (RouteInfo route : lp.getRoutes()) {
                    String prefix = route.getDestination().toString();
                    if (route.getDestination().getPrefixLength() == 0 && prefix.contains(":")) prefix = "::/0";
                    if (Build.VERSION.SDK_INT >= 33 && route.getType() != RouteInfo.RTN_UNICAST) {
                        prefix = (route.getType() == RouteInfo.RTN_THROW ? "throw " : "type=" + route.getType() + " ") + prefix;
                    }
                    routes.add(prefix);
                }
                log.append("LinkProperties routes ").append(summarize(routes)).append('\n');
            }
            if (!vpn) log.append("VPN LinkProperties not visible to this UID\n");
        } catch (RuntimeException e) { log.append("network info unavailable: ").append(e.getClass().getSimpleName()).append('\n'); }
        for (String family : new String[]{"-4", "-6"}) {
            probe(log, "/system/bin/ip", family, "rule", "show");
            probe(log, "/system/bin/ip", family, "route", "show", "table", "all");
        }
        probe(log, "/system/bin/dumpsys", "dnsresolver");
        return log.toString();
    }

    // Never copy resolver query history or hostnames into the export.
    static String resolverField(String line) {
        if (line.matches("Network [0-9]+:?|netId[:= ]+\\d+|Private DNS mode: [a-zA-Z_]+")) return line;
        java.util.regex.Matcher server = SERVER.matcher(line);
        return server.find() ? "resolver address=" + server.group(1) : null;
    }

    static boolean denied(String line) {
        return line.contains("Permission denied") || line.contains("Permission Denial")
                || line.contains("Operation not permitted") || line.contains("SecurityException");
    }

    private static void probe(StringBuilder log, String... cmd) {
        log.append(String.join(" ", cmd)).append('\n');
        Process process = null;
        try {
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            Process child = process;
            FutureTask<String> read = new FutureTask<>(() -> {
                StringBuilder result = new StringBuilder();
                boolean resolver = cmd[0].endsWith("dumpsys");
                try (BufferedReader in = new BufferedReader(new InputStreamReader(
                        child.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        line = line.trim();
                        if (denied(line)) {
                            return "unavailable (permission denied)\n";
                        }
                        if (resolver) {
                            line = resolverField(line);
                            if (line == null) continue;
                        }
                        if (!resolver && "route".equals(cmd[2]) && !(line.contains("tun") || line.startsWith("default")
                                || line.startsWith("throw") || line.startsWith("unreachable"))) continue;
                        if (result.length() >= 8192) return result.append("(truncated)\n").toString();
                        result.append(line, 0, Math.min(300, line.length())).append('\n');
                    }
                }
                int status = child.waitFor();
                if (status != 0) return "unavailable (exit " + status + ")\n";
                return result.length() == 0 ? "no visible entries\n" : result.toString();
            });
            new Thread(read, "vnt-read-diagnostics").start();
            log.append(read.get(1500, TimeUnit.MILLISECONDS));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.append("unavailable: ").append(e.getClass().getSimpleName()).append('\n');
        } finally {
            if (process != null) process.destroy();
        }
    }
}
