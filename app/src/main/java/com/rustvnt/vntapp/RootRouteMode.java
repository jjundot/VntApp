package com.rustvnt.vntapp;

import java.util.List;

/** The Android VPN's IPv4 routes for the selected system policy. */
enum RootRouteMode {
    MANUAL(""),
    DIRECT("direct"),
    LAN("lan"),
    FULL("full"),
    SMART("smart");

    final String value;

    RootRouteMode(String value) { this.value = value; }

    static RootRouteMode parse(String value) {
        for (RootRouteMode mode : values()) {
            if (mode.value.equals(value)) return mode;
        }
        throw new IllegalArgumentException("不支持的 Android 路由模式：" + value);
    }

    List<VpnRouteSet.Route> routes(String ip, int prefix, List<String> inbound) {
        List<VpnRouteSet.Route> routes = VpnRouteSet.rebuild(ip, prefix, inbound);
        switch (this) {
            case DIRECT, LAN -> routes.removeIf(route -> route.prefix() == 0);
            case FULL, SMART -> {
                if (routes.stream().noneMatch(route -> route.prefix() == 0)) {
                    throw new IllegalArgumentException("全局模式需要配置 0.0.0.0/0,远端 VNT 网关");
                }
            }
            case MANUAL -> { }
        }
        return routes;
    }
}
