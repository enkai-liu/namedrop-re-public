package com.namedrop.card.h3;

import java.net.DatagramPacket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Find a peer's `<uuid>._asquic._udp.local` on an interface by listening to mDNS (2026-11-29).
 *
 * After a SNAP handshake where we were the READER, the iPhone announces its per-bump listener on
 * our mosey0 link unprompted, about once a second (run 6: 84 SRVs in 2 min, the first ~0.1 s after
 * the resume), with the SRV port of its sharingd listener and an AAAA equal to the packet's source.
 * So we take the SRV port from the record and the address from the packet source (scoped to the
 * interface). Resolving by query is unnecessary for that, and a query from us would only add
 * traffic. `parse` is pure so tools/MdnsPeerWatchCheck.java can run it on a captured packet.
 */
public final class MdnsPeerWatch {

    private MdnsPeerWatch() {
    }

    /** The SRV port for `<uuid>._asquic._udp.local` in this mDNS packet, or -1. */
    public static int parse(byte[] p, int len, String uuid) {
        try {
            String want = (uuid + "._asquic._udp.local").toLowerCase(Locale.ROOT);
            if (len < 12) return -1;
            int qd = u16(p, 4), an = u16(p, 6), ns = u16(p, 8), ar = u16(p, 10);
            int[] pos = {12};
            for (int i = 0; i < qd; i++) {
                name(p, len, pos);
                pos[0] += 4;
            }
            for (int i = 0; i < an + ns + ar && pos[0] < len; i++) {
                String owner = name(p, len, pos);
                int type = u16(p, pos[0]);
                int rdlen = u16(p, pos[0] + 8);
                int rd = pos[0] + 10;
                if (rd + rdlen > len) return -1;
                if (type == 33 && owner.equalsIgnoreCase(want) && rdlen >= 6) {
                    return u16(p, rd + 4);   // priority, weight, PORT, target
                }
                pos[0] = rd + rdlen;
            }
        } catch (RuntimeException e) {
            // malformed / truncated: not ours
        }
        return -1;
    }

    /**
     * Listen on `iface` for up to `timeoutMs`; return the peer's address (scoped) and port, or null.
     */
    public static InetSocketAddress await(String iface, String uuid, long timeoutMs, Consumer<String> log)
            throws Exception {
        NetworkInterface ni = NetworkInterface.getByName(iface);
        if (ni == null) throw new IllegalStateException("no interface " + iface);
        InetAddress group = InetAddress.getByName("ff02::fb");
        try (MulticastSocket s = new MulticastSocket(null)) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(5353));
            s.joinGroup(new InetSocketAddress(group, 5353), ni);
            long end = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[9000];
            int seen = 0;
            while (System.currentTimeMillis() < end) {
                s.setSoTimeout((int) Math.max(1, end - System.currentTimeMillis()));
                DatagramPacket pk = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(pk);
                } catch (SocketTimeoutException e) {
                    break;
                }
                seen++;
                int port = parse(pk.getData(), pk.getLength(), uuid);
                if (port > 0) {
                    InetAddress src = pk.getAddress();
                    if (src instanceof Inet6Address && src.isLinkLocalAddress()
                            && ((Inet6Address) src).getScopeId() == 0) {
                        src = Inet6Address.getByAddress(null, src.getAddress(), ni);
                    }
                    log.accept("SEND found " + uuid + "._asquic._udp at " + src.getHostAddress() + " port " + port
                            + " (after " + seen + " mDNS packets)");
                    return new InetSocketAddress(src, port);
                }
            }
            log.accept("SEND no announcement of " + uuid + " on " + iface + " in " + timeoutMs + " ms ("
                    + seen + " mDNS packets heard)");
            return null;
        }
    }

    // ---- DNS name parsing with compression ----------------------------------------------

    private static String name(byte[] p, int len, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int i = pos[0];
        int end = -1;
        int hops = 0;
        while (true) {
            if (i >= len) throw new IllegalArgumentException("name runs off the packet");
            int l = p[i] & 0xFF;
            if (l == 0) {
                i++;
                break;
            }
            if ((l & 0xC0) == 0xC0) {
                if (end < 0) end = i + 2;
                i = ((l & 0x3F) << 8) | (p[i + 1] & 0xFF);
                if (++hops > 32) throw new IllegalArgumentException("pointer loop");
                continue;
            }
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(p, i + 1, l, java.nio.charset.StandardCharsets.UTF_8));
            i += 1 + l;
        }
        pos[0] = end >= 0 ? end : i;
        return sb.toString();
    }

    private static int u16(byte[] p, int o) {
        return ((p[o] & 0xFF) << 8) | (p[o + 1] & 0xFF);
    }
}
