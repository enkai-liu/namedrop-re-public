package com.namedrop.card.h3;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Desktop check for the sender's confirm-or-reconnect (2026-12-06), no hardware.
 *
 * The failure it replays (evidence take pixel-sender-handshake-stall-20261206): our Initial reached the
 * iPhone and its reply reached us, then nothing more of ours got through mosey0. Kwik's connect()
 * returned anyway, /Hello waited 15 s, and the iPhone stayed on "Waiting…".
 *
 * A UDP relay between NameDropSender and NameDropReceiver forwards the FIRST connection's first
 * datagram (its Initial) and drops every later one from that connection, in both arms. Checks:
 *  - the sender gives that connection up and completes /Hello /Ask /Exchange on a fresh one;
 *  - after it gives up, it sends a CONNECTION_CLOSE in a Handshake packet (long header, type 2), which is
 *    the only close an unconfirmed server can read. The CONTROL arm turns that close off and must show
 *    no Handshake packet after the give-up, so the check can tell the two apart.
 * Driven by scripts/test-sender.sh.
 */
public final class SenderStallCheck {
    static int pass = 0, fail = 0;

    static void check(boolean ok, String what) {
        if (ok) pass++; else fail++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    /** Client <-> relay <-> server, one upstream socket per client port, so the server sees each connection apart. */
    static final class Relay {
        final DatagramSocket front;
        final SocketAddress server;
        final InetAddress host;
        final Map<Integer, DatagramSocket> up = new ConcurrentHashMap<>();
        final List<long[]> firstConn = new CopyOnWriteArrayList<>();   // {nanoTime, first byte}
        volatile int firstPort = -1;
        /** One-way outage: while set, every client datagram is dropped (and timed in clientTimes). */
        volatile boolean block;
        final List<Long> clientTimes = new CopyOnWriteArrayList<>();
        volatile long firstAt;
        /** How long after its first datagram the first connection's later datagrams are dropped. */
        final long dropForNanos;

        Relay(InetAddress host, int serverPort, long dropForMs) throws Exception {
            this.host = host;
            dropForNanos = dropForMs == Long.MAX_VALUE ? Long.MAX_VALUE : dropForMs * 1_000_000L;
            front = new DatagramSocket(new InetSocketAddress(host, 0));
            server = new InetSocketAddress(host, serverPort);
            Thread t = new Thread(this::loop, "relay");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return front.getLocalPort();
        }

        int ports() {
            return up.size();
        }

        private void loop() {
            byte[] b = new byte[2048];
            try {
                while (true) {
                    DatagramPacket p = new DatagramPacket(b, b.length);
                    front.receive(p);
                    int cport = p.getPort();
                    long now = System.nanoTime();
                    clientTimes.add(now);
                    if (block) continue;
                    if (firstPort < 0) { firstPort = cport; firstAt = now; }
                    if (cport == firstPort) {
                        firstConn.add(new long[]{now, b[0] & 0xFF});
                        // mosey0 at 18:08:48: nothing more of ours arrives (or, for the slow arm, not for a while)
                        if (firstConn.size() > 1 && now - firstAt < dropForNanos) continue;
                    }
                    DatagramSocket u = up.computeIfAbsent(cport, k -> upstream(p.getSocketAddress()));
                    u.send(new DatagramPacket(b, p.getLength(), server));
                }
            } catch (Exception e) {
                // socket closed at the end of the arm
            }
        }

        private DatagramSocket upstream(SocketAddress client) {
            try {
                DatagramSocket u = new DatagramSocket(new InetSocketAddress(host, 0));
                Thread t = new Thread(() -> {
                    byte[] b = new byte[2048];
                    try {
                        while (true) {
                            DatagramPacket p = new DatagramPacket(b, b.length);
                            u.receive(p);
                            front.send(new DatagramPacket(b, p.getLength(), client));
                        }
                    } catch (Exception e) {
                        // closed
                    }
                }, "relay-up");
                t.setDaemon(true);
                t.start();
                return u;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        /** Handshake packets (long header, type 2: first byte 1110xxxx) the first connection sent at or after `t`. */
        int handshakeSince(long t) {
            int n = 0;
            for (long[] r : firstConn) if (r[0] >= t && (r[1] & 0xF0) == 0xE0) n++;
            return n;
        }

        void close() {
            front.close();
            for (DatagramSocket u : up.values()) u.close();
        }
    }

    public static void main(String[] a) throws Exception {
        File res = new File(a[0]);       // app/src/main/resources/namedrop
        InetAddress host = InetAddress.getByName(a.length > 1 ? a[1] : "fe80::1%lo0");
        char[] pw = "snap".toCharArray();
        KeyStore ks;
        try (InputStream c = new FileInputStream(new File(res, "snapkey-cert.pem"));
             InputStream k = new FileInputStream(new File(res, "snapkey-key.pem"))) {
            ks = NameDropReceiver.keyStore(c, k, pw);
        }
        byte[] rxCard = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Receiver Side\r\nEND:VCARD\r\n".getBytes();
        byte[] txCard = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Sender Side\r\nEND:VCARD\r\n".getBytes();
        NameDropReceiver.setCard(rxCard, "Receiver Side", "rx@example.com", "Receiver");
        int port;
        try (DatagramSocket s = new DatagramSocket(0)) { port = s.getLocalPort(); }
        File out = Files.createTempDirectory("stallcheck").toFile();
        var srv = NameDropReceiver.serve(port, ks, pw, "7e671536-d5a0-45d2-82f5-18cf822af8de", out);
        NameDropSender.silentMs = 1_500;
        NameDropSender.unconfirmedCapMs = 4_000;

        // A one-way outage AFTER the handshake (2026-12-06 18:51:26: our /Ask resent at +1.2, +3.6, +8.5,
        // +18.2 s while the iPhone's packets kept arriving). Kwik doubled its probe timeout every time, so
        // when the path came back the next resend could be seconds away. Patch 3 of kwik-patch caps it.
        {
            System.out.println("Sender, our direction dropped for 6 s right after /Hello:");
            Relay r = new Relay(host, port, 0);
            long[] unblockAt = {0};
            NameDropSender.Outcome o = NameDropSender.run(host, r.port(),
                    "7e671536-d5a0-45d2-82f5-18cf822af8de", ks, pw, txCard, "Sender Side", "tx@example.com",
                    "Pixel", s -> {
                        System.out.println("      " + s);
                        if (s.startsWith("SEND /Hello -> 200") && unblockAt[0] == 0) {
                            r.block = true;
                            unblockAt[0] = System.nanoTime() + 6_000_000_000L;
                            Thread t = new Thread(() -> {
                                try { Thread.sleep(6_000); } catch (InterruptedException ignored) { }
                                r.block = false;
                            });
                            t.setDaemon(true);
                            t.start();
                        }
                    });
            System.out.println("      outcome: " + o);
            long next = -1;
            for (long t : r.clientTimes) if (t >= unblockAt[0]) { next = t; break; }
            long gap = next < 0 ? -1 : (next - unblockAt[0]) / 1_000_000;
            int during = 0;
            for (long t : r.clientTimes) if (t >= unblockAt[0] - 6_000_000_000L && t < unblockAt[0]) during++;
            System.out.println("      " + during + " datagrams sent into the outage; first one after it +" + gap + " ms");
            check(o.exchange == 200, "/Exchange 200 after the outage");
            check(gap >= 0 && gap < 1_000, "resent within 1 s of the path coming back (+" + gap + " ms; stock Kwik backoff: seconds)");
            r.close();
        }

        // A SLOW but live handshake must not be cut: our first Handshake flight is lost, Kwik resends it,
        // and it completes on the same connection (the 3 s timer of 52c69a2 reconnected here, 18:21:57).
        {
            System.out.println("Sender, first Handshake flight lost, then the link recovers:");
            Relay r = new Relay(host, port, 600);
            long t0 = System.nanoTime();
            StringBuilder logs = new StringBuilder();
            NameDropSender.Outcome o = NameDropSender.run(host, r.port(),
                    "7e671536-d5a0-45d2-82f5-18cf822af8de", ks, pw, txCard, "Sender Side", "tx@example.com",
                    "Pixel", s -> { logs.append(s).append('\n'); System.out.println("      " + s); });
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("      outcome: " + o + " in " + ms + " ms");
            check(o.exchange == 200, "/Exchange 200");
            check(r.ports() == 1 && logs.indexOf("reconnecting") < 0, "no reconnect: one connection (" + r.ports() + ")");
            r.close();
        }

        for (boolean fix : new boolean[]{true, false}) {
            String arm = fix ? "fix" : "CONTROL (no Handshake-level close)";
            System.out.println("Sender, first connection black-holed after its Initial - " + arm + ":");
            NameDropSender.handshakeLevelClose = fix;
            NameDropSender.abandonedAtNanos = 0;
            Relay r = new Relay(host, port, Long.MAX_VALUE);
            long t0 = System.nanoTime();
            StringBuilder logs = new StringBuilder();
            NameDropSender.Outcome o = NameDropSender.run(host, r.port(),
                    "7e671536-d5a0-45d2-82f5-18cf822af8de", ks, pw, txCard, "Sender Side", "tx@example.com",
                    "Pixel", s -> { logs.append(s).append('\n'); System.out.println("      " + s); });
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("      outcome: " + o + " in " + ms + " ms");
            Thread.sleep(500);   // late datagrams of the first connection
            if (fix) {
                check(o.hello == 200 && o.ask == 200 && o.exchange == 200, "/Hello /Ask /Exchange 200 on a fresh connection");
                check(logs.indexOf("connection 1: handshake not confirmed") >= 0
                        && logs.indexOf("connection 2,") >= 0 && logs.indexOf("connection 3") < 0,
                        "connection 1 given up (no HANDSHAKE_DONE), connection 2 completes");
                check(r.ports() == 2, "exactly two connections reached the server (" + r.ports() + ")");
                check(ms < 9_000, "done in " + ms + " ms, well inside the old 15 s /Hello wait");
            } else {
                check(o.exchange == 200, "control arm also completes on attempt 2 (the close does not gate the retry)");
            }
            long ab = NameDropSender.abandonedAtNanos;
            int hs = ab == 0 ? -1 : r.handshakeSince(ab);
            if (fix) {
                check(hs > 0, "a Handshake-level packet (the CONNECTION_CLOSE) left after the give-up (" + hs + ")");
            } else {
                check(hs == 0, "control: no Handshake-level packet after the give-up (" + hs + "), so the check above discriminates");
            }
            r.close();
        }
        NameDropSender.handshakeLevelClose = true;
        srv.close();
        System.out.println(pass + "/" + (pass + fail) + " checks passed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
