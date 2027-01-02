package com.scaleguard.server.http.router;

import java.util.ArrayList;
import java.util.List;

/**
 * A large, fixed set of IPv4 addresses and ranges, built once and asked many times: the addresses of a reputation
 * list. Overlapping and adjacent ranges are merged and kept sorted, so a lookup is one binary search with nothing
 * allocated, whatever the size of the list. ({@code CidrSet} walks its entries one by one, which suits a handful.)
 * <p>
 * shortcut: IPv4 only; IPv6 lines are counted as skipped. Add a second table of 128-bit ranges when lists of IPv6
 * addresses matter.
 */
public final class IpRanges {
    public static final IpRanges EMPTY = new IpRanges(new long[0], new long[0], 0, 0);

    private final long[] starts, ends;
    /** Lines taken from the source, and lines left out (not an address, IPv6, private or reserved, or far too wide). */
    public final int entries, skipped;

    private IpRanges(long[] starts, long[] ends, int entries, int skipped) {
        this.starts = starts;
        this.ends = ends;
        this.entries = entries;
        this.skipped = skipped;
    }

    public boolean isEmpty() {
        return starts.length == 0;
    }

    /** Separate ranges after merging. */
    public int size() {
        return starts.length;
    }

    /** A dotted IPv4 address as a number, or -1 for anything else. No allocation. */
    public static long ipv4(CharSequence s) {
        if (s == null) return -1;
        long ip = 0;
        int part = 0, parts = 0, digits = 0;
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                part = part * 10 + (c - '0');
                if (++digits > 3 || part > 255) return -1;
            } else if (c == '.' && digits > 0 && parts < 3) {
                ip = (ip << 8) | part;
                part = 0;
                digits = 0;
                parts++;
            } else {
                return -1;
            }
        }
        return parts == 3 && digits > 0 ? (ip << 8) | part : -1;
    }

    public boolean contains(String ip) {
        if (starts.length == 0) return false;
        long x = ipv4(ip);
        if (x < 0) return false;
        int lo = 0, hi = starts.length - 1;
        while (lo <= hi) {                    // the last range that starts at or before x
            int mid = (lo + hi) >>> 1;
            if (starts[mid] <= x) lo = mid + 1; else hi = mid - 1;
        }
        return hi >= 0 && x <= ends[hi];
    }

    // private, loopback, link-local, shared, multicast and reserved space: a list that names them (some do) must not cut off a LAN
    private static final long[][] NEVER = {
            {ipv4("0.0.0.0"), ipv4("0.255.255.255")}, {ipv4("10.0.0.0"), ipv4("10.255.255.255")}, {ipv4("100.64.0.0"), ipv4("100.127.255.255")},
            {ipv4("127.0.0.0"), ipv4("127.255.255.255")}, {ipv4("169.254.0.0"), ipv4("169.254.255.255")}, {ipv4("172.16.0.0"), ipv4("172.31.255.255")},
            {ipv4("192.168.0.0"), ipv4("192.168.255.255")}, {ipv4("224.0.0.0"), ipv4("255.255.255.255")}};

    public static final class Builder {
        private final List<long[]> ranges = new ArrayList<>();
        private int entries, skipped;

        /**
         * One line of a list as publishers write them: an address or a CIDR range, then perhaps a comment
         * ("203.0.113.0/24 ; SBL1234", "198.51.100.7 # seen 2026-01-01"). Blank and comment lines are ignored.
         */
        public Builder add(String line) {
            if (line == null) return this;
            int end = 0, n = line.length();
            while (end < n && " \t#;,".indexOf(line.charAt(end)) < 0) end++;
            if (end == 0) return this;
            String token = line.substring(0, end);
            int slash = token.indexOf('/');
            long ip = ipv4(slash < 0 ? token : token.substring(0, slash));
            int bits = 32;
            if (slash >= 0) {
                try {
                    bits = Integer.parseInt(token.substring(slash + 1));
                } catch (NumberFormatException e) {
                    bits = -1;
                }
            }
            if (ip < 0 || bits < 8 || bits > 32) {      // not IPv4, or wider than a /8: no list should block that much
                skipped++;
                return this;
            }
            long size = 1L << (32 - bits), start = ip & -size, last = start + size - 1;
            for (long[] never : NEVER) {
                if (start <= never[1] && last >= never[0]) {
                    skipped++;
                    return this;
                }
            }
            ranges.add(new long[]{start, last});
            entries++;
            return this;
        }

        public Builder addAll(IpRanges other) {
            for (int i = 0; i < other.starts.length; i++) ranges.add(new long[]{other.starts[i], other.ends[i]});
            entries += other.entries;
            skipped += other.skipped;
            return this;
        }

        public int entries() {
            return entries;
        }

        public IpRanges build() {
            ranges.sort((a, b) -> Long.compare(a[0], b[0]));
            List<long[]> merged = new ArrayList<>();
            for (long[] r : ranges) {
                long[] lastOne = merged.isEmpty() ? null : merged.get(merged.size() - 1);
                if (lastOne != null && r[0] <= lastOne[1] + 1) lastOne[1] = Math.max(lastOne[1], r[1]);
                else merged.add(new long[]{r[0], r[1]});
            }
            long[] s = new long[merged.size()], e = new long[merged.size()];
            for (int i = 0; i < s.length; i++) {
                s[i] = merged.get(i)[0];
                e[i] = merged.get(i)[1];
            }
            return new IpRanges(s, e, entries, skipped);
        }
    }
}
