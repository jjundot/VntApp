package com.rustvnt.vntapp;

import android.util.Log;

/**
 * Owns the IPv6 firewall rules for a root routing session. The root shell
 * restores the firewall on stdin EOF, including when Android kills the app.
 */
final class RootIpv6Guard implements AutoCloseable {
    private final RootAccess.Session session;

    private RootIpv6Guard(RootAccess.Session session) {
        this.session = session;
    }

    static RootIpv6Guard start() throws Exception {
        return new RootIpv6Guard(RootAccess.openSession(script()));
    }

    boolean isAlive() {
        return session.isAlive();
    }

    @Override public void close() {
        try {
            session.close();
        } catch (Exception error) {
            Log.w("VNT", "IPv6 拦截清理失败", error);
        }
    }

    static String script() {
        return """
                chain=VNTAPP_IPV6
                clean() {
                    for parent in OUTPUT FORWARD; do
                        while ip6tables -w -C "$parent" -j "$chain" 2>/dev/null; do
                            ip6tables -w -D "$parent" -j "$chain" || return 1
                        done
                    done
                    if ip6tables -w -S "$chain" >/dev/null 2>&1; then
                        ip6tables -w -F "$chain" && ip6tables -w -X "$chain" || return 1
                    fi
                }
                clean || exit 1
                trap 'status=$?; clean || exit 1; exit "$status"' EXIT
                trap 'exit 1' HUP INT TERM
                ip6tables -w -N "$chain" || exit 1
                ip6tables -w -A "$chain" -d ::1/128 -j RETURN || exit 1
                ip6tables -w -A "$chain" -d fe80::/10 -j RETURN || exit 1
                ip6tables -w -A "$chain" -d ff02::/16 -j RETURN || exit 1
                ip6tables -w -A "$chain" -j REJECT --reject-with icmp6-adm-prohibited || exit 1
                ip6tables -w -I OUTPUT 1 -j "$chain" || exit 1
                ip6tables -w -I FORWARD 1 -j "$chain" || exit 1
                echo VNT_ROOT_READY
                cat >/dev/null
                """;
    }
}
