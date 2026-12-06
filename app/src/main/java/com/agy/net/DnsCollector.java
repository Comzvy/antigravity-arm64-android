package com.agy.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * All visible DNS servers (active network first, then every other), IPv4
 * ordered before IPv6 and de-duplicated. Scoped IPv6 addresses are dropped.
 * Falls back to 1.1.1.1 / 8.8.8.8 / 9.9.9.9 / 1.0.0.1 when nothing is visible.
 */
public final class DnsCollector {

    private static final String TAG = "DnsCollector";

    /**
     * Public DNS fallbacks when Android exposes no active link DNS servers.
     * The first three entries cover distinct providers (Cloudflare, Google, Quad9)
     * within POSIX/Go's 3-nameserver resolv.conf limit, followed by Cloudflare secondary.
     */
    static final List<String> FALLBACK_DNS_SERVERS = Collections.unmodifiableList(
            Arrays.asList("1.1.1.1", "8.8.8.8", "9.9.9.9", "1.0.0.1"));

    private DnsCollector() {
    }

    public static List<String> collectDnsServers(Context context) {
        List<String> ipv4 = new ArrayList<>();
        List<String> ipv6 = new ArrayList<>();
        if (context != null) {
            try {
                ConnectivityManager cm =
                        (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        addDns(ipv4, ipv6, cm.getLinkProperties(active));
                    }
                    for (Network network : cm.getAllNetworks()) {
                        addDns(ipv4, ipv6, cm.getLinkProperties(network));
                    }
                }
            } catch (SecurityException e) {
                Log.w(TAG, "ACCESS_NETWORK_STATE missing; using fallback DNS", e);
            } catch (Exception e) {
                Log.w(TAG, "DNS discovery failed", e);
            }
        }
        return finalizeServers(ipv4, ipv6);
    }

    private static void addDns(List<String> ipv4, List<String> ipv6, LinkProperties link) {
        if (link == null) {
            return;
        }
        addDnsAddresses(ipv4, ipv6, link.getDnsServers());
    }

    static void addDnsAddresses(List<String> ipv4, List<String> ipv6,
                                Iterable<? extends InetAddress> addresses) {
        if (addresses == null) {
            return;
        }
        for (InetAddress addr : addresses) {
            if (addr == null) {
                continue;
            }
            String ip = addr.getHostAddress();
            if (ip == null || ip.isEmpty() || ip.indexOf('%') >= 0) {
                continue;
            }
            if (addr instanceof Inet4Address) {
                if (!ipv4.contains(ip)) {
                    ipv4.add(ip);
                }
            } else if (addr instanceof Inet6Address) {
                if (!ipv6.contains(ip)) {
                    ipv6.add(ip);
                }
            }
        }
    }

    static List<String> finalizeServers(List<String> ipv4, List<String> ipv6) {
        List<String> servers = new ArrayList<>(ipv4.size() + ipv6.size());
        servers.addAll(ipv4);
        servers.addAll(ipv6);
        if (servers.isEmpty()) {
            servers.addAll(FALLBACK_DNS_SERVERS);
        }
        return servers;
    }
}
