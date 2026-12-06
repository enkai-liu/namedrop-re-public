package com.namedrop.card.root;

import android.system.Os;
import android.system.OsConstants;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Enumeration;

/**
 * Announce our `_asquic._udp` listener (and, with an HTTPS port, `_airdrop._tcp`) on mosey0 every 2 s, multicast, from port 5353 — the trigger
 * that makes a bumped iPhone open QUIC to us (project notes). The in-app copy of
 * android/mosey-start/MdnsAnnounce.java, with two changes:
 *  - the AAAA is re-read before every send: mosey0's link-local rotates, even mid-session
 *    (the project notes), and a stale AAAA sends the iPhone to an address we no longer hold;
 *  - multicast only. Unicast announcements fail ENETUNREACH and multicast alone suffices.
 * ⚠️ Sent FROM port 5353 (RFC 6762 §6.7): from an ephemeral port every response is discarded.
 */
final class MdnsAnnouncer extends Thread {
    /**
     * The instance we announce. Null = announce nothing. Since 2026-11-29 it changes per NFC handshake
     * (SnapIdentity): the app sends `announce <uuid>` and we goodbye the old one (TTL 0) and announce
     * the new one at once. An iPhone that cached our records from a finished exchange "resolved" us
     * instantly with no route and sat on "Waiting…"; a name first heard after the handshake cannot be
     * cached (evidence take pixel-post-exchange-silence-20261129, run 8).
     */
    private volatile String uuid;
    private volatile String pending;
    private final Object wake = new Object();
    private final String ifname;
    private final int port;
    private final int airdropPort;
    private volatile boolean running = true;
    long sent;

    /**
     * TXT flags for `_airdrop._tcp`: 0x3FB, the macOS defaultSFNodeFlags (includes SUPPORTS_DVZIP,
     * which we decode). A real iPhone receiver advertised 0x33FF (the project notes).
     */
    static final int AIRDROP_FLAGS = 0x3FB;

    /** airdropPort 0 = announce `_asquic._udp` only (the NameDrop-only behaviour before 2026-11-22). */
    /** uuid may be null: announce nothing until switchTo(). */
    MdnsAnnouncer(String uuid, String ifname, int port, int airdropPort) {
        super("mdns-announce");
        setDaemon(true);
        this.uuid = uuid;
        this.ifname = ifname;
        this.port = port;
        this.airdropPort = airdropPort;
    }

    /** Our `_airdrop._tcp` instance: 12 hex digits like a real one, stable per SNAP identity. */
    static String airdropInstance(String uuid) {
        return uuid.replace("-", "").toLowerCase().substring(0, 12);
    }

    void shutdown() {
        running = false;
        synchronized (wake) { wake.notifyAll(); }
    }

    /** Announce `newUuid` from now on (goodbye to the previous one first). */
    void switchTo(String newUuid) {
        pending = newUuid;
        synchronized (wake) { wake.notifyAll(); }
    }

    private static void name(ByteArrayOutputStream o, String n) {
        for (String l : n.split("\\.")) {
            if (l.isEmpty()) continue;
            byte[] b = l.getBytes();
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(0);
    }

    private static void u16(ByteArrayOutputStream o, int v) { o.write(v >> 8); o.write(v); }

    private static void rr(ByteArrayOutputStream o, String owner, int type, int cls, long ttl, byte[] rdata) {
        name(o, owner);
        u16(o, type);
        u16(o, cls);
        u16(o, (int) (ttl >> 16) & 0xffff);
        u16(o, (int) ttl & 0xffff);
        u16(o, rdata.length);
        o.write(rdata, 0, rdata.length);
    }

    /** Shape mirrors a captured real announcement: UPPERCASE instance, lowercase SRV target. */
    static byte[] packet(String uuid, int port, byte[] aaaa) {
        return packet(uuid, port, aaaa, 0);
    }

    /** With airdropPort > 0, also PTR/SRV/TXT for `_airdrop._tcp` to the same host (one AAAA). */
    static byte[] packet(String uuid, int port, byte[] aaaa, int airdropPort) {
        return packet(uuid, port, aaaa, airdropPort, false);
    }

    /** goodbye = every record with TTL 0 (RFC 6762 §10.1): caches drop them at once. */
    static byte[] packet(String uuid, int port, byte[] aaaa, int airdropPort, boolean goodbye) {
        final long ttlLong = goodbye ? 0 : 4500, ttlShort = goodbye ? 0 : 120;
        String inst = uuid.toUpperCase() + "._asquic._udp.local";
        String host = uuid.toLowerCase() + ".local";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        u16(o, 0); u16(o, 0x8400); u16(o, 0); u16(o, airdropPort > 0 ? 7 : 4); u16(o, 0); u16(o, 0);
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        name(r, inst);
        rr(o, "_asquic._udp.local", 12, 1, ttlLong, r.toByteArray());              // PTR
        r = new ByteArrayOutputStream();
        u16(r, 0); u16(r, 0); u16(r, port); name(r, host);
        rr(o, inst, 33, 0x8001, ttlShort, r.toByteArray());                         // SRV
        rr(o, inst, 16, 0x8001, ttlLong, new byte[] {0});                           // TXT ""
        if (airdropPort > 0) {
            String ad = airdropInstance(uuid) + "._airdrop._tcp.local";
            r = new ByteArrayOutputStream();
            name(r, ad);
            rr(o, "_airdrop._tcp.local", 12, 1, ttlLong, r.toByteArray());        // PTR
            r = new ByteArrayOutputStream();
            u16(r, 0); u16(r, 0); u16(r, airdropPort); name(r, host);
            rr(o, ad, 33, 0x8001, ttlShort, r.toByteArray());                       // SRV
            byte[] txt = ("flags=" + AIRDROP_FLAGS).getBytes();
            r = new ByteArrayOutputStream();
            r.write(txt.length);
            r.write(txt, 0, txt.length);
            rr(o, ad, 16, 0x8001, ttlLong, r.toByteArray());                        // TXT flags=1019
        }
        rr(o, host, 28, 0x8001, ttlShort, aaaa);                                    // AAAA
        return o.toByteArray();
    }

    static byte[] linkLocal(NetworkInterface ni) {
        for (Enumeration<InetAddress> e = ni.getInetAddresses(); e.hasMoreElements(); ) {
            InetAddress ia = e.nextElement();
            if (ia instanceof Inet6Address && ia.isLinkLocalAddress()) return ia.getAddress();
        }
        return null;
    }

    private static boolean send(FileDescriptor fd, InetAddress group, byte[] pkt) {
        try {
            Os.sendto(fd, pkt, 0, pkt.length, 0, group, 5353);
            return true;
        } catch (Exception ex) {
            Engine.emit("WARN", "announce send failed: " + ex);  // never kill the loop
            return false;
        }
    }

    @Override
    public void run() {
        FileDescriptor fd = null;
        byte[] lastLl = null;
        try {
            NetworkInterface ni = NetworkInterface.getByName(ifname);
            if (ni == null) throw new IllegalStateException(ifname + " not present");
            fd = Os.socket(OsConstants.AF_INET6, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP);
            Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1);
            Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, 15 /* SO_REUSEPORT */, 1);
            Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_MULTICAST_IF, ni.getIndex());
            Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_MULTICAST_HOPS, 255);
            Os.bind(fd, InetAddress.getByName("::"), 5353);
            Inet6Address group = Inet6Address.getByAddress(null, InetAddress.getByName("ff02::fb").getAddress(), ni);
            int ifindex = ni.getIndex();
            while (running) {
                ni = NetworkInterface.getByName(ifname);
                byte[] ll = ni == null ? null : linkLocal(ni);
                // The Engine re-raises a dropped mosey0 (relink): that is a NEW interface with a new
                // index. The socket's multicast interface and the group's scope were pinned to the old
                // one, so every announcement went nowhere, silently, until a Stop/Start (2026-12-06).
                if (ni != null && ni.getIndex() != ifindex) {
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_MULTICAST_IF, ni.getIndex());
                    group = Inet6Address.getByAddress(null, InetAddress.getByName("ff02::fb").getAddress(), ni);
                    Engine.emit("ANNOUNCER", ifname + " is a new interface (index " + ifindex + " -> " + ni.getIndex()
                            + "): re-pointed");
                    ifindex = ni.getIndex();
                    lastLl = null;   // re-log ANNOUNCING with the new address
                }
                String sw = pending;
                if (sw != null) {
                    pending = null;
                    if (uuid != null && lastLl != null) send(fd, group, packet(uuid, port, lastLl, airdropPort, true));
                    if (uuid != null) Engine.emit("GOODBYE", uuid.toUpperCase() + "._asquic._udp.local (TTL 0)");
                    uuid = sw;
                    lastLl = null;   // re-log ANNOUNCING for the new name
                }
                String u = uuid;
                if (u == null) {
                    // nothing handed out over NFC yet: nothing to announce
                } else if (ll == null) {
                    Engine.emit("WARN", ifname + " has no link-local; announcement skipped");
                } else {
                    if (!Arrays.equals(ll, lastLl)) {
                        Engine.emit("ANNOUNCING", u.toUpperCase() + "._asquic._udp.local AAAA "
                                + InetAddress.getByAddress(ll).getHostAddress() + " port " + port
                                + (airdropPort > 0 ? " + " + airdropInstance(u) + "._airdrop._tcp port " + airdropPort : ""));
                        lastLl = ll;
                    }
                    if (send(fd, group, packet(u, port, ll, airdropPort))) sent++;
                }
                synchronized (wake) {
                    if (running && pending == null) wake.wait(2000);
                }
            }
            if (uuid != null && lastLl != null) send(fd, group, packet(uuid, port, lastLl, airdropPort, true));
        } catch (InterruptedException ignored) {
            // shutdown
        } catch (Exception e) {
            Engine.emit("ERROR", "announcer: " + e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Exception ignored) { }
            }
        }
    }
}
