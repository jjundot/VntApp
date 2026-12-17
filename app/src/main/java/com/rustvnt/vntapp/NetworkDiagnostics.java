package com.rustvnt.vntapp;

import com.vnt.VntApi;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** Recent network diagnostics retained across service reconnects in this process. */
final class NetworkDiagnostics {
    private static final int MAX_EVENTS = 240;
    private static final int MAX_EVENT_LENGTH = 2048;
    private static final Deque<String> events = new ArrayDeque<>();
    private static String lastSnapshot;
    private static List<String> coreEvents = java.util.Collections.emptyList();

    private NetworkDiagnostics() {}

    static synchronized void record(String event) {
        if (events.size() == MAX_EVENTS) events.removeFirst();
        events.addLast(System.currentTimeMillis() + " " + event.substring(0, Math.min(event.length(), MAX_EVENT_LENGTH)));
    }

    static synchronized void observe(VntState state) {
        VntApi.NatInfo nat = state.nat;
        if (nat != null && !nat.punchEvents().isEmpty()) coreEvents = nat.punchEvents();
        observeSnapshot("state=" + state.status + " virtualIPv4=" + state.ip
                + (state.network == null ? "" : "/" + state.network.prefixLen())
                + " listeners=" + state.tunnelListenAddresses
                + (nat == null ? "" : " NAT=" + nat.type() + " WiFi IPv4=" + nat.wifiIpv4()
                + " IPv4 UDP port=" + nat.ipv4UdpListenerPort() + " LAN candidates=" + nat.lanUdpCandidates()
                + " IPv6=" + nat.ipv6() + " STUN=" + nat.udpStunState() + " mapping=" + nat.udpStunMapping()));
    }

    private static synchronized void observeSnapshot(String snapshot) {
        if (snapshot.equals(lastSnapshot)) return;
        lastSnapshot = snapshot;
        record(snapshot);
    }

    static synchronized String export(VntState state, String appVersion, String coreTag) {
        StringBuilder output = new StringBuilder("VNT network diagnostics\n");
        output.append("app=").append(appVersion).append(" core=").append(coreTag).append('\n');
        output.append("exported Unix milliseconds=").append(System.currentTimeMillis()).append('\n');
        for (String event : events) output.append(event).append('\n');
        output.append("\nVNT core punch events\n");
        for (String event : coreEvents) output.append(event).append('\n');
        output.append("\nCurrent peers\n");
        for (VntApi.ClientInfo peer : state.clients) {
            if (!peer.online()) continue;
            output.append("peer=").append(peer.ip()).append(" direct=").append(peer.direct())
                    .append(" protocol=").append(peer.routeProtocol()).append(" metric=").append(peer.routeMetric())
                    .append(" endpoint=").append(peer.directEndpoint())
                    .append(" LAN candidates=").append(peer.lanUdpCandidates())
                    .append(" LAN probe=").append(peer.lanProbe()).append('\n');
        }
        return output.toString();
    }
}
