package com.rustvnt.vntapp;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

public class VpnRouteSetTest {
    @Test public void androidRoutesExcludeLocalOutputSubnets() {
        List<VpnRouteSet.Route> routes = VpnRouteSet.build(
                "10.26.0.8", 24,
                List.of("192.168.1.42/24"),
                List.of("172.16.0.0/16,10.26.0.2"),
                List.of("192.168.1.0/24,10.26.0.3", "172.16.0.0/16,10.26.0.2"));
        assertEquals(
                List.of("10.26.0.0/24", "172.16.0.0/16", "192.168.1.0/24"),
                routes.stream().map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));
    }

    @Test public void buildWithoutOutputStillKeepsInputAndSynced() {
        List<VpnRouteSet.Route> routes = VpnRouteSet.build(
                "10.26.0.8", 24,
                List.of("172.16.0.0/16,10.26.0.2"),
                List.of("10.10.0.0/24,10.26.0.9"));
        assertEquals(
                List.of("10.26.0.0/24", "172.16.0.0/16", "10.10.0.0/24"),
                routes.stream().map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));
    }

    @Test public void targetChangeDoesNotChangeAndroidCidrSet() {
        Set<String> first = VpnRouteSet.cidrs(List.of("192.168.0.0/24,10.26.0.2"));
        Set<String> second = VpnRouteSet.cidrs(List.of("192.168.0.0/24,10.26.0.9"));
        assertEquals(first, second);
    }

    @Test public void rebuildAlwaysKeepsVirtualNetworkRoute() {
        assertEquals(
                List.of("10.26.0.0/24", "192.168.1.0/24"),
                VpnRouteSet.rebuild(
                                "10.26.0.8", 24,
                                List.of("192.168.1.42/24,10.26.0.2"))
                        .stream().map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));
    }

    @Test public void keepsOverlappingCidrsForLongestPrefixRouting() {
        assertEquals(
                Set.of("192.168.0.0/24", "192.168.0.0/25"),
                VpnRouteSet.cidrs(List.of(
                        "192.168.0.0/24,10.26.0.2",
                        "192.168.0.0/25,10.26.0.3")));
    }

    @Test public void rejectsInvalidIpv4Route() {
        assertThrows(IllegalArgumentException.class,
                () -> VpnRouteSet.cidrs(List.of("192.168.999.0/24,10.26.0.2")));
    }

    @Test public void rootModesApplyToBothConfiguredAndSyncedRoutes() {
        List<String> effective = List.of("0.0.0.0/0,10.26.0.2",
                "172.16.0.0/16,10.26.0.2", "192.168.8.0/24,10.26.0.3");
        for (RootRouteMode mode : List.of(RootRouteMode.DIRECT, RootRouteMode.LAN)) {
            assertEquals(List.of("10.26.0.0/24", "172.16.0.0/16", "192.168.8.0/24"),
                    mode.routes("10.26.0.8", 24, effective).stream()
                            .map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));
        }
        assertTrue(RootRouteMode.FULL.routes("10.26.0.8", 24, effective).stream()
                .anyMatch(route -> route.prefix() == 0));
        assertThrows(IllegalArgumentException.class,
                () -> RootRouteMode.FULL.routes("10.26.0.8", 24,
                        List.of("192.168.8.0/24,10.26.0.3")));
    }

    @Test public void complementCoversExactDisjointIpv4Space() {
        assertEquals(List.of("0.0.0.0/0"),
                VpnRouteSet.complement(List.of()).stream()
                        .map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));
        assertTrue(VpnRouteSet.complement(List.of(new VpnRouteSet.Route("0.0.0.0", 0))).isEmpty());

        List<VpnRouteSet.Route> lan = List.of(
                VpnRouteSet.parse("192.168.226.0/24"),
                VpnRouteSet.parse("192.168.60.0/24"),
                VpnRouteSet.parse("198.18.0.2/32"));
        List<VpnRouteSet.Route> excluded = VpnRouteSet.complement(lan);
        assertFalse(excluded.isEmpty());
        // Double complement must recover the exact sorted disjoint included set.
        List<VpnRouteSet.Route> roundTrip = VpnRouteSet.complement(excluded);
        assertEquals(
                List.of("192.168.60.0/24", "192.168.226.0/24", "198.18.0.2/32"),
                roundTrip.stream().map(VpnRouteSet.Route::cidr).collect(Collectors.toList()));

        // Overlapping and adjacent routes merge cleanly without overflowing 255.255.255.255.
        List<VpnRouteSet.Route> edges = List.of(
                VpnRouteSet.parse("0.0.0.0/1"),
                VpnRouteSet.parse("128.0.0.0/2"),
                VpnRouteSet.parse("192.0.0.0/3"),
                VpnRouteSet.parse("224.0.0.0/4"),
                VpnRouteSet.parse("240.0.0.0/4"));
        assertTrue(VpnRouteSet.complement(edges).isEmpty());
    }

    @Test public void androidExcludeRoutesOmitsLoopback() {
        List<VpnRouteSet.Route> reservedAndPrivate = List.of(
                VpnRouteSet.parse("0.0.0.0/8"),
                VpnRouteSet.parse("127.0.0.0/8"),
                VpnRouteSet.parse("169.254.0.0/16"),
                VpnRouteSet.parse("192.168.0.0/16"),
                VpnRouteSet.parse("224.0.0.0/4"),
                VpnRouteSet.parse("240.0.0.0/4"));
        List<VpnRouteSet.Route> fullIncluded = VpnRouteSet.complement(reservedAndPrivate);
        List<String> excluded = VpnRouteSet.androidExcludeRoutes(fullIncluded).stream()
                .map(VpnRouteSet.Route::cidr).collect(Collectors.toList());
        assertEquals(
                List.of("0.0.0.0/8", "169.254.0.0/16", "192.168.0.0/16", "224.0.0.0/3"),
                excluded);
        assertTrue(excluded.stream().noneMatch(c -> c.startsWith("127.")));
    }
}
