package com.vnt;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ReloadTypesTest {
    @Test
    public void parsesReloadPlanLevelsAndFields() throws Exception {
        ReloadPlan hot = ReloadPlan.fromJson(
                "{\"impact\":\"hot\",\"reconnect_fields\":[],\"changed_categories\":[\"routes\",\"policy\"]}");
        assertTrue(hot.hasChanges());
        assertTrue(hot.isHot());
        assertFalse(hot.isDeviceRestart());
        assertFalse(hot.isReconnect());
        assertEquals(List.of("routes", "policy"), hot.getChangedCategories());

        ReloadPlan device = ReloadPlan.fromJson(
                "{\"impact\":\"device_restart\",\"reconnect_fields\":[],\"changed_categories\":[\"device\"]}");
        assertTrue(device.hasChanges());
        assertTrue(device.isDeviceRestart());

        ReloadPlan reconnect = ReloadPlan.fromJson(
                "{\"impact\":\"reconnect\",\"reconnect_fields\":[\"password\",\"allow_ikev2\"],\"changed_categories\":[\"instance\"]}");
        assertTrue(reconnect.isReconnect());
        assertEquals(List.of("password", "allow_ikev2"), reconnect.getReconnectFields());

        ReloadPlan none = ReloadPlan.fromJson(
                "{\"impact\":\"none\",\"reconnect_fields\":[],\"changed_categories\":[]}");
        assertFalse(none.hasChanges());
    }

    @Test
    public void parsesReloadReportModes() throws Exception {
        ReloadReport hot = ReloadReport.fromJson(
                "{\"mode\":\"hot_reloaded\",\"reconnect_fields\":[],\"changed_categories\":[\"policy\"],\"route_count\":2,\"message\":\"热重载成功\"}");
        assertEquals(ReloadReport.Mode.HOT_RELOADED, hot.getMode());
        assertEquals(2, hot.getRouteCount());
        assertEquals("热重载成功", hot.getMessage());

        ReloadReport device = ReloadReport.fromJson(
                "{\"mode\":\"device_restarted\",\"reconnect_fields\":[],\"changed_categories\":[\"device\"],\"route_count\":1,\"message\":\"已重建 VPN 接口\"}");
        assertEquals(ReloadReport.Mode.DEVICE_RESTARTED, device.getMode());

        ReloadReport rebuilt = ReloadReport.fromJson(
                "{\"mode\":\"instance_rebuilt\",\"reconnect_fields\":[\"password\"],\"changed_categories\":[\"instance\"],\"route_count\":0,\"message\":\"已重建连接\"}");
        assertEquals(ReloadReport.Mode.INSTANCE_REBUILT, rebuilt.getMode());
        assertEquals(List.of("password"), rebuilt.getReconnectFields());
    }

    @Test
    public void parsesReloadFlagOnRuntimeChangeAndFailureOnApplyResult() throws Exception {
        RuntimeChange change = RuntimeChange.fromJson(new JSONObject(
                "{\"config\":{\"network_code\":\"n\",\"device_id\":\"d\",\"device_name\":\"phone\",\"ip\":\"10.26.0.2/24\",\"mtu\":1400},"
                        + "\"routes\":[\"192.168.1.0/24,10.26.0.1\"],"
                        + "\"needs_vpn_rebuild\":true,\"needs_instance_rebuild\":false,\"is_reload\":true}"));
        assertTrue(change.isReload());
        assertTrue(change.isVpnRebuild());
        assertFalse(change.isInstanceRebuild());

        ChangeApplyResult failedAlive = ChangeApplyResult.fromJson(
                "{\"action\":\"failed\",\"error\":\"bad route\",\"instance_alive\":true}");
        assertTrue(failedAlive.isFailed());
        assertTrue(failedAlive.isInstanceAlive());
        assertEquals("bad route", failedAlive.getError());

        ChangeApplyResult failedDead = ChangeApplyResult.fromJson(
                "{\"action\":\"failed\",\"error\":\"rebuild failed\",\"instance_alive\":false}");
        assertTrue(failedDead.isFailed());
        assertFalse(failedDead.isInstanceAlive());
    }
}
