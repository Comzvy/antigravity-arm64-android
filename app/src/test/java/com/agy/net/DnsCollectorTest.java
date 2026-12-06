package com.agy.net;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM unit tests for {@link DnsCollector}: fallback DNS servers (no Yandex
 * {@code 77.88.8.8}), IPv4-before-IPv6 ordering, deduplication, and scoped IPv6 filtering.
 */
public final class DnsCollectorTest {

    private static int passed = 0;

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) {
            throw new AssertionError(label + ": expected true");
        }
        passed++;
    }

    private static void assertFalse(String label, boolean cond) {
        if (cond) {
            throw new AssertionError(label + ": expected false");
        }
        passed++;
    }

    private static void testFallbackExcludesYandexAndIncludesCloudflareGoogleQuad9() {
        List<String> fallback = DnsCollector.collectDnsServers(null);
        assertFalse("fallback must not contain Yandex 77.88.8.8", fallback.contains("77.88.8.8"));
        assertTrue("fallback contains 1.1.1.1", fallback.contains("1.1.1.1"));
        assertTrue("fallback contains 8.8.8.8", fallback.contains("8.8.8.8"));
        assertTrue("fallback contains 9.9.9.9", fallback.contains("9.9.9.9"));
        assertTrue("fallback contains 1.0.0.1", fallback.contains("1.0.0.1"));
        assertEq("fallback exact order", Arrays.asList("1.1.1.1", "8.8.8.8", "9.9.9.9", "1.0.0.1"), fallback);

        List<String> emptyFinalized = DnsCollector.finalizeServers(
                Collections.<String>emptyList(), Collections.<String>emptyList());
        assertEq("finalizeServers empty uses fallback", DnsCollector.FALLBACK_DNS_SERVERS, emptyFinalized);
        assertFalse("finalizeServers returns mutable copy", emptyFinalized == DnsCollector.FALLBACK_DNS_SERVERS);
    }

    private static void testOrderingDedupAndScopedIpv6Filtering() throws Exception {
        List<String> ipv4 = new ArrayList<>();
        List<String> ipv6 = new ArrayList<>();

        InetAddress v6Primary = InetAddress.getByName("2606:4700:4700::1111");
        InetAddress v4Active = InetAddress.getByName("192.168.1.1");
        InetAddress v4Dup = InetAddress.getByName("192.168.1.1");
        InetAddress v4Secondary = InetAddress.getByName("10.0.0.1");
        InetAddress v6Dup = InetAddress.getByName("2606:4700:4700::1111");
        InetAddress v6Scoped = InetAddress.getByName("fe80::1%1");

        DnsCollector.addDnsAddresses(ipv4, ipv6, Arrays.asList(null, v6Primary, v4Active, v6Scoped));
        DnsCollector.addDnsAddresses(ipv4, ipv6, Arrays.asList(v4Dup, v4Secondary, v6Dup));
        DnsCollector.addDnsAddresses(ipv4, ipv6, null);

        List<String> servers = DnsCollector.finalizeServers(ipv4, ipv6);
        assertEq("server count", 3, servers.size());
        assertEq("first is active IPv4", "192.168.1.1", servers.get(0));
        assertEq("second is secondary IPv4", "10.0.0.1", servers.get(1));
        assertEq("third is unscoped IPv6", v6Primary.getHostAddress(), servers.get(2));
        for (String ip : servers) {
            assertFalse("scoped IPv6 dropped: " + ip, ip.indexOf('%') >= 0);
        }
    }

    public static void main(String[] args) throws Exception {
        testFallbackExcludesYandexAndIncludesCloudflareGoogleQuad9();
        testOrderingDedupAndScopedIpv6Filtering();
        System.out.println("DnsCollectorTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
