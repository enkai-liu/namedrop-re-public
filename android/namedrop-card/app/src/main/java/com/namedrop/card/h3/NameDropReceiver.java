package com.namedrop.card.h3;

import com.dd.plist.BinaryPropertyListParser;
import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;
import com.dd.plist.NSObject;
import com.dd.plist.NSString;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.log.SysOutLogger;
import tech.kwik.core.server.ApplicationProtocolConnection;
import tech.kwik.core.server.ApplicationProtocolConnectionFactory;
import tech.kwik.core.server.ServerConnectionConfig;
import tech.kwik.core.server.ServerConnector;
import tech.kwik.flupke.server.Http3ApplicationProtocolFactory;
import tech.kwik.flupke.server.HttpServerRequest;
import tech.kwik.flupke.server.HttpServerResponse;

/**
 * The native NameDrop receiver: QUIC + HTTP/3 on the `_asquic` port, in-app, no Termux.
 * A port of scratchpad/asquic-h3-server.py, the receiver that completed the 2026-09-10 and
 * 2026-11-15 exchanges — same response shapes, same close-after-/Exchange.
 *
 *   CLASSPATH=$(pm path com.namedrop.card | cut -d: -f2) app_process / \
 *       com.namedrop.card.h3.NameDropReceiver <port> <cert.pem> <key.pem> <identity.json> <outdir>
 *
 * Runs as root for now: a root-raised mosey0 needs the routing rule hold-bump-device.sh adds,
 * and the rest of the stack (MoseyStart, MdnsAnnounce) is root too.
 */
public final class NameDropReceiver {
    public static volatile String computerName = "Pixel";
    static final String COMPUTER_MODEL = "OpenDrop";
    static final int DEVICE_SUPPORT_FLAGS = 0x1B3FB;
    /** Fallback only: the fixed close delay, used when AckWatch cannot read Kwik's state. */
    static final long EXCHANGE_CLOSE_DELAY_MS = 1000;
    /** Close once the /Exchange reply is acked, but never later than this after it is written. */
    static volatile long exchangeCloseCapMs = 5000;
    static final long ACK_POLL_MS = 20;
    /** For the loopback harness: false restores the old fixed-delay close. */
    static volatile boolean closeOnAck = true;
    static final byte[] DEFAULT_VCARD = ("BEGIN:VCARD\r\nVERSION:3.0\r\n"
            + "N:Apple;Genuine;;;\r\nFN:Genuine Apple\r\nORG:Definitely Apple Inc.\r\n"
            + "TITLE:100% Real Not a Proxmark\r\n"
            + "EMAIL;type=INTERNET;type=pref:genuine@apple.example\r\n"
            + "END:VCARD\r\n").getBytes(StandardCharsets.UTF_8);

    // What /Exchange answers with. The engine replaces these with the user's card (ContactCard).
    static volatile byte[] ourVcard = DEFAULT_VCARD;
    static volatile String ourName = "Genuine Apple";
    static volatile String ourEmail = "genuine@apple.example";

    static volatile String ourPhone = "";

    /**
     * The Handle our /Exchange carries: the email if the card has one, else the phone number.
     * Without any Handle the iPhone drops our card ("Sender did not send contact" / "No contact from
     * receiver", 2026-12-02: phone-only and name-only cards never landed; email-only did). The only
     * real Handle seen is an iPhone's {email: {_0: ...}}. The phone key is a GUESS ("phone", Swift
     * enum case shape) until a real phone Handle is captured; override it without a rebuild by
     * writing the key into PHONE_HANDLE_KEY_FILE (e.g. `echo phoneNumber > ...`).
     */
    static final String PHONE_HANDLE_KEY_FILE = "/data/local/tmp/namedrop/phone-handle-key";

    public static NSDictionary ourHandle() {
        String kind, value;
        if (!ourEmail.isEmpty()) { kind = "email"; value = ourEmail; }
        else if (!ourPhone.isEmpty()) { kind = phoneHandleKey(); value = ourPhone; }
        else return null;
        NSDictionary v = new NSDictionary();
        v.put("_0", value);
        NSDictionary h = new NSDictionary();
        h.put(kind, v);
        return h;
    }

    static String phoneHandleKey() {
        try {
            String k = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(PHONE_HANDLE_KEY_FILE)),
                    StandardCharsets.UTF_8).trim();
            if (!k.isEmpty()) return k;
        } catch (Exception ignored) {
        }
        return "phone";
    }

    public static void setCard(byte[] vcard, String fullName, String email, String phone, String deviceName) {
        ourPhone = phone == null ? "" : phone;
        setCard(vcard, fullName, email, deviceName);
    }

    public static void setCard(byte[] vcard, String fullName, String email, String deviceName) {
        ourVcard = vcard;
        ourName = fullName;
        ourEmail = email == null ? "" : email;
        if (deviceName != null && !deviceName.isEmpty()) computerName = deviceName;
    }

    private volatile String listenerUuid;

    /** The listener UUID now changes per NFC handshake (SnapIdentity); /Hello reports the current one. */
    public void setListener(String uuid) {
        listenerUuid = uuid.toUpperCase(Locale.ROOT);
    }
    private final File outDir;
    /** Flupke hands the request handler no connection, so remember each one by peer address. */
    private final Map<InetSocketAddress, QuicConnection> conns = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    NameDropReceiver(String listenerUuid, File outDir) {
        this.listenerUuid = listenerUuid.toUpperCase(Locale.ROOT);
        this.outDir = outDir;
    }

    static void log(String s) {
        System.out.println(java.time.LocalTime.now() + " ndrx: " + s);
    }

    void handle(HttpServerRequest req, HttpServerResponse resp) throws java.io.IOException {
        String path = req.path();
        byte[] body = req.body().readAllBytes();
        log("*** H3 REQUEST *** " + req.method() + " " + path + " from " + req.remoteAddress()
                + "  ua=" + req.headers().firstValue("user-agent").orElse("?") + "  body " + body.length + " B");
        Map<String, String> h = new java.util.HashMap<>();
        req.headers().map().forEach((k, v) -> { if (!v.isEmpty()) h.put(k.toLowerCase(Locale.ROOT), v.get(0)); });
        Reply r = dispatch("h3", path, h, body);
        resp.setStatus(r.status);
        resp.addHeader("content-type", "application/octet-stream");
        try (OutputStream o = resp.getOutputStream()) {
            o.write(r.body);
        }
        log("  -> " + r.status + " (" + r.body.length + " bytes)");
        // After the write, so the reply is already queued when the ack watch starts.
        if (r.exchange) scheduleClose(req.remoteAddress());
    }

    /** A response, transport-neutral. exchange = this answered /Exchange (h3 closes after it). */
    static final class Reply {
        final int status;
        final byte[] body;
        final boolean exchange;
        Reply(int status, byte[] body, boolean exchange) { this.status = status; this.body = body; this.exchange = exchange; }
    }

    /**
     * Every AirDrop/NameDrop request, whichever transport carried it: HTTP/3 on the `_asquic`
     * listener (NameDrop: /Hello /Ask /Exchange) or HTTPS/1.1 on `_airdrop._tcp`
     * (AirDropHttpsServer: /Discover /Ask /Upload, the file-send flow). headers: lower-case names.
     * Which transport the NFC-initiated file send (SNAP label com.apple.airdrop.sharesheet) uses is
     * not yet measured, so both serve the same paths.
     */
    Reply dispatch(String transport, String path, Map<String, String> headers, byte[] body) throws java.io.IOException {
        String p = path.replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        String stem = p.substring(p.lastIndexOf('/') + 1);
        long stamp = System.currentTimeMillis() / 1000;
        save(stamp + "-" + transport + "-" + (stem.isEmpty() ? "root" : stem) + ".body.raw", body);
        NSDictionary rq = parse(body);

        int status = 200;
        NSDictionary out = null;
        if (p.endsWith("hello")) {
            out = new NSDictionary();
            NSDictionary id = new NSDictionary();
            id.put("id", listenerUuid);
            out.put("id", id);
            out.put("featureFlags", rq != null && rq.containsKey("featureFlags") ? rq.get("featureFlags") : NSObject.fromJavaObject(3));
            NSObject ctx = rq != null ? rq.get("contextType") : null;
            if (ctx == null) { NSDictionary u = new NSDictionary(); u.put("unknown", new NSDictionary()); ctx = u; }
            out.put("contextType", ctx);
        } else if (p.endsWith("exchange")) {
            NSObject vc = rq != null ? rq.get("VCardData") : null;
            if (vc instanceof NSData) {
                String name = rq.containsKey("FullName") ? rq.get("FullName").toJavaObject().toString() : "card";
                name = name.replace('\n', ' ').replace('/', '_');
                save("RECEIVED-" + name + ".vcf", ((NSData) vc).bytes());
                log("  peer Handle " + (rq.containsKey("Handle") ? rq.get("Handle").toXMLPropertyList().replaceAll("\\s+", " ") : "(none)"));
                log("  *** RECEIVED CONTACT CARD over NameDrop: " + name + " (" + ((NSData) vc).length() + " B) ***");
                java.util.function.BiConsumer<String, byte[]> cb = onCardReceived;
                if (cb != null) cb.accept(name, ((NSData) vc).bytes());
            } else {
                // Only a TransferID: the iPhone's user chose Receive Only.
                log("  *** /Exchange WITHOUT a card: the iPhone chose Receive Only ***");
                Runnable nc = onNoCard;
                if (nc != null) nc.run();
            }
            out = new NSDictionary();
            NSObject tid = rq != null ? rq.get("TransferID") : null;
            if (tid == null) { NSDictionary t = new NSDictionary(); t.put("id", ""); tid = t; }
            out.put("TransferID", tid);
            // Hold the reply until OUR user chooses (Consent); Receive Only = the TransferID alone.
            if (Consent.awaitShare(s -> log("  /Exchange: " + s))) {
                out.put("FullName", ourName);
                NSDictionary handle = ourHandle();
                if (handle != null) out.put("Handle", handle);
                log("  our Handle " + (handle == null ? "(none)" : handle.toXMLPropertyList().replaceAll("\\s+", " ")));
                out.put("VCardData", new NSData(ourVcard));
                log("  *** /Exchange -- answering 200 with our own card ***");
            } else {
                log("  *** /Exchange -- answering 200 WITHOUT our card (Receive Only) ***");
            }
        } else if (p.endsWith("discover")) {
            out = new NSDictionary();
            out.put("ReceiverMediaCapabilities", new NSData("{\"Version\": 1}".getBytes(StandardCharsets.UTF_8)));
            out.put("ReceiverComputerName", computerName);
            out.put("ReceiverModelName", COMPUTER_MODEL);
            out.put("IsAirDropable", true);
            out.put("DeviceSupportFlags", DEVICE_SUPPORT_FLAGS);
        } else if (p.endsWith("ask")) {
            String summary = askSummary(rq);
            // Auto-accept. In the file-send flow the iPhone shows no prompt and the RECEIVER decides
            // (project notes); a consent prompt in the app is a later step.
            log("  *** /Ask over " + transport + " -- ACCEPTING: " + summary + " ***");
            java.util.function.Consumer<String> cb = onAsk;
            if (cb != null) cb.accept(transport + " " + summary);
            out = new NSDictionary();
            out.put("ReceiverModelName", COMPUTER_MODEL);
            out.put("ReceiverComputerName", computerName);
        } else if (p.endsWith("upload")) {
            String ct = headers.getOrDefault("content-type", "?");
            log("  *** /Upload over " + transport + " -- " + body.length + " B, content-type " + ct
                    + ", TransferID " + headers.getOrDefault("transferid", "?")
                    + ", TotalBytes " + headers.getOrDefault("totalbytes", "?") + " ***");
            try {
                // One directory per upload: two sends in the same second must not merge.
                File dir = new File(outDir, stamp + "-" + transport + "-" + UPLOAD_SEQ.incrementAndGet() + "-files");
                List<AirDropFiles.Entry> got = AirDropFiles.extract(AirDropFiles.toCpio(body), dir);
                log("  *** RECEIVED " + got.size() + " FILE(S) over AirDrop (" + transport + "): " + got + " -> " + dir + " ***");
                java.util.function.BiConsumer<File, List<AirDropFiles.Entry>> cb = onFilesReceived;
                if (cb != null) cb.accept(dir, got);
            } catch (java.io.IOException e) {
                // The raw body is saved above; keep it and report, so a new framing can be decoded later.
                log("  !! /Upload not decoded: " + e.getMessage() + " (raw body kept)");
                status = 400;
            }
        } else {
            log("  !! UNKNOWN PATH " + path + " -- 404. This is new protocol; record it.");
            status = 404;
        }
        byte[] payload = out == null ? new byte[0] : BinaryPropertyListWriter.writeToArray(out);
        return new Reply(status, payload, p.endsWith("exchange"));
    }

    /** "<sender> -> N item(s): name1, name2" from an /Ask plist (keys as opendrop's client sends). */
    static String askSummary(NSDictionary rq) {
        if (rq == null) return "(no plist body)";
        Object sender = rq.containsKey("SenderComputerName") ? rq.get("SenderComputerName").toJavaObject() : "?";
        StringBuilder sb = new StringBuilder(String.valueOf(sender));
        NSObject files = rq.get("Files");
        if (files instanceof com.dd.plist.NSArray) {
            com.dd.plist.NSArray a = (com.dd.plist.NSArray) files;
            sb.append(" -> ").append(a.count()).append(" item(s):");
            for (NSObject f : a.getArray()) {
                if (f instanceof NSDictionary && ((NSDictionary) f).containsKey("FileName")) {
                    sb.append(' ').append(((NSDictionary) f).get("FileName").toJavaObject());
                }
            }
        } else if (rq.containsKey("Items")) {
            sb.append(" -> items ").append(rq.get("Items").toJavaObject());
        }
        return sb.toString();
    }

    private static final java.util.concurrent.atomic.AtomicInteger UPLOAD_SEQ = new java.util.concurrent.atomic.AtomicInteger();

    /** Called with the sender + item summary for every /Ask (auto-accepted). The engine sets it. */
    public static volatile java.util.function.Consumer<String> onAsk;
    /** Called with (directory, files) for every decoded /Upload. The engine sets it. */
    public static volatile java.util.function.BiConsumer<File, List<AirDropFiles.Entry>> onFilesReceived;

    /**
     * A completed /Exchange ends the session. close() is an immediate close that drops unacked
     * stream data, so wait until the peer has acked our reply (AckWatch), capped at
     * exchangeCloseCapMs. The old fixed 1 s fired before a lost reply's first resend on mosey0
     * (PTO ~1.2 s): the iPhone showed "Error sharing" and Kwik logged data sent 1212 instead of 773.
     */
    private void scheduleClose(InetSocketAddress peer) {
        QuicConnection c0 = conns.get(peer);
        AckWatch w = null;
        if (closeOnAck && c0 != null) {
            try {
                w = AckWatch.bind(c0);
            } catch (ReflectiveOperationException | RuntimeException e) {
                log("  ack watch unavailable (" + e + "); closing after a fixed " + EXCHANGE_CLOSE_DELAY_MS + " ms");
            }
        }
        if (w == null) {
            timer.schedule(() -> closeNow(peer, "fixed " + EXCHANGE_CLOSE_DELAY_MS + " ms delay"),
                    EXCHANGE_CLOSE_DELAY_MS, TimeUnit.MILLISECONDS);
            return;
        }
        final AckWatch watch = w;
        final long t0 = System.nanoTime();
        final int[] quiet = {0};
        final java.util.concurrent.ScheduledFuture<?>[] task = {null};
        task[0] = timer.scheduleWithFixedDelay(() -> {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            boolean pending;
            try {
                pending = watch.pending();
            } catch (ReflectiveOperationException | RuntimeException e) {
                pending = ms < EXCHANGE_CLOSE_DELAY_MS;   // unreadable now: degrade to the old delay
            }
            // Two quiet polls in a row: a packet declared lost is re-queued in the same call, but
            // be safe against reading between the in-flight decrement and the re-queue.
            quiet[0] = pending ? 0 : quiet[0] + 1;
            if (quiet[0] >= 2 || ms >= exchangeCloseCapMs) {
                task[0].cancel(false);
                closeNow(peer, quiet[0] >= 2 ? "reply acked after " + ms + " ms"
                        : "cap " + exchangeCloseCapMs + " ms reached, reply still unacked");
            }
        }, ACK_POLL_MS, ACK_POLL_MS, TimeUnit.MILLISECONDS);
    }

    private void closeNow(InetSocketAddress peer, String why) {
        QuicConnection c = conns.remove(peer);
        if (c != null) {
            log("  *** closing the QUIC connection after /Exchange (" + why + ") ***");
            c.close();
            java.util.function.BiConsumer<String, String> cb = onExchangeClosed;
            if (cb != null) cb.accept(String.valueOf(peer), why);
        }
    }

    /** Called with (peer address, why) when we close a connection after /Exchange. */
    public static volatile java.util.function.BiConsumer<String, String> onExchangeClosed;

    private static NSDictionary parse(byte[] b) {
        if (b.length == 0) return null;
        try {
            NSObject o = BinaryPropertyListParser.parse(new ByteArrayInputStream(b));
            return o instanceof NSDictionary ? (NSDictionary) o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Called with (sender's full name, vCard bytes) for every card received. The engine sets it. */
    public static volatile java.util.function.BiConsumer<String, byte[]> onCardReceived;
    /** The iPhone's /Exchange carried no card (its user chose Receive Only). */
    public static volatile Runnable onNoCard;
    /** Called with the peer address on every completed QUIC handshake. The engine sets it. */
    public static volatile java.util.function.Consumer<String> onPeerConnected;

    private void save(String name, byte[] b) {
        try (FileOutputStream f = new FileOutputStream(new File(outDir, name))) {
            f.write(b);
        } catch (Exception e) {
            log("  could not save " + name + ": " + e);
        }
    }

    static KeyStore keyStore(String certPem, String keyPem, char[] pw) throws Exception {
        try (InputStream c = new FileInputStream(certPem); InputStream k = new FileInputStream(keyPem)) {
            return keyStore(c, k, pw);
        }
    }

    public static KeyStore keyStore(InputStream certPem, InputStream keyPem, char[] pw) throws Exception {
        String k = new String(keyPem.readAllBytes())
                .replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(k)));
        Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(certPem);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("snap", priv, pw, new Certificate[] {cert});
        return ks;
    }

    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        String uuid = new org.json.JSONObject(new String(Files.readAllBytes(Paths.get(a[3])))).getString("bonjour_listener_uuid");
        File out = new File(a[4]);
        char[] pw = "snap".toCharArray();
        serve(port, keyStore(a[1], a[2], pw), pw, uuid, out);
        Thread.sleep(Long.MAX_VALUE);
    }

    /** The receiver the last serve() started; AirDropHttpsServer dispatches into the same one. */
    public static volatile NameDropReceiver instance;

    /** Start the receiver and return its connector (call close() on it to shut down). */
    public static ServerConnector serve(int port, KeyStore ks, char[] pw, String uuid, File out) throws Exception {
        out.mkdirs();
        // A post-quantum key share (X25519MLKEM768) makes the ClientHello span two Initials; Kwik
        // drops a non-final Initial with < 700 B of CRYPTO data unless this is off. One-phone peer.
        System.setProperty("tech.kwik.core.min-crypto-data-check", "disabled");
        SysOutLogger klog = new SysOutLogger();
        klog.logInfo(true);
        klog.logWarning(true);
        if (System.getenv("H3_DEBUG") != null) { klog.logDebug(true); klog.logPackets(true); }
        if (System.getenv("H3_RECOVERY") != null) { klog.logRecovery(true); klog.logStats(true); }

        // ⚠️ Agent15's PEM path is RSA-only; the SNAP key is P-256, so go through a KeyStore.
        ServerConnector srv = ServerConnector.builder()
                .withPort(port)
                .withKeyStore(ks, "snap", pw, "secp256r1")
                .withConfiguration(ServerConnectionConfig.builder()
                        .maxIdleTimeoutInSeconds(60)   // > Consent.WAIT_MS: /Exchange may wait on the user
                        .maxOpenPeerInitiatedBidirectionalStreams(50)
                        .maxOpenPeerInitiatedUnidirectionalStreams(10)
                        // AirDrop /Upload over h3: with Kwik's default windows a real iPhone sending a
                        // 3.7 MB photo was flow-control blocked the whole way (11,450 DATA_BLOCKED /
                        // STREAM_DATA_BLOCKED frames, ~15 s; 2026-11-29). Flupke buffers the body in memory
                        // anyway, so let the sender run ahead. NameDrop's few-KB exchange is unaffected.
                        .maxConnectionBufferSize(16L << 20)
                        .maxBidirectionalStreamBufferSize(8L << 20)
                        .build())
                .withLogger(klog)
                .build();

        NameDropReceiver rx = new NameDropReceiver(uuid, out);
        instance = rx;
        Http3ApplicationProtocolFactory h3 = new Http3ApplicationProtocolFactory(rx::handle);
        srv.registerApplicationProtocol("h3", new ApplicationProtocolConnectionFactory() {
            @Override
            public ApplicationProtocolConnection createConnection(String protocol, QuicConnection c) {
                InetSocketAddress peer = c instanceof tech.kwik.core.server.impl.ServerConnectionImpl
                        ? ((tech.kwik.core.server.impl.ServerConnectionImpl) c).getInitialRemoteAddress() : null;
                log("*** QUIC HANDSHAKE COMPLETED *** alpn=" + protocol + " peer=" + peer);
                if (peer != null) rx.conns.put(peer, c);
                java.util.function.Consumer<String> cb = onPeerConnected;
                if (cb != null) cb.accept(String.valueOf(peer));
                return h3.createConnection(protocol, c);
            }
            @Override public int maxConcurrentPeerInitiatedUnidirectionalStreams() { return h3.maxConcurrentPeerInitiatedUnidirectionalStreams(); }
            @Override public long maxTotalPeerInitiatedUnidirectionalStreams() { return h3.maxTotalPeerInitiatedUnidirectionalStreams(); }
            @Override public int maxConcurrentPeerInitiatedBidirectionalStreams() { return h3.maxConcurrentPeerInitiatedBidirectionalStreams(); }
            @Override public int minUnidirectionalStreamReceiverBufferSize() { return h3.minUnidirectionalStreamReceiverBufferSize(); }
            @Override public long maxUnidirectionalStreamReceiverBufferSize() { return h3.maxUnidirectionalStreamReceiverBufferSize(); }
        });
        srv.start();
        log("serving HTTP/3 on [::]:" + port + " (ALPN h3), listener " + rx.listenerUuid + ", captures -> " + out);
        log("waiting for the bump to route a QUIC connection here...");
        return srv;
    }
}
