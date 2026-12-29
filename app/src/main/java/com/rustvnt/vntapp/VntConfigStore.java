package com.rustvnt.vntapp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class VntConfigStore {
    private static final String PREFS = "vnt_profiles";
    private static final String KEY = "profiles";
    private final SharedPreferences preferences;

    VntConfigStore(Context context) {
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    synchronized List<Profile> all() {
        List<Profile> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences.getString(KEY, "[]"));
            for (int i = 0; i < array.length(); i++) result.add(Profile.fromStorage(array.getJSONObject(i)));
        } catch (Exception ignored) { }
        return result;
    }

    synchronized Profile find(String id) {
        for (Profile profile : all()) if (profile.id.equals(id)) return profile;
        return null;
    }

    synchronized String deviceId() {
        String id = preferences.getString("device_id", null);
        if (id == null || id.isBlank()) {
            id = UUID.randomUUID().toString();
            preferences.edit().putString("device_id", id).apply();
        }
        return id;
    }

    synchronized void save(Profile profile) {
        List<Profile> profiles = all();
        boolean replaced = false;
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).id.equals(profile.id)) {
                profiles.set(i, profile);
                replaced = true;
                break;
            }
        }
        if (!replaced) profiles.add(profile);
        write(profiles);
    }

    synchronized void delete(String id) {
        List<Profile> profiles = all();
        profiles.removeIf(profile -> profile.id.equals(id));
        write(profiles);
    }

    private void write(List<Profile> profiles) {
        JSONArray array = new JSONArray();
        for (Profile profile : profiles) array.put(profile.toStorage());
        preferences.edit().putString(KEY, array.toString()).apply();
    }

    static final class Profile {
        static final String MODE_MANUAL = "manual";
        static final String MODE_SUBSCRIPTION = "subscription";
        /** Rust 核心 P2P 栈的 IPv6 MTU 下限（vnt-core MIN_MTU），低于它的配置会被核心拒绝 */
        static final int MIN_MTU = 1280;
        static final int MAX_MTU = 9000;
        static final String DEFAULT_WS_HOST = "speedtest.cn";
        final String id;
        final String name;
        final String json;
        final String mode;
        final String subscription;
        final VpnDnsSettings dns;

        Profile(String id, String name, String json) {
            this(id, name, json, MODE_MANUAL, "");
        }

        Profile(String id, String name, String json, String mode, String subscription) {
            this(id, name, json, mode, subscription, VpnDnsSettings.DEFAULT);
        }

        Profile(String id, String name, String json, String mode, String subscription,
                VpnDnsSettings dns) {
            this.id = id;
            this.name = name;
            this.json = json;
            this.mode = MODE_SUBSCRIPTION.equals(mode) ? MODE_SUBSCRIPTION : MODE_MANUAL;
            this.subscription = subscription == null ? "" : subscription;
            this.dns = dns;
        }

        static Profile createSubscription(String name, String subscription, Profile existing) {
            String value = subscription == null ? "" : subscription.trim();
            if (!value.startsWith("vnt2://join/2/")) {
                throw new IllegalArgumentException("订阅链接格式无效");
            }
            String title = name == null || name.trim().isEmpty() ? "订阅配置" : name.trim();
            String id = existing == null ? UUID.randomUUID().toString() : existing.id;
            return new Profile(id, title, existing != null && existing.isSubscription() ? existing.json : "{}",
                    MODE_SUBSCRIPTION, value,
                    existing == null ? VpnDnsSettings.DEFAULT : existing.dns);
        }

        static Profile create(String name, String server, String code, String password,
                              String deviceId, String deviceName, String ip, int mtu, boolean compress,
                              boolean rtx, boolean fec, boolean noPunch, boolean noBroadcast, boolean allowIkev2,
                              boolean noTun, String peerAddress, String turn, String punchModel,
                              String outputRoutes, String inputRoutes, String subnetMapping,
                               boolean autoSyncSubnet, boolean advertiseWifiSubnet,
                               boolean systemWifiGateway, String certMode,
                               String tunnelPort, String portMapping, boolean allowMapping,
                               String udpStun, String tcpStun,
                               List<WifiSubnet.Selection> advertiseSubnets) throws Exception {
            validateBasicConfig(server, code, ip);
            validateMtu(mtu);
            JSONObject config = new JSONObject();
            JSONArray servers = new JSONArray();
            for (String value : server.split("[\\n,]")) if (!value.trim().isEmpty()) servers.put(value.trim());
            String fixedIp = ip.trim();
            config.put("server", servers);
            config.put("network_code", code.trim());
            if (!password.isEmpty()) config.put("password", password);
            if (deviceId.trim().isEmpty()) throw new IllegalArgumentException("设备 ID 不能为空");
            config.put("device_id", deviceId.trim());
            config.put("device_name", deviceName.trim().isEmpty() ? Build.MODEL : deviceName.trim());
            if (!fixedIp.isEmpty()) config.put("ip", fixedIp);
            config.put("mtu", mtu);
            config.put("compress", compress);
            config.put("rtx", rtx);
            config.put("fec", fec);
            config.put("no_punch", noPunch);
            config.put("no_broadcast", noBroadcast);
            config.put("allow_ikev2", allowIkev2);
            config.put("device_mode", noTun ? "no" : "tun");
            config.put("auto_sync_subnet", autoSyncSubnet);
            config.put("advertise_wifi_subnet", advertiseWifiSubnet || systemWifiGateway);
            config.put("system_wifi_gateway", systemWifiGateway);
            WifiSubnet.writeSelections(config, advertiseSubnets);
            config.put("allow_mapping", allowMapping);
            config.put("cert_mode", certMode.trim().isEmpty() ? "skip" : certMode.trim());
            config.put("ws_host", DEFAULT_WS_HOST);
            if (!tunnelPort.trim().isEmpty()) {
                int port = Integer.parseInt(tunnelPort.trim());
                if (port < 0 || port > 65535) throw new IllegalArgumentException("隧道端口必须在 0-65535 之间");
                config.put("tunnel_port", port);
            }
            JSONArray input = new JSONArray();
            for (String value : inputRoutes.split("[\\n]")) if (!value.trim().isEmpty()) input.put(value.trim());
            config.put("input", input);
            JSONArray output = new JSONArray();
            for (String value : outputRoutes.split("[\\n,]")) if (!value.trim().isEmpty()) output.put(value.trim());
            config.put("output", output);
            JSONArray peerAddresses = new JSONArray();
            for (String value : peerAddress.split("[\\n,]")) if (!value.trim().isEmpty()) peerAddresses.put(value.trim());
            config.put("peer_address", peerAddresses);
            JSONArray turns = new JSONArray();
            for (String value : turn.split("[\\n]")) if (!value.trim().isEmpty()) turns.put(value.trim());
            config.put("turn", turns);
            JSONArray punchModels = new JSONArray();
            for (String value : punchModel.split("[\\n]")) if (!value.trim().isEmpty()) punchModels.put(value.trim());
            config.put("punch_model", punchModels);
            JSONArray subnetMappings = new JSONArray();
            for (String value : subnetMapping.split("[\\n]")) if (!value.trim().isEmpty()) subnetMappings.put(value.trim());
            config.put("subnet_mapping", subnetMappings);
            JSONArray mappings = new JSONArray();
            for (String value : portMapping.split("[\\n]")) if (!value.trim().isEmpty()) mappings.put(value.trim());
            config.put("port_mapping", mappings);
            JSONArray udpStuns = new JSONArray();
            for (String value : udpStun.split("[\\n,]")) if (!value.trim().isEmpty()) udpStuns.put(value.trim());
            config.put("udp_stun", udpStuns);
            JSONArray tcpStuns = new JSONArray();
            for (String value : tcpStun.split("[\\n,]")) if (!value.trim().isEmpty()) tcpStuns.put(value.trim());
            config.put("tcp_stun", tcpStuns);
            String title = name.trim().isEmpty() ? code.trim() : name.trim();
            return new Profile(UUID.randomUUID().toString(), title, config.toString());
        }

        static void validateBasicConfig(String server, String code, String ip) {
            if (code.trim().isEmpty()) throw new IllegalArgumentException("网络编号不能为空");
            int serverCount = 0;
            for (String value : server.split("[\\n,]")) if (!value.trim().isEmpty()) serverCount++;
            if ((serverCount == 0 || serverCount > 1) && ip.trim().isEmpty()) {
                throw new IllegalArgumentException(serverCount == 0
                        ? "未配置服务器时必须填写虚拟 IP/CIDR"
                        : "配置多个服务器时必须填写虚拟 IP/CIDR");
            }
        }

        /** MTU 必须在 Rust 核心 P2P 栈下限与 VpnService 上限之间，否则核心会拒绝创建/应用。 */
        static void validateMtu(int mtu) {
            if (mtu < MIN_MTU || mtu > MAX_MTU) {
                throw new IllegalArgumentException(
                        "MTU 必须在 " + MIN_MTU + "-" + MAX_MTU + " 之间");
            }
        }

        static Profile createFromQr(String code, List<String> servers, int mtu, String password,
                                    boolean allowIkev2, String deviceId) throws Exception {
            return create(code, String.join("\n", servers), code, password, deviceId, Build.MODEL,
                    "", mtu, false, false, false, false, false, allowIkev2, false,
                    "", "", "", "", "", "", false, false, false,
                    "skip", "", "", false, "", "", null);
        }

        Profile withId(String existingId) { return new Profile(existingId, name, json, mode, subscription, dns); }

        Profile withClientRelay(boolean enabled) throws JSONException {
            JSONObject config = config().put("allow_client_relay", enabled);
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        Profile withWsHost(String wsHost) throws JSONException {
            String value = wsHost == null ? "" : wsHost.trim();
            JSONObject config = config().put("ws_host", value.isEmpty() ? DEFAULT_WS_HOST : value);
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        Profile withP2pPaths(JSONArray transports, JSONArray modes) throws JSONException {
            JSONObject config = config();
            config.put("p2p_transports", transports);
            config.put("p2p_connection_modes", modes);
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        Profile withRootRouteMode(RootRouteMode routeMode) throws JSONException {
            JSONObject config = config();
            if (routeMode == RootRouteMode.MANUAL) {
                config.remove("android_root_route_mode");
            } else {
                config.put("android_root_route_mode", routeMode.value);
            }
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        static boolean isDefaultRouteEntry(String entry) {
            if (entry == null) return false;
            int comma = entry.indexOf(',');
            String cidr = (comma >= 0 ? entry.substring(0, comma) : entry).trim();
            return "0.0.0.0/0".equals(cidr);
        }

        static String extractDefaultGateway(JSONArray input) {
            if (input == null) return "";
            for (int i = 0; i < input.length(); i++) {
                String entry = input.optString(i, "");
                int comma = entry.indexOf(',');
                if (comma >= 0 && isDefaultRouteEntry(entry)) {
                    return entry.substring(comma + 1).trim();
                }
            }
            return "";
        }

        static List<String> extractCustomInputRoutes(JSONArray input) {
            List<String> result = new ArrayList<>();
            if (input == null) return result;
            for (int i = 0; i < input.length(); i++) {
                String entry = input.optString(i, "").trim();
                if (!entry.isEmpty() && !isDefaultRouteEntry(entry)) {
                    result.add(entry);
                }
            }
            return result;
        }

        private static boolean isValidIpv4(String value) {
            String[] parts = value.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String part : parts) {
                if (!part.matches("0|[1-9][0-9]{0,2}")) return false;
                if (Integer.parseInt(part) > 255) return false;
            }
            return true;
        }

        Profile withSmartRouting(RootRouteMode routeMode, String defaultGateway,
                                 String domesticDns, String overseasDns,
                                 String directRoute, String directDomains, String overseasDomains,
                                 String geoipUrl) throws JSONException {
            JSONObject config = config();
            if (routeMode == RootRouteMode.MANUAL) {
                config.remove("android_root_route_mode");
            } else {
                config.put("android_root_route_mode", routeMode.value);
            }
            String gateway = defaultGateway == null ? "" : defaultGateway.trim();
            if (!gateway.isEmpty() && !isValidIpv4(gateway)) {
                throw new IllegalArgumentException("默认出口网关必须是有效的 IPv4 地址：" + gateway);
            }
            List<String> customInputs = extractCustomInputRoutes(config.optJSONArray("input"));
            JSONArray mergedInput = new JSONArray();
            if (!gateway.isEmpty()) mergedInput.put("0.0.0.0/0," + gateway);
            for (String entry : customInputs) mergedInput.put(entry);
            if (mergedInput.length() == 0 && isSubscription()) {
                config.remove("input");
            } else {
                config.put("input", mergedInput);
            }
            putStringList(config, "domestic_dns", splitTokens(domesticDns));
            putStringList(config, "overseas_dns", splitTokens(overseasDns));
            putStringList(config, "direct_route", splitLines(directRoute));
            putStringList(config, "direct_domains", splitLines(directDomains));
            putStringList(config, "overseas_domains", splitLines(overseasDomains));
            String trimmedGeoip = geoipUrl == null ? "" : geoipUrl.trim();
            if (trimmedGeoip.isEmpty()) config.remove("geoip_url");
            else config.put("geoip_url", trimmedGeoip);
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        private static List<String> splitTokens(String raw) {
            if (raw == null || raw.isBlank()) return List.of();
            List<String> list = new ArrayList<>();
            for (String token : raw.split("[\\s,，]+")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) list.add(trimmed);
            }
            return list;
        }

        private static List<String> splitLines(String raw) {
            if (raw == null || raw.isBlank()) return List.of();
            List<String> list = new ArrayList<>();
            for (String line : raw.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) list.add(trimmed);
            }
            return list;
        }

        private static void putStringList(JSONObject config, String key, List<String> values) throws JSONException {
            if (values.isEmpty()) {
                config.remove(key);
            } else {
                JSONArray array = new JSONArray();
                for (String value : values) array.put(value);
                config.put(key, array);
            }
        }

        Profile withHotspotRules(boolean enabled, boolean kernelNat, String text) throws JSONException {
            JSONObject config = config();
            if (enabled) config.put("system_wifi_gateway", true);
            else config.remove("system_wifi_gateway");
            if (kernelNat) config.remove("android_kernel_nat");
            else config.put("android_kernel_nat", false);
            JSONArray rules = new JSONArray();
            for (String line : text.split("\\r?\\n")) {
                if (!line.trim().isEmpty()) rules.put(line.trim());
            }
            if (rules.length() == 0) config.remove("lan_policies");
            else config.put("lan_policies", rules);
            return new Profile(id, name, config.toString(), mode, subscription, dns);
        }

        Profile withDns(VpnDnsSettings settings) {
            settings.servers(); // Validate before persisting an enabled configuration.
            return new Profile(id, name, json, mode, subscription, settings);
        }

        boolean isSubscription() { return MODE_SUBSCRIPTION.equals(mode); }

        JSONObject config() {
            try { return new JSONObject(json); } catch (Exception error) { return new JSONObject(); }
        }

        JSONObject toStorage() {
            try {
                JSONObject value = new JSONObject().put("id", id).put("name", name).put("mode", mode)
                        .put("vpn_dns_enabled", dns.enabled)
                        .put("vpn_dns_servers", dns.customServers);
                if (isSubscription()) {
                    value.put("subscription", subscription);
                    value.put("allow_client_relay", config().optBoolean("allow_client_relay"));
                    String rootRouteMode = config().optString("android_root_route_mode");
                    if (!rootRouteMode.isEmpty()) value.put("android_root_route_mode", rootRouteMode);
                    if (config().optBoolean("system_wifi_gateway")) value.put("system_wifi_gateway", true);
                    if (!config().optBoolean("android_kernel_nat", true)) value.put("android_kernel_nat", false);
                    for (String listKey : new String[] {
                            "input", "lan_policies", "domestic_dns", "overseas_dns",
                            "direct_route", "direct_domains", "overseas_domains",
                            "p2p_transports", "p2p_connection_modes"
                    }) {
                        if (config().has(listKey)) value.put(listKey, config().getJSONArray(listKey));
                    }
                    String geoipUrl = config().optString("geoip_url", "").trim();
                    if (!geoipUrl.isEmpty()) value.put("geoip_url", geoipUrl);
                } else {
                    value.put("json", json);
                }
                return value;
            }
            catch (Exception impossible) { return new JSONObject(); }
        }

        static Profile fromStorage(JSONObject value) {
            String mode = value.optString("mode", MODE_MANUAL);
            String json = value.optString("json", "{}");
            if (MODE_SUBSCRIPTION.equals(mode)) {
                try {
                    JSONObject local = new JSONObject(json);
                    if (value.optBoolean("allow_client_relay")) {
                        local.put("allow_client_relay", true);
                    } else if (value.has("allow_client_relay")) {
                        local.remove("allow_client_relay");
                    }
                    if (value.has("android_root_route_mode")) {
                        local.put("android_root_route_mode", value.optString("android_root_route_mode"));
                    }
                    if (value.optBoolean("system_wifi_gateway")) local.put("system_wifi_gateway", true);
                    if (value.has("android_kernel_nat")) local.put("android_kernel_nat",
                            value.optBoolean("android_kernel_nat", true));
                    for (String listKey : new String[] {
                            "input", "lan_policies", "domestic_dns", "overseas_dns",
                            "direct_route", "direct_domains", "overseas_domains",
                            "p2p_transports", "p2p_connection_modes"
                    }) {
                        if (value.has(listKey)) local.put(listKey, value.getJSONArray(listKey));
                    }
                    if (value.has("geoip_url")) local.put("geoip_url", value.optString("geoip_url"));
                    json = local.toString();
                } catch (JSONException ignored) {
                    json = "{}";
                }
            }
            return new Profile(value.optString("id"), value.optString("name"),
                    json, mode, value.optString("subscription"),
                    new VpnDnsSettings(value.optBoolean("vpn_dns_enabled", true),
                            value.optString("vpn_dns_servers", "")));
        }
    }
}
