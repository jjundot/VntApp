package com.rustvnt.vntapp;

import static org.junit.Assert.fail;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.json.JSONArray;
import org.json.JSONObject;

public class VntConfigStoreTest {
    @Test public void existingProfilesDefaultToDnsTakeover() throws Exception {
        VntConfigStore.Profile profile = VntConfigStore.Profile.fromStorage(
                new JSONObject().put("id", "old").put("name", "旧配置").put("json", "{}"));
        assertTrue(profile.dns.enabled);
        assertEquals(java.util.List.of("8.8.8.8", "1.1.1.1"), profile.dns.servers());
    }

    @Test public void dnsSettingsRoundTripForManualAndSubscriptionProfiles() throws Exception {
        for (String mode : java.util.List.of("manual", "subscription")) {
            VntConfigStore.Profile profile = new VntConfigStore.Profile(
                    "id", "name", "{}", mode, "vnt2://join/2/example")
                    .withDns(new VpnDnsSettings(false, "10.26.0.3"));
            VntConfigStore.Profile restored = VntConfigStore.Profile.fromStorage(profile.toStorage());
            org.junit.Assert.assertFalse(restored.dns.enabled);
            assertEquals("10.26.0.3", restored.dns.customServers);
            assertEquals(mode, restored.mode);
            assertEquals("{}", restored.json);
        }
    }

    @Test public void changingSubscriptionAndIdentityKeepsLocalDnsSettings() {
        VntConfigStore.Profile profile = VntConfigStore.Profile.createSubscription(
                "name", "vnt2://join/2/old", null)
                .withDns(new VpnDnsSettings(true, "10.26.0.3"));
        VntConfigStore.Profile updated = VntConfigStore.Profile.createSubscription(
                "renamed", "vnt2://join/2/new", profile).withId("replacement");
        assertEquals("10.26.0.3", updated.dns.customServers);
        assertEquals("{}", updated.json);
        org.junit.Assert.assertFalse(updated.toStorage().has("json"));
    }

    @Test public void subscriptionRelaySettingRoundTripsWithoutSavingRemoteConfig() throws Exception {
        VntConfigStore.Profile profile = VntConfigStore.Profile.createSubscription(
                "name", "vnt2://join/2/example", null).withClientRelay(true);
        JSONObject stored = profile.toStorage();
        org.junit.Assert.assertFalse(stored.has("json"));
        assertTrue(VntConfigStore.Profile.fromStorage(stored)
                .config().optBoolean("allow_client_relay"));
    }

    @Test public void connectionPoliciesRoundTripWithAnExplicitEmptyList() throws Exception {
        for (String mode : java.util.List.of("manual", "subscription")) {
            VntConfigStore.Profile profile = new VntConfigStore.Profile(
                    "id", "name", "{}", mode, "vnt2://join/2/example")
                    .withP2pPaths(new JSONArray().put("tcp6").put("tcp4"), new JSONArray());
            VntConfigStore.Profile restored = VntConfigStore.Profile.fromStorage(profile.toStorage());
            assertEquals("[\"tcp6\",\"tcp4\"]", restored.config().getJSONArray("p2p_transports").toString());
            assertEquals(0, restored.config().getJSONArray("p2p_connection_modes").length());
            JSONObject defaults = restored.withP2pPaths(null, null).config();
            org.junit.Assert.assertFalse(defaults.has("p2p_transports"));
            org.junit.Assert.assertFalse(defaults.has("p2p_connection_modes"));
        }
    }

    @Test public void subscriptionRootModeRoundTripsAsLocalSetting() throws Exception {
        VntConfigStore.Profile profile = VntConfigStore.Profile.createSubscription(
                "name", "vnt2://join/2/example", null).withRootRouteMode(RootRouteMode.FULL);
        JSONObject stored = profile.toStorage();
        org.junit.Assert.assertFalse(stored.has("json"));
        VntConfigStore.Profile restored = VntConfigStore.Profile.fromStorage(stored);
        assertEquals("full", restored.config().optString("android_root_route_mode"));
        org.junit.Assert.assertFalse(restored.withRootRouteMode(RootRouteMode.MANUAL)
                .toStorage().has("android_root_route_mode"));
    }

    @Test public void allowsOneServerWithoutExplicitIp() throws Exception {
        validate("quic://vpn.example.com:29872", "");
        validate("ws://vpn.example.com:29872", "");
        validate("ws://vpn.example.com:29872/speed/doAnalsLoad.do", "");
    }

    @Test public void defaultsWsHostToSpeedtestCnAndSupportsOverride() throws Exception {
        VntConfigStore.Profile profile = VntConfigStore.Profile.create(
                "test", "ws://1.2.3.4:29872", "net", "", "dev", "phone",
                "", 1380, false, false, false, true, false, false, false,
                "", "", "", "", "", "", false, false, false,
                "skip", "", "", false, "", "", null);
        assertEquals("speedtest.cn", profile.config().optString("ws_host"));
        assertEquals("custom.example.com",
                profile.withWsHost(" custom.example.com ").config().optString("ws_host"));
        assertEquals("speedtest.cn",
                profile.withWsHost("   ").config().optString("ws_host"));
    }

    @Test public void rejectsNoServerWithoutExplicitIp() {
        assertInvalid("", "", "未配置服务器时必须填写虚拟 IP/CIDR");
    }

    @Test public void rejectsMultipleServersWithoutExplicitIp() {
        assertInvalid("quic://one.example:29872\nquic://two.example:29872", "",
                "配置多个服务器时必须填写虚拟 IP/CIDR");
    }

    @Test public void allowsNoOrMultipleServersWithExplicitIp() throws Exception {
        validate("", "10.26.0.2/24");
        validate("quic://one.example:29872\nquic://two.example:29872", "10.26.0.3/24");
    }

    @Test public void rejectsBlankNetworkCode() {
        assertInvalid("quic://vpn.example.com:29872", "", "网络编号不能为空", " ");
    }

    @Test public void createsExclusiveSubscriptionProfile() {
        VntConfigStore.Profile profile = VntConfigStore.Profile.createSubscription(
                "公司网络", "vnt2://join/2/example", null);
        assertTrue(profile.isSubscription());
        assertEquals("{}", profile.json);
        assertEquals("vnt2://join/2/example", profile.subscription);
    }

    @Test public void changingSubscriptionKeepsProfileIdentity() {
        VntConfigStore.Profile original = new VntConfigStore.Profile(
                "id", "公司网络", "{}", VntConfigStore.Profile.MODE_SUBSCRIPTION,
                "vnt2://join/2/old");
        VntConfigStore.Profile renamed = VntConfigStore.Profile.createSubscription(
                "新名称", "vnt2://join/2/old", original);
        assertEquals("id", renamed.id);
        assertEquals("新名称", renamed.name);
        assertEquals("vnt2://join/2/old", renamed.subscription);
    }

    @Test public void rejectsNonSubscriptionLink() {
        try {
            VntConfigStore.Profile.createSubscription("bad", "https://example.com/config", null);
            fail("Expected subscription validation to fail");
        } catch (IllegalArgumentException error) {
            assertEquals("订阅链接格式无效", error.getMessage());
        }
    }

    @Test public void rejectsLegacySubscriptionLink() {
        try {
            VntConfigStore.Profile.createSubscription("bad", "vnt2://join/1/legacy", null);
            fail("Expected legacy subscription link to be rejected");
        } catch (IllegalArgumentException error) {
            assertEquals("订阅链接格式无效", error.getMessage());
        }
    }

    @Test public void rejectsMtuBelowCoreMinimum() {
        assertInvalidMtu(1279);
    }

    @Test public void rejectsMtuAboveInterfaceMaximum() {
        assertInvalidMtu(9001);
    }

    @Test public void acceptsCoreMtuRange() {
        VntConfigStore.Profile.validateMtu(1280);
        VntConfigStore.Profile.validateMtu(9000);
    }

    private static void assertInvalidMtu(int mtu) {
        try {
            VntConfigStore.Profile.validateMtu(mtu);
            fail("Expected MTU validation to fail");
        } catch (Exception error) {
            assertEquals("MTU 必须在 1280-9000 之间", error.getMessage());
        }
    }

    private static void validate(String servers, String ip) {
        VntConfigStore.Profile.validateBasicConfig(servers, "team-prod-net", ip);
    }

    private static void assertInvalid(String servers, String ip, String expectedMessage) {
        assertInvalid(servers, ip, expectedMessage, "team-prod-net");
    }

    @Test
    public void subscriptionProfilePersistsSmartRoutingFields() throws Exception {
        VntConfigStore.Profile sub = VntConfigStore.Profile.createSubscription(
                        "测试订阅", "vnt2://join/2/eyJ2IjoyfQ", null)
                .withSmartRouting(RootRouteMode.SMART,
                        "10.26.0.9",
                        "223.5.5.5, 119.29.29.29",
                        "8.8.8.8 1.1.1.1",
                        "100.64.0.0/10\n192.168.99.0/24",
                        "example.cn\nfull:api.example.cn",
                        "openai.com",
                        "https://example.com/cn.txt");
        VntConfigStore.Profile restored = VntConfigStore.Profile.fromStorage(sub.toStorage());
        org.json.JSONObject cfg = restored.config();
        org.junit.Assert.assertEquals("smart", cfg.getString("android_root_route_mode"));
        org.junit.Assert.assertEquals("10.26.0.9",
                VntConfigStore.Profile.extractDefaultGateway(cfg.optJSONArray("input")));
        org.junit.Assert.assertTrue(
                VntConfigStore.Profile.extractCustomInputRoutes(cfg.optJSONArray("input")).isEmpty());
        org.junit.Assert.assertEquals("223.5.5.5", cfg.getJSONArray("domestic_dns").getString(0));
        org.junit.Assert.assertEquals("119.29.29.29", cfg.getJSONArray("domestic_dns").getString(1));
        org.junit.Assert.assertEquals("8.8.8.8", cfg.getJSONArray("overseas_dns").getString(0));
        org.junit.Assert.assertEquals("100.64.0.0/10", cfg.getJSONArray("direct_route").getString(0));
        org.junit.Assert.assertEquals("example.cn", cfg.getJSONArray("direct_domains").getString(0));
        org.junit.Assert.assertEquals("openai.com", cfg.getJSONArray("overseas_domains").getString(0));
        org.junit.Assert.assertEquals("https://example.com/cn.txt", cfg.getString("geoip_url"));
    }

    @Test
    public void defaultExitGatewayIsSeparatedFromCustomInputRoutes() throws Exception {
        VntConfigStore.Profile manual = VntConfigStore.Profile.create(
                "test", "tcp://1.2.3.4:29872", "net", "", "dev", "phone",
                "", 1380, false, false, false, false, false, false, false,
                "", "", "", "", "192.168.2.0/24,10.26.0.3", "",
                false, false, false, "skip", "", "", false, "", "", null)
                .withSmartRouting(RootRouteMode.SMART, "10.26.0.9", "", "", "", "", "", "");
        org.json.JSONArray input = manual.config().getJSONArray("input");
        org.junit.Assert.assertEquals("10.26.0.9", VntConfigStore.Profile.extractDefaultGateway(input));
        org.junit.Assert.assertEquals(java.util.List.of("192.168.2.0/24,10.26.0.3"),
                VntConfigStore.Profile.extractCustomInputRoutes(input));
    }

    private static void assertInvalid(String servers, String ip, String expectedMessage, String networkCode) {
        try {
            VntConfigStore.Profile.validateBasicConfig(servers, networkCode, ip);
            fail("Expected configuration validation to fail");
        } catch (Exception error) {
            org.junit.Assert.assertEquals(expectedMessage, error.getMessage());
        }
    }
}
