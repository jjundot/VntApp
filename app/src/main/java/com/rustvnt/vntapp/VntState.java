package com.rustvnt.vntapp;

import com.vnt.VntApi;
import java.util.Collections;
import java.util.List;

final class VntState {
    enum Status { STOPPED, STARTING, RUNNING, ERROR, STOPPING }

    record LocalAddress(String address, int prefixLength, boolean ipv4) {
        String subnetMask() {
            if (!ipv4) return String.valueOf(prefixLength);
            int mask = prefixLength == 0 ? 0 : -1 << (32 - prefixLength);
            return (mask >>> 24) + "." + ((mask >>> 16) & 255) + "."
                    + ((mask >>> 8) & 255) + "." + (mask & 255);
        }
    }

    final Status status;
    final String profileId;
    final String profileName;
    final String ip;
    final String message;
    final boolean allowIkev2;
    final List<VntApi.ClientInfo> clients;
    final List<VntApi.ServerInfo> servers;
    final List<VntApi.RouteInfo> routes;
    final VntApi.NatInfo nat;
    final VntApi.NetworkInfo network;
    final List<String> tunnelListenAddresses;
    final LocalAddress localAddress;

    VntState(Status status, String profileId, String profileName, String ip, String message, boolean allowIkev2,
             List<VntApi.ClientInfo> clients, List<VntApi.ServerInfo> servers,
             List<VntApi.RouteInfo> routes, VntApi.NatInfo nat, VntApi.NetworkInfo network) {
        this(status, profileId, profileName, ip, message, allowIkev2,
                clients, servers, routes, nat, network, Collections.emptyList(), null);
    }

    VntState(Status status, String profileId, String profileName, String ip, String message, boolean allowIkev2,
             List<VntApi.ClientInfo> clients, List<VntApi.ServerInfo> servers,
             List<VntApi.RouteInfo> routes, VntApi.NatInfo nat, VntApi.NetworkInfo network,
             List<String> tunnelListenAddresses, LocalAddress localAddress) {
        this.status = status;
        this.profileId = profileId;
        this.profileName = profileName;
        this.ip = ip;
        this.message = message;
        this.allowIkev2 = allowIkev2;
        this.clients = clients == null ? Collections.emptyList() : clients;
        this.servers = servers == null ? Collections.emptyList() : servers;
        this.routes = routes == null ? Collections.emptyList() : routes;
        this.nat = nat;
        this.network = network;
        this.tunnelListenAddresses = tunnelListenAddresses == null ? Collections.emptyList() : tunnelListenAddresses;
        this.localAddress = localAddress;
    }

    String primaryLanUdpCandidate() {
        if (localAddress == null || !localAddress.ipv4() || nat == null || nat.ipv4UdpListenerPort() <= 0) return "-";
        String endpoint = localAddress.address() + ":" + nat.ipv4UdpListenerPort();
        return nat.lanUdpCandidates().contains(endpoint) ? endpoint : "-";
    }

    static VntState stopped() {
        return new VntState(Status.STOPPED, null, null, null, "全部实例已停止", false,
                null, null, null, null, null);
    }
}
