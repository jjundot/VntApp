package com.rustvnt.vntapp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class VpnRouteSet {
    record Route(String address, int prefix) {
        String cidr() { return address + "/" + prefix; }
        boolean isLoopback() { return address.startsWith("127."); }
    }

    private VpnRouteSet() {}

    /**
     * Android VpnService 路由只应包含虚拟网段与入栈/同步到的远端出口网段。
     * 本机「出栈」网段由 VNT 核心公布并做内置 NAT，不能 addRoute，否则会把本机
     * 访问该物理局域网的流量吸进 TUN，破坏出口能力。
     */
    static List<Route> build(String ip, int prefixLen, List<String> inputRoutes,
                             List<String> syncedRoutes) {
        LinkedHashMap<String, Route> routes = new LinkedHashMap<>();
        add(routes, ip + "/" + prefixLen);
        for (String route : inputRoutes) add(routes, route);
        for (String route : syncedRoutes) add(routes, route);
        return new ArrayList<>(routes.values());
    }

    /** @deprecated 旧签名兼容；出栈参数会被忽略。 */
    static List<Route> build(String ip, int prefixLen, List<String> outputRoutes,
                             List<String> inputRoutes, List<String> syncedRoutes) {
        return build(ip, prefixLen, inputRoutes, syncedRoutes);
    }

    static List<Route> rebuild(String ip, int prefixLen, List<String> requestedRoutes) {
        return build(ip, prefixLen, Collections.emptyList(), requestedRoutes);
    }

    static Set<String> cidrs(List<String> routes) {
        Set<String> result = new LinkedHashSet<>();
        for (String route : routes) result.add(parse(route).cidr());
        return result;
    }

    /**
     * Computes Android `VpnService.Builder.excludeRoute` prefixes for a `0.0.0.0/0`
     * default tunnel, omitting loopback (`127.0.0.0/8`) prefixes which Android rejects
     * with `IllegalArgumentException("Bad address")` and already routes via the local table.
     */
    static List<Route> androidExcludeRoutes(List<Route> included) {
        List<Route> excluded = complement(included);
        List<Route> filtered = new ArrayList<>(excluded.size());
        for (Route route : excluded) {
            if (!route.isLoopback()) filtered.add(route);
        }
        return filtered;
    }

    /** Computes the exact IPv4 complement (`0.0.0.0/0 \ included`) as disjoint aligned CIDRs. */
    static List<Route> complement(List<Route> included) {
        final long allIpv4End = 1L << 32;
        if (included == null || included.isEmpty()) {
            return List.of(new Route("0.0.0.0", 0));
        }
        List<long[]> ranges = new ArrayList<>(included.size());
        for (Route route : included) {
            if (route.prefix() < 0 || route.prefix() > 32) {
                throw new IllegalArgumentException("无效路由前缀：" + route.cidr());
            }
            long addr = Integer.toUnsignedLong(parseIpv4(route.address(), route.cidr()));
            long size = 1L << (32 - route.prefix());
            long start = route.prefix() == 0 ? 0L : (addr & ~(size - 1L));
            long end = Math.min(allIpv4End, start + size);
            if (start < end) ranges.add(new long[]{start, end});
        }
        if (ranges.isEmpty()) {
            return List.of(new Route("0.0.0.0", 0));
        }
        ranges.sort(Comparator.comparingLong(r -> r[0]));
        List<long[]> merged = new ArrayList<>(ranges.size());
        for (long[] range : ranges) {
            if (!merged.isEmpty() && range[0] <= merged.get(merged.size() - 1)[1]) {
                long[] last = merged.get(merged.size() - 1);
                last[1] = Math.max(last[1], range[1]);
            } else {
                merged.add(new long[]{range[0], range[1]});
            }
        }
        List<Route> excluded = new ArrayList<>();
        long cursor = 0L;
        for (long[] range : merged) {
            if (cursor < range[0]) {
                appendRangeCidrs(excluded, cursor, range[0]);
            }
            cursor = Math.max(cursor, range[1]);
        }
        if (cursor < allIpv4End) {
            appendRangeCidrs(excluded, cursor, allIpv4End);
        }
        return excluded;
    }

    static byte[] ipv4Bytes(String address) {
        int raw = parseIpv4(address, address);
        return new byte[]{
                (byte) ((raw >>> 24) & 255),
                (byte) ((raw >>> 16) & 255),
                (byte) ((raw >>> 8) & 255),
                (byte) (raw & 255)
        };
    }

    private static void appendRangeCidrs(List<Route> out, long start, long end) {
        long pos = start;
        while (pos < end) {
            long remaining = end - pos;
            int alignBits = pos == 0L ? 32 : Math.min(32, Long.numberOfTrailingZeros(pos));
            int sizeBits = 63 - Long.numberOfLeadingZeros(remaining);
            int hostBits = Math.min(alignBits, sizeBits);
            int prefix = 32 - hostBits;
            out.add(new Route(formatIpv4(pos), prefix));
            pos += 1L << hostBits;
        }
    }

    private static String formatIpv4(long value) {
        return ((value >>> 24) & 255) + "." + ((value >>> 16) & 255) + "."
                + ((value >>> 8) & 255) + "." + (value & 255);
    }

    private static void add(LinkedHashMap<String, Route> routes, String value) {
        Route route = parse(value);
        routes.putIfAbsent(route.cidr(), route);
    }

    static Route parse(String value) {
        String cidr = value == null ? "" : value.split(",", 2)[0].trim();
        String[] parts = cidr.split("/", -1);
        if (parts.length != 2) throw new IllegalArgumentException("无效路由：" + value);
        int prefix;
        try {
            prefix = Integer.parseInt(parts[1]);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("无效路由前缀：" + value, error);
        }
        if (prefix < 0 || prefix > 32) throw new IllegalArgumentException("无效路由前缀：" + value);
        int address = parseIpv4(parts[0].trim(), value);
        int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
        int network = address & mask;
        String normalized = ((network >>> 24) & 255) + "." + ((network >>> 16) & 255) + "." +
                ((network >>> 8) & 255) + "." + (network & 255);
        return new Route(normalized, prefix);
    }

    private static int parseIpv4(String address, String original) {
        String[] octets = address.split("\\.", -1);
        if (octets.length != 4) throw new IllegalArgumentException("无效 IPv4 路由：" + original);
        int value = 0;
        for (String octet : octets) {
            int parsed;
            try {
                parsed = Integer.parseInt(octet);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("无效 IPv4 路由：" + original, error);
            }
            if (parsed < 0 || parsed > 255) {
                throw new IllegalArgumentException("无效 IPv4 路由：" + original);
            }
            value = (value << 8) | parsed;
        }
        return value;
    }
}
