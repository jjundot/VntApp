package com.rustvnt.vntapp;

import org.junit.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public class VpnDiagnosticsTest {
    @Test public void diffIgnoresTimeAndKeepsRuleFamiliesSeparate() {
        String diff = VpnDiagnostics.compare("--- observed=1\nBuilder source=runtime mode=MANUAL\nDNS=198.18.0.2\n/system/bin/ip -4 rule show\nlookup 123",
                "--- observed=2\nBuilder source=cold mode=MANUAL\nDNS=system\n/system/bin/ip -6 rule show\nlookup 123");
        assertFalse(diff.contains("observed"));
        assertFalse(diff.contains("Builder"));
        assertTrue(diff.contains("- DNS=198.18.0.2"));
        assertTrue(diff.contains("+ DNS=system"));
        assertTrue(diff.contains("- /system/bin/ip -4 rule show lookup 123"));
        assertTrue(diff.contains("+ /system/bin/ip -6 rule show lookup 123"));
    }

    @Test public void boundedRoutesStillDetectDnsAndDefaultRoutes() {
        List<String> routes = new ArrayList<>();
        for (int i = 0; i < 80; i++) routes.add("10.1.1." + i + "/32");
        routes.add("198.18.0.2/32");
        routes.add("0.0.0.0/0,10.0.0.1");
        String summary = VpnDiagnostics.summarize(routes);
        assertTrue(summary.contains("default4=true"));
        assertTrue(summary.contains("virtualDnsHostRoute=true"));
        assertTrue(summary.contains("first 64"));
        java.util.Collections.reverse(routes);
        assertEquals(summary, VpnDiagnostics.summarize(routes));
    }

    @Test public void resolverDoesNotIncludeLookups() {
        assertTrue(VpnDiagnostics.denied("Permission Denial: cannot dump"));
        assertTrue(VpnDiagnostics.denied("RTNETLINK answers: Operation not permitted"));
        assertNull(VpnDiagnostics.resolverField("query private.example"));
        assertEquals("resolver address=198.18.0.2",
                VpnDiagnostics.resolverField("198.18.0.2 private.example"));
    }

    @Test public void matchesHotAndColdAcrossStopOnlyInSameMode() {
        VpnDiagnostics.remember("runtime-new-fd", RootRouteMode.MANUAL, "DNS=hot");
        VpnDiagnostics.remember("stop-requested", RootRouteMode.MANUAL, "DNS=stop");
        VpnDiagnostics.remember("cold-start", RootRouteMode.SMART, "DNS=other");
        assertFalse(VpnDiagnostics.historyText().contains("+ DNS=other"));
        VpnDiagnostics.remember("cold-start", RootRouteMode.MANUAL, "DNS=cold");
        assertTrue(VpnDiagnostics.historyText().contains("- DNS=hot\n+ DNS=cold"));
    }
}
