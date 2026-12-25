package com.rustvnt.vntapp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class RootIpv4RoutesTest {
    @Test public void hotspotSpecificModesKeepSourcesAndFallBackToAndroid() {
        String script = RootIpv4Routes.script("tun0", "10.26.0.8", List.of(
                new WifiSubnet.LocalSubnet("ap0", WifiSubnet.Kind.HOTSPOT,
                        new WifiSubnet.Cidr("192.168.43.0", 24))), sample(), RootRouteMode.SMART, true, null);
        assertTrue(script.contains("pref 9500 iif ap0 from 192.168.43.10/32 lookup 40262"));
        assertTrue(script.contains("pref 9501 iif ap0 from 192.168.43.10/32 goto 9701"));
        assertTrue(script.contains("from 192.168.43.11/32 unreachable"));
        assertTrue(script.contains("-s 192.168.43.11/32 -p tcp --dport 53 -j DNAT --to-destination 1.1.1.1"));
        assertTrue(script.contains("-s 192.168.43.11/32 -j DSCP --set-dscp 2"));
        assertTrue(script.contains("VNTAPP_GW_FWD -d 192.168.69.0/24 -j RETURN"));
        assertTrue(script.indexOf("VNTAPP_GW_FWD -d 192.168.69.0/24 -j RETURN")
                < script.indexOf("-s 192.168.43.11/32 -j DSCP --set-dscp 2"));
        assertTrue(script.contains("-s 192.168.43.0/24 -j SNAT --to-source 10.26.0.8"));
        assertTrue(script.contains("-i ap0 -p udp --dport 53 -j DNAT --to-destination 10.26.0.8:5300"));
    }

    @Test public void phoneSmartDnsNeedsNoHotspotAndUsesTheTunnelSource() {
        String script = RootIpv4Routes.script("tun0", "10.26.0.8", List.of(),
                sample(), RootRouteMode.SMART, true, null);
        assertTrue(script.contains("from 10.26.0.8/32 to 1.1.1.1/32 iif lo lookup 40266"));
        assertTrue(script.contains("from 10.26.0.8/32 to 1.1.1.1/32 iif lo unreachable"));
        assertTrue(script.contains("-p tcp --dport 53 -j DNAT --to-destination 10.26.0.8:5300"));
        assertFalse(script.contains("-j MASQUERADE"));
        assertThrows(IllegalArgumentException.class,
                () -> RootIpv4Routes.script("tun0; exit", "10.26.0.8", List.of(),
                        sample(), RootRouteMode.SMART, true, null));
    }

    @Test public void disablingNatKeepsDeviceRoutingWithoutSourceTranslation() {
        String script = RootIpv4Routes.script("tun0", "10.26.0.8", List.of(
                new WifiSubnet.LocalSubnet("ap0", WifiSubnet.Kind.HOTSPOT,
                        new WifiSubnet.Cidr("192.168.43.0", 24))),
                sample(), RootRouteMode.SMART, false, null);
        assertTrue(script.contains("from 192.168.43.11/32 lookup 40265"));
        assertFalse(script.contains("-j SNAT"));
        assertFalse(script.contains("-j DSCP"));
    }

    static RootRoutePlan sample() {
        return new RootRoutePlan(List.of("64.0.0.0/2"), List.of("10.26.0.0/24", "192.168.69.0/24"),
                List.of("64.0.0.0/2", "10.26.0.0/24"), List.of(), List.of(
                        new RootRoutePlan.Rule("192.168.43.10/32", RootRoutePlan.Mode.DIRECT),
                        new RootRoutePlan.Rule("192.168.43.11/32", RootRoutePlan.Mode.TUNNEL, 2)
                ), List.of("1.1.1.1"), 5300, null, false, true);
    }
}
