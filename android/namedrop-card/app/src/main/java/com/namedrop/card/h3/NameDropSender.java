package com.namedrop.card.h3;

import com.dd.plist.BinaryPropertyListParser;
import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;
import com.dd.plist.NSObject;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

/**
 * NameDrop as the SENDER / QUIC client (2026-11-29): connect to the iPhone's own `_asquic`
 * listener and run /Hello, /Ask, /Exchange at it.
 *
 * Why. When the Pixel completes SNAP as the READER (SnapReader), the iPhone is the card, and on
 * completion its sharingd does not connect anywhere: "begin listening for incoming AirDrop
 * connection ... Starting AirDrop Near Field Server", a UDP listener on awdl0, announced on our
 * mosey0 link as `<its SNAP key-2 UUID>._asquic._udp.local`
 * (evidence take pixel-post-exchange-silence-20261129, run 6). So the reader connects.
 *
 * What it needs, measured 2026-08-15 from Linux (evidence take asquic-peer-connect20260815-162054/):
 * that listener completes TLS with anyone who bumped it, but answers /Hello only when the CLIENT
 * certificate carries our SNAP key 1, the same cert our receiver serves. So the keystore is the
 * receiver's. The server cert is the iPhone's anonymous per-bump leaf; we do not check it here.
 *
 * Bodies mirror what a real iPhone sent us as the sender (pixel-NATIVE-receiver-namedrop-COMPLETE-
 * 20261115-221301/*.body.raw): /Hello {id:{id:T}, featureFlags:3, contextType:{unknown:{}}};
 * /Ask {TransferID:{id:T}, TransferType:{exchange:{type:vcf}}, SenderID:<the RECEIVER's listener
 * UUID, upper case>, SenderComputerName, SenderModelName, Items:[], Files:[], ConvertMediaFormats:
 * false}; /Exchange {TransferID, FullName, Handle, VCardData}. Omitted: SenderRecordData (an
 * Apple-signed identity record we cannot make) and IdentityShareInfo. Whether iOS needs them in
 * this direction is exactly what the first run answers.
 */
public final class NameDropSender {

    public static final class Outcome {
        public int hello = -1, ask = -1, exchange = -1, upload = -1;
        /** Files mode: what was offered; null for a contact exchange. */
        public java.util.List<AirDropSend.Item> files;
        public String peerName;
        public byte[] peerVcard;
        public String error;

        public boolean ok() {
            return files != null ? upload == 200 : exchange == 200 && peerVcard != null;
        }

        @Override
        public String toString() {
            if (files != null) {
                return "hello=" + hello + " ask=" + ask + " upload=" + upload + " files=" + files
                        + (error != null ? " error=" + error : "");
            }
            return "hello=" + hello + " ask=" + ask + " exchange=" + exchange
                    + (peerVcard != null ? " card=" + peerName + " (" + peerVcard.length + " B)" : "")
                    + (error != null ? " error=" + error : "");
        }
    }

    /**
     * An unconfirmed connection the iPhone has said NOTHING on for this long is given up and a fresh
     * one opened. Silence, not slowness: on a lossy mosey0 a healthy handshake can take 2-3 s while
     * packets keep arriving (18:21:54, 2026-12-06), and a 3 s "not confirmed" timer killed one.
     */
    static volatile long silentMs = 2_500;
    /** ...and one still unconfirmed this long after its connect() returned is given up regardless. */
    static volatile long unconfirmedCapMs = 8_000;
    /** The whole budget for /Hello, across connections (the old /Hello timeout). */
    static volatile long connectBudgetMs = 15_000;
    /** Send the extra Handshake-level CONNECTION_CLOSE (H3.closeAtHandshakeLevel). Off only in the test's control arm. */
    static volatile boolean handshakeLevelClose = true;
    /** System.nanoTime() when the last unconfirmed attempt was abandoned (the desktop test reads it). */
    static volatile long abandonedAtNanos;
    /** One attempt's connect() limit (Kwik keeps resending its Initial inside it). */
    static final long ATTEMPT_CONNECT_MS = 6_000;

    /** /Ask waits on the iPhone user (Share / Receive Only), so it gets a long timeout. */
    static volatile long askTimeoutMs = 60_000;

    private NameDropSender() {
    }

    public static Outcome run(InetAddress peer, int port, String peerUuid, KeyStore ks, char[] pw,
                              byte[] vcard, String fullName, String email, String computerName,
                              Consumer<String> log) {
        Outcome o = new Outcome();
        String step = "client";
        H3 c = null;
        try {
            String base = hostPart(peer) + ":" + port;
            String tid = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
            NSDictionary tidDict = new NSDictionary();
            tidDict.put("id", tid);
            log.accept("SEND connecting to " + base + " (peer listener " + peerUuid + "), TransferID " + tid);

            NSDictionary hello = new NSDictionary();
            hello.put("id", tidDict);
            hello.put("featureFlags", 3);
            NSDictionary unknown = new NSDictionary();
            unknown.put("unknown", new NSDictionary());
            hello.put("contextType", unknown);
            step = "/Hello";
            Hello hr = connectAndHello(peer, port, ks, pw, hello, log);
            c = hr.c;
            Resp r = hr.r;
            o.hello = r.status;
            log.accept("SEND /Hello -> " + o.hello + " (" + r.body.length + " B) " + summary(r.body));
            if (o.hello != 200) return o;

            step = "/Ask";
            NSDictionary ask = new NSDictionary();
            ask.put("TransferID", tidDict);
            NSDictionary vcf = new NSDictionary();
            vcf.put("type", "vcf");
            NSDictionary exch = new NSDictionary();
            exch.put("exchange", vcf);
            ask.put("TransferType", exch);
            ask.put("SenderID", peerUuid.toUpperCase(Locale.ROOT));
            ask.put("SenderComputerName", computerName);
            ask.put("SenderModelName", "iPhone");
            ask.put("Items", new NSArray(0));
            ask.put("Files", new NSArray(0));
            ask.put("ConvertMediaFormats", false);
            r = c.post("/Ask", ask, askTimeoutMs);
            o.ask = r.status;
            log.accept("SEND /Ask -> " + o.ask + " (" + r.body.length + " B) " + summary(r.body));
            if (o.ask != 200) return o;

            step = "/Exchange";
            NSDictionary ex = new NSDictionary();
            ex.put("TransferID", tidDict);
            // Like an iPhone client: POST /Exchange only once our user has chosen (Consent).
            // Receive Only = the TransferID alone (what the iPhone sends for it).
            boolean share = Consent.awaitShare(s -> log.accept("SEND /Exchange: " + s));
            if (share) {
            ex.put("FullName", fullName);
            // Same rule as the receiver: email if we have one, else the phone (NameDropReceiver.ourHandle).
            NSDictionary h = email != null && !email.isEmpty() ? null : NameDropReceiver.ourHandle();
            if (email != null && !email.isEmpty()) {
                NSDictionary e = new NSDictionary();
                e.put("_0", email);
                h = new NSDictionary();
                h.put("email", e);
            }
            if (h != null) ex.put("Handle", h);
            log.accept("SEND /Exchange our Handle " + (h == null ? "(none)" : h.toXMLPropertyList().replaceAll("\\s+", " ")));
            ex.put("VCardData", new NSData(vcard));
            } else {
                log.accept("SEND /Exchange WITHOUT our card (Receive Only)");
            }
            // /Exchange waits on the iPhone user too (seen 2026-12-02: 24.4 s, against 30 s here), so the
            // same long timeout as /Ask.
            r = c.post("/Exchange", ex, askTimeoutMs);
            o.exchange = r.status;
            log.accept("SEND /Exchange -> " + o.exchange + " (" + r.body.length + " B)");
            NSDictionary d = parse(r.body);
            // The iPhone's Handle (email or phone, whichever its NameDrop is set to share): the
            // reference for what our own /Exchange should carry for a phone-only card.
            if (d != null) log.accept("SEND /Exchange peer Handle " + (d.containsKey("Handle") ? d.get("Handle").toXMLPropertyList().replaceAll("\\s+", " ") : "(none)"));
            if (d != null && d.get("VCardData") instanceof NSData) {
                o.peerVcard = ((NSData) d.get("VCardData")).bytes();
                o.peerName = d.containsKey("FullName") ? d.get("FullName").toJavaObject().toString() : "card";
            }
            return o;
        } catch (Exception e) {
            o.error = step + ": " + e;
            log.accept("SEND " + step + " THREW: " + e);
            return o;
        } finally {
            if (c != null) c.close();
        }
    }

    /**
     * NFC-initiated AirDrop as the SENDER (2026-11-29): /Hello, then /Ask offering `items`, then
     * /Upload of their dvzip. The mirror of what a real iPhone ran at our receiver
     * (evidence take pixel-airdrop-file-receive-20261129, bodies in airdrop-send-bodies-ios/). The
     * receiving iPhone decides at /Ask (iOS may show Accept/Decline, or take it straight in), so /Ask
     * gets the long timeout. `scratch` holds the encoded body while it is sent.
     */
    public static Outcome runFiles(InetAddress peer, int port, String peerUuid, KeyStore ks, char[] pw,
                                   java.util.List<AirDropSend.Item> items, String computerName, java.io.File scratch,
                                   Consumer<String> log) {
        Outcome o = new Outcome();
        o.files = items;
        String step = "client";
        H3 c = null;
        java.io.File body = null;
        try {
            step = "encode";
            body = java.io.File.createTempFile("upload-", ".dvzip", scratch);
            long t0 = System.nanoTime();
            AirDropSend.writeDvzip(items, body);
            long total = AirDropSend.totalBytes(items);
            log.accept("SEND encoded " + items.size() + " file(s), " + total + " B -> dvzip " + body.length()
                    + " B in " + (System.nanoTime() - t0) / 1_000_000 + " ms");

            step = "client";
            String tid = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
            NSDictionary tidDict = new NSDictionary();
            tidDict.put("id", tid);
            log.accept("SEND connecting to " + hostPart(peer) + ":" + port + " (peer listener " + peerUuid + "), TransferID " + tid
                    + ", files " + items);
            NSDictionary hello = new NSDictionary();
            hello.put("id", tidDict);
            hello.put("featureFlags", 3);
            NSDictionary unknown = new NSDictionary();
            unknown.put("unknown", new NSDictionary());
            hello.put("contextType", unknown);
            step = "/Hello";
            Hello hr = connectAndHello(peer, port, ks, pw, hello, log);
            c = hr.c;
            Resp r = hr.r;
            o.hello = r.status;
            log.accept("SEND /Hello -> " + o.hello + " (" + r.body.length + " B) " + summary(r.body));
            if (o.hello != 200) return o;

            step = "/Ask";
            NSDictionary ask = AirDropSend.ask(tid, peerUuid.toUpperCase(Locale.ROOT), computerName, items);
            log.accept("SEND /Ask offering " + items.size() + " file(s), waiting for the iPhone to accept");
            r = c.post("/Ask", ask, askTimeoutMs);
            o.ask = r.status;
            log.accept("SEND /Ask -> " + o.ask + " (" + r.body.length + " B) " + summary(r.body));
            if (o.ask != 200) return o;

            step = "/Upload";
            java.util.List<Map.Entry<String, String>> extra = new ArrayList<>();
            extra.add(new AbstractMap.SimpleEntry<>("transferid", tid));
            extra.add(new AbstractMap.SimpleEntry<>("totalbytes", String.valueOf(total)));
            // Generous: 30 s plus 20 ms per KB (50 KB/s). The other way, an iPhone sent us 3.7 MB in 1.7 s.
            long uploadTimeout = 30_000 + body.length() / 50;
            long t1 = System.nanoTime();
            r = c.postFile("/Upload", "application/x-dvzip", extra, body, uploadTimeout);
            o.upload = r.status;
            long ms = Math.max(1, (System.nanoTime() - t1) / 1_000_000);
            log.accept("SEND /Upload -> " + o.upload + " (" + r.body.length + " B) after " + ms + " ms ("
                    + (body.length() / ms) + " KB/s)");
            return o;
        } catch (Exception e) {
            o.error = step + ": " + e;
            log.accept("SEND " + step + " THREW: " + e);
            return o;
        } finally {
            if (c != null) c.close();
            if (body != null && !body.delete()) body.deleteOnExit();
        }
    }

    static final class Hello {
        final H3 c;
        final Resp r;

        Hello(H3 c, Resp r) {
            this.c = c;
            this.r = r;
        }
    }

    /**
     * Connect and POST /Hello, opening a fresh connection when the current one has stalled.
     *
     * Why (2026-12-06 18:08:44, evidence take pixel-sender-handshake-stall-20261206): Kwik's client
     * connect() returns once WE have sent our Finished, not once the iPhone has seen it. That bump our
     * Handshake flight never got through mosey0: the iPhone resent its own flight once, then went quiet
     * (its mDNS kept arriving). We waited 15 s on /Hello; the iPhone sat on "Waiting…". The iPhone itself
     * recovers from the same thing with a NEW connection (17:31:17 stalled, 17:31:27 completed).
     *
     * /Hello goes out at once, as before (it rides 1-RTT as soon as Kwik has the keys); holding it for
     * HANDSHAKE_DONE cost a round trip on every exchange. The watch runs beside it: an attempt still
     * unconfirmed after the iPhone has been silent for silentMs (or after unconfirmedCapMs) is closed,
     * at the Handshake level too (H3.close), and the next one starts, until connectBudgetMs is spent.
     */
    static Hello connectAndHello(InetAddress peer, int port, KeyStore ks, char[] pw, NSDictionary hello,
                                 Consumer<String> log) throws Exception {
        long deadline = System.currentTimeMillis() + connectBudgetMs;
        Exception last = null;
        for (int attempt = 1; ; attempt++) {
            long left = deadline - System.currentTimeMillis();
            if (left < 1_000) {
                throw new IOException("no response to /Hello in " + connectBudgetMs + " ms ("
                        + (attempt - 1) + " connection(s)); last: " + last);
            }
            long a0 = System.currentTimeMillis();
            H3 c = new H3(peer, port, ks, pw, Math.min(left, ATTEMPT_CONNECT_MS));
            String why;
            try {
                c.connect();
                long up = System.currentTimeMillis();
                log.accept("SEND QUIC + TLS up (client cert = SNAP key 1), connection " + attempt + ", "
                        + (up - a0) + " ms");
                Future<Resp> f = c.submit("/Hello", hello);
                boolean said = false;
                while (true) {
                    try {
                        Resp r = f.get(50, TimeUnit.MILLISECONDS);
                        return new Hello(c, r);
                    } catch (java.util.concurrent.TimeoutException e) {
                        // still waiting
                    }
                    long now = System.currentTimeMillis();
                    int st = c.confirmedState();
                    if (st != 0) {
                        if (!said && st > 0) {
                            log.accept("SEND handshake confirmed " + (now - up) + " ms after ours was sent");
                            said = true;
                        }
                        if (now >= deadline) { why = "no /Hello reply"; break; }
                        continue;   // confirmed (or unreadable): just wait for the reply
                    }
                    long quiet = c.msSinceHeard();
                    if (quiet >= silentMs) { why = "the iPhone silent for " + quiet + " ms"; break; }
                    if (now - up >= unconfirmedCapMs) { why = "still unconfirmed after " + (now - up) + " ms"; break; }
                    if (now >= deadline) { why = "budget spent"; break; }
                }
                f.cancel(true);
                last = new IOException(why);
                log.accept("SEND connection " + attempt + ": handshake not confirmed, " + why
                        + " - closing it and reconnecting");
            } catch (Exception e) {
                last = e;
                log.accept("SEND connection " + attempt + " failed: " + e);
            }
            c.abandon();
        }
    }

    /** run() with the card the receiver is serving (the user's My Card), so both roles send the same. */
    public static Outcome runWithOurCard(InetAddress peer, int port, String peerUuid, KeyStore ks, char[] pw,
                                         Consumer<String> log) {
        return run(peer, port, peerUuid, ks, pw, NameDropReceiver.ourVcard, NameDropReceiver.ourName,
                NameDropReceiver.ourEmail, NameDropReceiver.computerName, log);
    }

    /**
     * `[fe80::…%mosey0]` for a scoped link-local. A RAW `%`: java.net.URI accepts a scope id in an
     * IPv6 literal, and Kwik hands uri.getHost() to InetAddress verbatim, so the `%25` escape
     * became an interface named "25lo0" (caught by scripts/test-sender.sh).
     */
    static String hostPart(InetAddress a) {
        if (a instanceof Inet6Address) {
            return "[" + a.getHostAddress() + "]";
        }
        return a.getHostAddress();
    }

    private static NSDictionary parse(byte[] b) {
        try {
            NSObject o = BinaryPropertyListParser.parse(b);
            return o instanceof NSDictionary ? (NSDictionary) o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String summary(byte[] b) {
        NSDictionary d = parse(b);
        if (d == null) return b.length == 0 ? "" : "(not a plist)";
        StringBuilder sb = new StringBuilder("{");
        for (String k : d.allKeys()) {
            Object v = d.get(k).toJavaObject();
            sb.append(k).append('=').append(v instanceof byte[] ? "<" + ((byte[]) v).length + " B>" : v).append(' ');
        }
        return sb.append('}').toString();
    }

    static final class Resp {
        int status = -1;
        byte[] body = new byte[0];
    }

    /**
     * The smallest HTTP/3 client that does the job, straight on Kwik (Android has no java.net.http,
     * which Flupke's client API is built on). One control stream with an empty SETTINGS (so QPACK
     * stays static-table only, no encoder/decoder streams), one bidirectional stream per POST:
     * HEADERS + DATA + FIN out, HEADERS + DATA in. Peer-initiated streams (the iPhone's control and
     * QPACK streams) are drained and ignored.
     */
    static final class H3 {
        final QuicClientConnection quic;
        final String authority;
        private final Encoder enc = Encoder.newBuilder().build();
        private final Decoder dec = Decoder.newBuilder().build();
        private final ExecutorService io = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "h3-client");
            t.setDaemon(true);
            return t;
        });
        private QuicStream control;

        H3(InetAddress peer, int port, KeyStore ks, char[] pw, long connectMs) throws Exception {
            authority = hostPart(peer) + ":" + port;
            X509Certificate cert = (X509Certificate) ks.getCertificate("snap");
            PrivateKey key = (PrivateKey) ks.getKey("snap", pw);
            if (cert == null || key == null) throw new IllegalStateException("no 'snap' entry in the keystore");
            quic = QuicClientConnection.newBuilder()
                    .uri(URI.create("https://" + authority))
                    .applicationProtocol("h3")
                    .noServerCertificateCheck()        // the iPhone's leaf is anonymous and per-bump
                    .clientCertificate(cert)           // our SNAP key 1 as the CLIENT cert: gate 2
                    .clientCertificateKey(key)
                    // ⚠️ Only the groups our Android key-exchange factory provides. Kwik's client offers
                    // all of them by default, and on the Pixel connect() threw "Unsupported named
                    // group(s): [secp384r1, secp521r1, x448]" before sending a packet (2026-11-29 14:42:53;
                    // the desktop test runs Agent15's stock factory and cannot see this).
                    .supportedGroups(java.util.List.of(tech.kwik.agent15.TlsConstants.NamedGroup.x25519,
                            tech.kwik.agent15.TlsConstants.NamedGroup.secp256r1))
                    .connectTimeout(Duration.ofMillis(connectMs))
                    .maxIdleTimeout(Duration.ofSeconds(90))
                    .maxOpenPeerInitiatedUnidirectionalStreams(10)
                    .maxOpenPeerInitiatedBidirectionalStreams(0)
                    .build();
            quic.setPeerInitiatedStreamCallback(s -> io.execute(() -> drain(s)));
        }

        void connect() throws IOException {
            quic.connect();
            control = quic.createStream(false);
            OutputStream o = control.getOutputStream();
            o.write(new byte[]{0x00, 0x04, 0x00});   // stream type control, SETTINGS (empty)
            o.flush();
        }

        Resp post(String path, NSDictionary plist, long timeoutMs) throws Exception {
            Future<Resp> fut = submit(path, plist);
            try {
                return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                fut.cancel(true);
                throw new IOException("no response to " + path + " in " + timeoutMs + " ms");
            }
        }

        /** Send the POST now; the Future completes with the response. */
        Future<Resp> submit(String path, NSDictionary plist) throws Exception {
            byte[] body = BinaryPropertyListWriter.writeToArray(plist);
            List<Map.Entry<String, String>> h = new ArrayList<>();
            h.add(new AbstractMap.SimpleEntry<>(":method", "POST"));
            h.add(new AbstractMap.SimpleEntry<>(":scheme", "https"));
            // No :authority, like a real iPhone client (the reason flupke-patch exists): a scoped
            // link-local authority ("[fe80::…%mosey0]:port") is not a valid URI authority, and our own
            // receiver answered it 500 on the loopback test.
            h.add(new AbstractMap.SimpleEntry<>(":path", path));
            h.add(new AbstractMap.SimpleEntry<>("content-type", "application/octet-stream"));
            h.add(new AbstractMap.SimpleEntry<>("content-length", String.valueOf(body.length)));
            // ⚠️ compressHeaders returns the buffer UNFLIPPED (position == limit): reading remaining()
            // sent an empty header block and Flupke answered 500 (scripts/test-sender.sh caught it).
            java.nio.ByteBuffer hb = enc.compressHeaders(h);
            byte[] block = java.util.Arrays.copyOf(hb.array(), hb.position());

            QuicStream s = quic.createStream(true);
            OutputStream out = s.getOutputStream();
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            frame(f, 0x01, block);
            frame(f, 0x00, body);
            out.write(f.toByteArray());
            out.close();   // FIN

            return io.submit(() -> readResponse(s.getInputStream()));
        }

        /**
         * POST a body streamed from a file: HEADERS, then DATA frames of up to 64 KiB, then FIN, so a
         * large upload never sits in memory. `extra` headers are lower-case.
         */
        Resp postFile(String path, String contentType, List<Map.Entry<String, String>> extra, java.io.File body,
                      long timeoutMs) throws Exception {
            List<Map.Entry<String, String>> h = new ArrayList<>();
            h.add(new AbstractMap.SimpleEntry<>(":method", "POST"));
            h.add(new AbstractMap.SimpleEntry<>(":scheme", "https"));
            h.add(new AbstractMap.SimpleEntry<>(":path", path));
            h.add(new AbstractMap.SimpleEntry<>("content-type", contentType));
            h.add(new AbstractMap.SimpleEntry<>("content-length", String.valueOf(body.length())));
            h.addAll(extra);
            java.nio.ByteBuffer hb = enc.compressHeaders(h);
            byte[] block = java.util.Arrays.copyOf(hb.array(), hb.position());

            QuicStream s = quic.createStream(true);
            // Read the answer concurrently: a receiver may answer (e.g. 400) before the body is done.
            Future<Resp> fut = io.submit(() -> readResponse(s.getInputStream()));
            long deadline = System.currentTimeMillis() + timeoutMs;
            try (OutputStream out = s.getOutputStream(); InputStream in = new java.io.FileInputStream(body)) {
                ByteArrayOutputStream f = new ByteArrayOutputStream();
                frame(f, 0x01, block);
                out.write(f.toByteArray());
                byte[] buf = new byte[64 * 1024];
                int k;
                while ((k = in.read(buf)) > 0) {
                    if (System.currentTimeMillis() > deadline) throw new IOException("upload timed out after " + timeoutMs + " ms");
                    if (fut.isDone()) break;   // answered early: stop sending
                    ByteArrayOutputStream d = new ByteArrayOutputStream(k + 8);
                    putVarint(d, 0x00);
                    putVarint(d, k);
                    d.write(buf, 0, k);
                    out.write(d.toByteArray());   // blocks on QUIC flow control
                }
            }   // close = FIN
            try {
                return fut.get(Math.max(1000, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                fut.cancel(true);
                throw new IOException("no response to " + path + " in " + timeoutMs + " ms");
            }
        }

        private Resp readResponse(InputStream in) throws IOException {
            Resp r = new Resp();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            while (true) {
                long type = varint(in);
                if (type < 0) break;
                long len = varint(in);
                if (len < 0) throw new IOException("truncated frame");
                byte[] p = readN(in, (int) len);
                if (type == 0x01 && r.status < 0) {
                    for (Map.Entry<String, String> e : dec.decodeStream(new ByteArrayInputStream(p))) {
                        if (":status".equals(e.getKey())) r.status = Integer.parseInt(e.getValue());
                    }
                } else if (type == 0x00) {
                    data.write(p);
                }   // trailers and unknown/reserved frame types are ignored
            }
            r.body = data.toByteArray();
            return r;
        }

        private static void drain(QuicStream s) {
            try (InputStream in = s.getInputStream()) {
                byte[] b = new byte[4096];
                while (in.read(b) >= 0) { /* the peer's control / QPACK streams: not needed */ }
            } catch (IOException ignored) {
            }
        }

        /** 1 = confirmed (HANDSHAKE_DONE), 0 = not yet, -1 = Kwik's state cannot be read (then we never reconnect). */
        int confirmedState() {
            try {
                return confirmed() ? 1 : 0;
            } catch (ReflectiveOperationException | RuntimeException e) {
                return -1;
            }
        }

        /**
         * About how long since the iPhone last sent us anything on this connection. Kwik's IdleTimer stamps
         * lastActionTime on every packet received, and again only on the FIRST send after a receive, so
         * while the iPhone is silent the stamp stays within a few ms of its last packet. 0 if unreadable.
         */
        long msSinceHeard() {
            try {
                Object t = field(quic, "idleTimer");
                java.time.Instant at = (java.time.Instant) field(t, "lastActionTime");
                return at == null ? 0 : java.time.Duration.between(at, java.time.Instant.now()).toMillis();
            } catch (ReflectiveOperationException | RuntimeException e) {
                return 0;
            }
        }

        boolean confirmed() throws ReflectiveOperationException {
            Object st = field(quic, "handshakeState");
            return st != null && "Confirmed".equals(((Enum<?>) st).name());
        }

        /**
         * Kwik sends CONNECTION_CLOSE only at its CURRENT encryption level, which for a client is 1-RTT
         * as soon as its Finished is out. A server that has not received that Finished may not process
         * 1-RTT (RFC 9001 §5.7), so the iPhone dropped our close (one 26 B short-header packet,
         * 18:09:03.523) and stayed on "Waiting…". RFC 9000 §10.2.3: before the handshake is confirmed,
         * also send it in a Handshake packet, as a transport close with APPLICATION_ERROR (0x0c).
         * Reflection into Kwik 0.12.1 (kwik-patch/); a failure just skips this extra packet.
         */
        private void closeAtHandshakeLevel() {
            if (!handshakeLevelClose) return;
            try {
                if (confirmed()) return;
                Object version = field(quic, "quicVersion");
                version = version.getClass().getMethod("getVersion").invoke(version);
                Object frame = tech.kwik.core.frame.ConnectionCloseFrame.class
                        .getConstructor(version.getClass(), long.class, boolean.class, String.class)
                        .newInstance(version, 0x0cL, true, "");
                java.lang.reflect.Method gs = method(quic.getClass(), "getSender");
                Object sender = gs.invoke(quic);
                sender.getClass().getMethod("send", tech.kwik.core.frame.QuicFrame.class,
                        tech.kwik.core.common.EncryptionLevel.class)
                        .invoke(sender, frame, tech.kwik.core.common.EncryptionLevel.Handshake);
                sender.getClass().getMethod("flush").invoke(sender);
                // Kwik's close() can run before the sender thread has picked this frame up and drop it
                // (1 run in 17 of the stall test). Wait, briefly, until the Handshake queue is empty.
                Object q = java.lang.reflect.Array.get(field(sender, "sendRequestQueue"),
                        tech.kwik.core.common.EncryptionLevel.Handshake.ordinal());
                java.lang.reflect.Method has = q.getClass().getMethod("hasRequests");
                for (int i = 0; i < 30 && (boolean) has.invoke(q); i++) Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
        }

        private static Object field(Object o, String name) throws ReflectiveOperationException {
            for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = k.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException ignored) {
                }
            }
            throw new NoSuchFieldException(name);
        }

        private static java.lang.reflect.Method method(Class<?> c, String name) throws NoSuchMethodException {
            for (Class<?> k = c; k != null; k = k.getSuperclass()) {
                for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
            throw new NoSuchMethodException(name);
        }

        /** Give up on an unconfirmed attempt: no 2 s wait, the iPhone is not answering it anyway. */
        void abandon() {
            abandonedAtNanos = System.nanoTime();
            closeAtHandshakeLevel();
            try {
                quic.close();
            } catch (Exception ignored) {
            }
            io.shutdownNow();
        }

        void close() {
            closeAtHandshakeLevel();
            try {
                quic.closeAndWait(Duration.ofSeconds(2));
            } catch (Exception ignored) {
            }
            io.shutdownNow();
        }

        private static void frame(ByteArrayOutputStream o, int type, byte[] payload) {
            putVarint(o, type);
            putVarint(o, payload.length);
            o.write(payload, 0, payload.length);
        }

        static void putVarint(ByteArrayOutputStream o, long v) {
            if (v < 0x40) {
                o.write((int) v);
            } else if (v < 0x4000) {
                o.write((int) (0x40 | (v >> 8)));
                o.write((int) v);
            } else if (v < 0x40000000) {
                o.write((int) (0x80 | (v >> 24)));
                o.write((int) (v >> 16));
                o.write((int) (v >> 8));
                o.write((int) v);
            } else {
                o.write((int) (0xC0 | (v >> 56)));
                for (int i = 48; i >= 0; i -= 8) o.write((int) (v >> i));
            }
        }

        /** -1 at a clean end of stream before the first byte. */
        static long varint(InputStream in) throws IOException {
            int b = in.read();
            if (b < 0) return -1;
            int n = 1 << (b >> 6);
            long v = b & 0x3F;
            for (int i = 1; i < n; i++) {
                int x = in.read();
                if (x < 0) throw new IOException("truncated varint");
                v = (v << 8) | x;
            }
            return v;
        }

        private static byte[] readN(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int k = in.read(b, off, n - off);
                if (k < 0) throw new IOException("stream ended inside a frame");
                off += k;
            }
            return b;
        }
    }
}
