package com.rustvnt.vntapp;

import java.util.ArrayList;
import java.util.List;

/** Installs the route plan compiled by vnt-core using Android's IPv4 RPDB. */
final class RootIpv4Routes {
    private static final int VPN = 40261;
    private static final int LAN = 40262;
    private static final int SMART = 40263;
    private static final int FULL = 40264;
    private static final int TUNNEL = 40265;
    private static final int DNS = 40266;
    private static final int HOTSPOT = 40267;
    private static final int SOURCE_FIRST = 9500;
    private static final int GLOBAL = 9700;
    private static final int RESUME_ANDROID = 9701;
    private static final String OUTPUT = "VNTAPP_DNS_OUT";
    private static final String PREROUTING = "VNTAPP_DNS_IN";
    private static final String POSTROUTING = "VNTAPP_SRCNAT";
    private static final String FORWARD = "VNTAPP_FORWARD";
    private static final String INPUT = "VNTAPP_DNS_GUARD";
    private static final String TAG_FORWARD = "VNTAPP_GW_FWD";
    private static final String TAG_OUTPUT = "VNTAPP_GW_OUT";

    private RootIpv4Routes() {}

    static RootAccess.Session install(String tun, String ip, List<WifiSubnet.LocalSubnet> hotspots,
                                      RootRoutePlan plan, RootRouteMode mode, boolean kernelNat,
                                      String manualDns) throws Exception {
        return RootAccess.openSession(script(tun, ip, hotspots, plan, mode, kernelNat, manualDns));
    }

    static String script(String tun, String ip, List<WifiSubnet.LocalSubnet> hotspots,
                         RootRoutePlan plan, RootRouteMode mode, boolean kernelNat, String manualDns) {
        tun = iface(tun);
        ip = address(ip);
        if (plan.splitDns() && (plan.dnsPort() < 1024 || plan.dnsPort() > 65535)) {
            throw new IllegalArgumentException("分流 DNS 未启动");
        }
        List<String> routes = new ArrayList<>();
        List<String> rules = new ArrayList<>();
        StringBuilder firewall = new StringBuilder();
        boolean tagGateways = kernelNat && !hotspots.isEmpty()
                && plan.policies().stream().anyMatch(rule -> rule.gatewayTag() > 0);
        if (tagGateways) {
            // Clear caller-supplied DSCP before writing tags understood by vnt-core.
            firewall.append("ip4 mangle -A " + TAG_FORWARD + " -o ").append(tun)
                    .append(" -j DSCP --set-dscp 0\n");
            firewall.append("ip4 mangle -A " + TAG_OUTPUT + " -o ").append(tun)
                    .append(" -j DSCP --set-dscp 0\n");
            for (String subnet : plan.lan()) {
                firewall.append("ip4 mangle -A " + TAG_FORWARD + " -d ")
                        .append(cidr(subnet).cidr()).append(" -j RETURN\n");
            }
        }

        if (plan.splitDns()) {
            for (String resolver : plan.overseasDns()) {
                address(resolver);
                routes.add("route replace " + resolver + "/32 dev " + tun + " table " + DNS);
                String selector = " from " + ip + "/32 to " + resolver + "/32 iif lo";
                rules.add("pref 9480" + selector + " lookup " + DNS);
                rules.add("pref 9481" + selector + " unreachable");
            }
            for (String protocol : List.of("udp", "tcp")) {
                firewall.append("ip4 nat -A ").append(OUTPUT).append(" -d ").append(ip)
                        .append("/32 -p ").append(protocol).append(" --dport 53 -j DNAT --to-destination ")
                        .append(ip).append(':').append(plan.dnsPort()).append('\n');
                for (WifiSubnet.LocalSubnet ap : hotspots) {
                    addDnsInput(firewall, iface(ap.name()), ip, plan.dnsPort(), protocol, "ACCEPT");
                }
                addDnsInput(firewall, "lo", ip, plan.dnsPort(), protocol, "ACCEPT");
                addDnsInput(firewall, null, ip, plan.dnsPort(), protocol, "DROP");
            }
        }

        if (!hotspots.isEmpty()) {
            int globalTable = mode == RootRouteMode.SMART ? SMART : VPN;
            if (globalTable == VPN) addRoutes(routes, VPN, tun, plan.vpn());
            addRoutes(routes, LAN, tun, plan.lan());
            addRoutes(routes, SMART, tun, plan.smart());
            addRoutes(routes, FULL, tun, plan.full());
            if (plan.policies().stream().anyMatch(rule -> rule.mode() == RootRoutePlan.Mode.TUNNEL)) {
                routes.add("route replace default dev " + tun + " table " + TUNNEL);
            }
            for (WifiSubnet.LocalSubnet ap : hotspots) {
                String ingress = iface(ap.name());
                String source = cidr(ap.cidr().value()).cidr();
                routes.add("route replace " + source + " dev " + ingress + " table " + HOTSPOT);
                rules.add("pref 9475 iif " + tun + " to " + source + " lookup " + HOTSPOT);
                rules.add("pref 9476 iif lo from " + ip + "/32 to " + source + " lookup " + HOTSPOT);
                rules.add("pref 9477 iif " + ingress + " to " + source + " lookup " + HOTSPOT);
                rules.add("pref " + RESUME_ANDROID + " iif " + ingress + " lookup main suppress_prefixlength 32");
                rules.add("pref " + GLOBAL + " iif " + ingress + " lookup " + globalTable);
                firewall.append("ip4 filter -A ").append(FORWARD).append(" -i ").append(ingress)
                        .append(" -o ").append(tun).append(" -j ACCEPT\n");
                firewall.append("ip4 filter -A ").append(FORWARD).append(" -i ").append(tun)
                        .append(" -o ").append(ingress).append(" -j ACCEPT\n");
            }
            for (RootRoutePlan.Rule policy : plan.policies()) {
                VpnRouteSet.Route source = cidr(policy.source());
                int pref = SOURCE_FIRST + (32 - source.prefix()) * 2;
                int table = switch (policy.mode()) {
                    case DIRECT, LAN -> LAN;
                    case SMART -> SMART;
                    case FULL -> FULL;
                    case TUNNEL -> TUNNEL;
                };
                for (WifiSubnet.LocalSubnet ap : hotspots) {
                    String select = " iif " + ap.name() + " from " + source.cidr();
                    rules.add("pref " + pref + select + " lookup " + table);
                    rules.add("pref " + (pref + 1) + select + (policy.mode() == RootRoutePlan.Mode.TUNNEL
                            ? " unreachable" : " goto " + RESUME_ANDROID));
                    String target = switch (policy.mode()) {
                        case SMART -> ip + ":" + plan.dnsPort();
                        case FULL, TUNNEL -> address(plan.overseasDns().get(0));
                        case DIRECT, LAN -> null;
                    };
                    addDnsRule(firewall, ap.name(), source.cidr(), target);
                    if (tagGateways) {
                        String match = " -i " + ap.name() + " -o " + tun + " -s " + source.cidr();
                        if (policy.gatewayTag() > 0) {
                            if (policy.gatewayTag() > 63) throw new IllegalArgumentException("无效出口标记");
                            firewall.append("ip4 mangle -A " + TAG_FORWARD).append(match)
                                    .append(" -j DSCP --set-dscp ").append(policy.gatewayTag()).append('\n');
                        }
                        firewall.append("ip4 mangle -A " + TAG_FORWARD).append(match).append(" -j RETURN\n");
                    }
                }
            }
            for (WifiSubnet.LocalSubnet ap : hotspots) {
                String defaultDns = switch (mode) {
                    case SMART -> ip + ":" + plan.dnsPort();
                    case FULL -> address(plan.overseasDns().get(0));
                    case MANUAL -> manualDns == null ? null : address(manualDns);
                    default -> null;
                };
                if (defaultDns != null) addDnsRule(firewall, ap.name(), null, defaultDns);
                if (kernelNat) {
                    firewall.append("ip4 nat -A ").append(POSTROUTING).append(" -o ").append(tun)
                            .append(" -s ").append(cidr(ap.cidr().value()).cidr())
                            .append(" -j SNAT --to-source ").append(ip).append('\n');
                }
            }
        }

        StringBuilder script = new StringBuilder("""
                ip4() {
                    table="$1"; shift
                    iptables -w -t "$table" "$@" || exit 1
                }
                remove_chain() {
                    table="$1"; parent="$2"; chain="$3"
                    while iptables -w -t "$table" -C "$parent" -j "$chain" 2>/dev/null; do
                        iptables -w -t "$table" -D "$parent" -j "$chain" || break
                    done
                    iptables -w -t "$table" -F "$chain" 2>/dev/null || true
                    iptables -w -t "$table" -X "$chain" 2>/dev/null || true
                }
                clean() {
                    remove_chain nat OUTPUT VNTAPP_DNS_OUT
                    remove_chain nat PREROUTING VNTAPP_DNS_IN
                    remove_chain nat POSTROUTING VNTAPP_SRCNAT
                    remove_chain filter FORWARD VNTAPP_FORWARD
                    remove_chain filter INPUT VNTAPP_DNS_GUARD
                    remove_chain mangle FORWARD VNTAPP_GW_FWD
                    remove_chain mangle OUTPUT VNTAPP_GW_OUT
                """);
        appendDeletes(script, rules);
        for (int table = VPN; table <= HOTSPOT; table++) {
            script.append("    ip -4 route flush table ").append(table).append(" 2>/dev/null || true\n");
        }
        script.append("""
                    if [ "$forward_changed" = 1 ]; then
                        echo 0 > /proc/sys/net/ipv4/ip_forward
                    fi
                    if [ -n "$previous_rpf" ] && [ "$(cat "$rpf_file" 2>/dev/null)" = 2 ]; then
                        echo "$previous_rpf" > "$rpf_file"
                    fi
                }
                forward_changed=0
                previous_rpf=
                clean
                trap 'clean' EXIT
                trap 'exit 1' HUP INT TERM
                """);
        if (!hotspots.isEmpty()) {
            script.append("""
                    if [ "$(cat /proc/sys/net/ipv4/ip_forward)" = 0 ]; then
                        echo 1 > /proc/sys/net/ipv4/ip_forward || exit 1
                        forward_changed=1
                    fi
                    """);
            script.append("rpf_file=/proc/sys/net/ipv4/conf/").append(tun).append("/rp_filter\n");
            script.append("rpf=$(cat \"$rpf_file\") || exit 1\n");
            script.append("if [ \"$rpf\" != 2 ]; then echo 2 > \"$rpf_file\" || exit 1; previous_rpf=$rpf; fi\n");
        }
        script.append("ip -4 -batch - <<'VNT_ROUTES' || exit 1\n");
        for (String route : routes) script.append(route).append('\n');
        for (String rule : rules) script.append("rule add ").append(rule).append('\n');
        script.append("VNT_ROUTES\n");
        script.append("ip4 nat -N " + OUTPUT + "\nip4 nat -N " + PREROUTING
                + "\nip4 nat -N " + POSTROUTING + "\nip4 filter -N " + FORWARD
                + "\nip4 filter -N " + INPUT + "\n");
        if (tagGateways) {
            script.append("ip4 mangle -N " + TAG_FORWARD + "\nip4 mangle -N " + TAG_OUTPUT + "\n");
        }
        script.append(firewall);
        if (tagGateways) {
            script.append("ip4 mangle -I FORWARD 1 -j " + TAG_FORWARD
                    + "\nip4 mangle -I OUTPUT 1 -j " + TAG_OUTPUT + "\n");
        }
        script.append("ip4 filter -I INPUT 1 -j " + INPUT
                + "\nip4 nat -I OUTPUT 1 -j " + OUTPUT + "\nip4 nat -I PREROUTING 1 -j " + PREROUTING
                + "\nip4 nat -I POSTROUTING 1 -j " + POSTROUTING
                + "\nip4 filter -I FORWARD 1 -j " + FORWARD + "\n");
        return script.append("echo VNT_ROOT_READY\ncat >/dev/null\n").toString();
    }

    private static void appendDeletes(StringBuilder script, List<String> rules) {
        if (rules.isEmpty()) return;
        script.append("    ip -4 -force -batch - <<'VNT_DELETE' >/dev/null 2>&1 || true\n");
        for (String rule : rules) script.append("rule del ").append(rule).append('\n');
        script.append("VNT_DELETE\n");
    }

    private static void addRoutes(List<String> lines, int table, String tun, List<String> cidrs) {
        for (String cidr : cidrs) {
            VpnRouteSet.Route route = cidr(cidr);
            lines.add("route replace " + (route.prefix() == 0 ? "default" : route.cidr())
                    + " dev " + tun + " table " + table);
        }
    }

    private static void addDnsRule(StringBuilder script, String ingress, String source, String target) {
        for (String protocol : List.of("udp", "tcp")) {
            script.append("ip4 nat -A ").append(PREROUTING).append(" -i ").append(ingress);
            if (source != null) script.append(" -s ").append(source);
            script.append(" -p ").append(protocol).append(" --dport 53 -j ");
            script.append(target == null ? "RETURN" : "DNAT --to-destination " + target).append('\n');
        }
    }

    private static void addDnsInput(StringBuilder script, String ingress, String ip, int port,
                                    String protocol, String action) {
        script.append("ip4 filter -A ").append(INPUT);
        if (ingress != null) script.append(" -i ").append(ingress);
        script.append(" -d ").append(ip).append("/32 -p ").append(protocol)
                .append(" --dport ").append(port).append(" -j ").append(action).append('\n');
    }

    private static String iface(String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9._:-]{0,14}")) {
            throw new IllegalArgumentException("无效网卡名：" + name);
        }
        return name;
    }

    private static String address(String ip) {
        return VpnRouteSet.parse(ip + "/32").address();
    }

    private static VpnRouteSet.Route cidr(String value) {
        return VpnRouteSet.parse(value);
    }
}
