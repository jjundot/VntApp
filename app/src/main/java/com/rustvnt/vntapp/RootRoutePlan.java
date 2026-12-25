package com.rustvnt.vntapp;

import com.vnt.VntNetwork;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

record RootRoutePlan(List<String> vpn, List<String> lan, List<String> smart, List<String> full,
                     List<Rule> policies, List<String> overseasDns, int dnsPort,
                     String tunDnsIp, boolean blockIpv6, boolean splitDns) {
    enum Mode { DIRECT, LAN, SMART, FULL, TUNNEL }

    record Rule(String source, Mode mode, int gatewayTag) {
        Rule(String source, Mode mode) { this(source, mode, 0); }
    }

    static RootRoutePlan load(VntNetwork network, RootRouteMode mode, boolean hotspot,
                              List<String> local, boolean pending, boolean startDns,
                              boolean kernelNat) throws Exception {
        JSONObject request = new JSONObject().put("mode", mode == RootRouteMode.MANUAL
                ? JSONObject.NULL : mode.value)
                .put("hotspot", hotspot).put("local", new JSONArray(local))
                .put("pending", pending).put("start_dns", startDns).put("kernel_nat", kernelNat);
        return fromJson(new JSONObject(network.androidRoutePlan(request.toString())));
    }

    static RootRoutePlan fromJson(JSONObject value) throws Exception {
        if (value.has("error")) throw new IllegalStateException(value.getString("error"));
        JSONArray rows = value.getJSONArray("policies");
        JSONObject tags = value.getJSONObject("gateway_tags");
        List<Rule> policies = new ArrayList<>();
        for (int index = 0; index < rows.length(); index++) {
            JSONObject row = rows.getJSONObject(index);
            policies.add(new Rule(row.getString("src"),
                    Mode.valueOf(row.getString("mode").toUpperCase(java.util.Locale.ROOT)),
                    tags.optInt(row.optString("gateway"))));
        }
        String tunDnsIp = value.isNull("tun_dns_ip") ? null : value.optString("tun_dns_ip", null);
        if (tunDnsIp != null && tunDnsIp.isBlank()) tunDnsIp = null;
        return new RootRoutePlan(strings(value, "vpn"), strings(value, "lan"), strings(value, "smart"),
                strings(value, "full"), List.copyOf(policies), strings(value, "overseas_dns"),
                value.optInt("dns_port"), tunDnsIp, value.optBoolean("block_ipv6", false),
                value.getBoolean("split_dns"));
    }

    boolean needsSystemRules() { return (splitDns && tunDnsIp == null) || !policies.isEmpty(); }

    private static List<String> strings(JSONObject value, String key) throws Exception {
        JSONArray values = value.getJSONArray(key);
        List<String> result = new ArrayList<>(values.length());
        for (int index = 0; index < values.length(); index++) result.add(values.getString(index));
        return List.copyOf(result);
    }
}
