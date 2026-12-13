package com.namedrop.card.root;

import com.namedrop.card.SnapBlobs;
import com.namedrop.card.h3.AirDropHttpsServer;
import com.namedrop.card.h3.NameDropReceiver;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.NetworkInterface;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;

import tech.kwik.core.server.ServerConnector;

/**
 * The root half of "engage NameDrop", one process the app starts and owns:
 *
 *   su -c 'CLASSPATH=<apk> app_process /system/bin com.namedrop.card.root.Engine'
 *
 * 1. check the bundled TLS key is SNAP key 1 in the ServerInfo the card hands out
 * 2. raise mosey0 via IMoseyService.start (the link lives while we hold the token)
 * 3. route it: `ip -6 rule add pref 9999 oif mosey0 lookup <its table>` (else replies fail with
 *    ENETUNREACH and the iPhone shows "Error sharing")
 * 4. start the QUIC/HTTP/3 receiver on [::]:60192
 * 5. announce `<uuid>._asquic._udp` on mosey0 every 2 s
 *
 * Talks to the app with one `ENGINE <TAG> <detail>` line per event on stdout. `stop` on stdin, or
 * stdin EOF (the app died), shuts down, so the link and routing rule never outlive the app.
 */
public final class Engine {
    static final String IFACE = "mosey0";
    static final int PORT = 60192;
    static final int RULE_PREF = 9999;
    static final File OUT = new File("/data/local/tmp/namedrop/received");

    private static final Object OUT_LOCK = new Object();

    static void emit(String tag, String detail) {
        synchronized (OUT_LOCK) {
            System.out.println("ENGINE " + tag + (detail == null || detail.isEmpty() ? "" : " " + detail));
            System.out.flush();
        }
    }

    private static String sh(String cmd) throws Exception {
        Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return out;
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static InputStream res(String name) {
        InputStream in = Engine.class.getClassLoader().getResourceAsStream("namedrop/" + name);
        if (in == null) throw new IllegalStateException("resource namedrop/" + name + " missing from the APK");
        return in;
    }

    /** The cert's public key must be SNAP key 1, i.e. appear inside the ServerInfo the card sends. */
    private static void checkIdentity() throws Exception {
        X509Certificate c;
        try (InputStream in = res("snapkey-cert.pem")) {
            c = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        byte[] spki = c.getPublicKey().getEncoded();
        int at = indexOf(SnapBlobs.SERVERINFO, spki);
        if (at < 0) {
            throw new IllegalStateException("bundled cert key is NOT the card's SNAP key 1 -- the TLS and NFC"
                    + " halves have drifted (regenerate both from identity/snap-identity.json)");
        }
        emit("IDENTITY", "listener " + SnapBlobs.LISTENER_UUID + ", cert key == SNAP key 1 (" + spki.length
                + " B at ServerInfo+" + at + ")");
    }

    private static String waitLinkLocal(long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            NetworkInterface ni = NetworkInterface.getByName(IFACE);
            if (ni != null && ni.isUp()) {
                byte[] ll = MdnsAnnouncer.linkLocal(ni);
                if (ll != null) return java.net.InetAddress.getByAddress(ll).getHostAddress();
            }
            Thread.sleep(250);
        }
        return null;
    }

    /** The per-interface table the kernel put mosey0's fe80::/64 route in. */
    private static String findTable(long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            for (String ln : sh("ip -6 route show table all").split("\n")) {
                String[] f = ln.trim().split("\\s+");
                if (f.length >= 5 && f[0].equals("fe80::/64") && f[1].equals("dev") && f[2].equals(IFACE)
                        && f[3].equals("table")) {
                    return f[4];
                }
            }
            Thread.sleep(250);
        }
        return null;
    }

    private static MoseyLink link;
    private static ServerConnector rx;
    private static MdnsAnnouncer announcer;
    private static volatile KeyStore tlsKeys;
    private static volatile String connecting;

    /**
     * We completed SNAP as the reader (SnapReader), so the iPhone is the card and waits for us to
     * connect to its `_asquic` listener. Find it on mosey0 and run /Hello /Ask /Exchange.
     */
    static void connect(String uuid) {
        if (uuid.isEmpty() || tlsKeys == null) {
            emit("SEND", "connect ignored: " + (uuid.isEmpty() ? "no uuid" : "receiver not up"));
            return;
        }
        synchronized (Engine.class) {
            if (uuid.equalsIgnoreCase(connecting)) return;   // one client per bump
            connecting = uuid;
        }
        final java.util.List<com.namedrop.card.h3.AirDropSend.Item> files = new java.util.ArrayList<>(OUTGOING);
        Thread t = new Thread(() -> {
            try {
                emit("SEND", "looking for " + uuid + "._asquic._udp on " + IFACE
                        + (files.isEmpty() ? "" : " to send " + files.size() + " file(s)"));
                java.net.InetSocketAddress at = com.namedrop.card.h3.MdnsPeerWatch.await(IFACE, uuid, 12000,
                        s -> emit("SEND", s.replaceFirst("^SEND ", "")));
                if (at == null) return;
                if (!files.isEmpty()) {
                    // A file is queued: this bump is an AirDrop send, not a card exchange.
                    com.namedrop.card.h3.NameDropSender.Outcome o = com.namedrop.card.h3.NameDropSender
                            .runFiles(at.getAddress(), at.getPort(), uuid, tlsKeys, "snap".toCharArray(), files,
                                    NameDropReceiver.computerName, new java.io.File(SEND_SCRATCH),
                                    s -> emit("SEND", s.replaceFirst("^SEND ", "")));
                    emit("SEND", "done: " + o);
                    if (o.ok()) {
                        OUTGOING.removeAll(files);
                        emit("SENT", files.size() + " " + Base64.getEncoder().encodeToString(
                                files.get(0).name.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    } else {
                        emit("SEND_FAILED", o.ask == 200 ? "upload " + o.upload
                                : o.ask > 0 ? "declined (/Ask " + o.ask + ")" : o.error != null ? o.error : "hello " + o.hello);
                    }
                    return;
                }
                com.namedrop.card.h3.NameDropSender.Outcome o = com.namedrop.card.h3.NameDropSender
                        .runWithOurCard(at.getAddress(), at.getPort(), uuid, tlsKeys, "snap".toCharArray(),
                                s -> emit("SEND", s.replaceFirst("^SEND ", "")));
                emit("SEND", "done: " + o);
                if (o.ok()) {
                    emit("RECEIVED", Base64.getEncoder().encodeToString(o.peerName.getBytes())
                            + " " + Base64.getEncoder().encodeToString(o.peerVcard));
                } else if (o.exchange == 200) {
                    emit("NOCARD", "the iPhone chose Receive Only");
                }
            } catch (Throwable e) {
                emit("SEND", "failed: " + e + " (at " + where(e) + ")");
            } finally {
                synchronized (Engine.class) {
                    if (uuid.equalsIgnoreCase(connecting)) connecting = null;
                }
            }
        }, "sender");
        t.setDaemon(true);
        t.start();
    }
    /**
     * Files queued to send (the app's `sendfile` lines). While non-empty, a bump that ends with the
     * iPhone listening runs /Ask + /Upload instead of /Exchange.
     */
    static final java.util.List<com.namedrop.card.h3.AirDropSend.Item> OUTGOING =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    static final String SEND_SCRATCH = "/data/local/tmp/namedrop";

    /** sendfile <b64 path> <b64 name> [<b64 uti>] */
    static void queueFile(String args) {
        try {
            String[] f = args.split(" ");
            Base64.Decoder d = Base64.getDecoder();
            String path = new String(d.decode(f[0]), java.nio.charset.StandardCharsets.UTF_8);
            String name = new String(d.decode(f[1]), java.nio.charset.StandardCharsets.UTF_8);
            String uti = f.length > 2 ? new String(d.decode(f[2]), java.nio.charset.StandardCharsets.UTF_8) : null;
            if (!new java.io.File(path).canRead()) {
                emit("SEND_FAILED", "cannot read " + path);
                return;
            }
            com.namedrop.card.h3.AirDropSend.Item it = new com.namedrop.card.h3.AirDropSend.Item(path, name, uti);
            OUTGOING.add(it);
            emit("SEND", "queued " + it + " (" + OUTGOING.size() + " in queue)");
        } catch (Exception e) {
            emit("SEND_FAILED", "bad sendfile line: " + e);
        }
    }
    private static AirDropHttpsServer https;
    static final int AIRDROP_PORT = 8770;
    static final String NO_AIRDROP_TCP = "/data/local/tmp/namedrop/no-airdrop-tcp";
    private static boolean ruleAdded;
    private static volatile boolean stopped;
    // Rolling mosey0 capture for the session, so a stall comes with its packets.
    // 3 x 4 MB ring at /data/local/tmp/namedrop/ring.pcap{0,1,2}.
    static final String RING = "/data/local/tmp/namedrop/ring.pcap";
    private static Process ring;
    /**
     * `logcat -f` of mosey_daemon (AWDL sync, peers, neighbours) into its own rotating file, since the
     * main logcat buffer only holds about a minute.
     */
    private static Process moseyLog;
    static final String MOSEY_LOG = "/data/local/tmp/namedrop/mosey.log";

    private static synchronized void shutdown(String why) {
        if (stopped) return;
        stopped = true;
        emit("STOPPING", why);
        if (emitter != null) emitter.stop();
        if (moduleArmed) {
            disarmModule();
            emit("HOOK", "module disarmed");
        }
        if (gapLog != null) gapLog.destroy();
        if (ring != null && ring.isAlive()) {
            ring.destroy();
            emit("CAPTURE", "stopped " + RING + "{0,1,2}");
        }
        if (moseyLog != null && moseyLog.isAlive()) {
            moseyLog.destroy();
            emit("CAPTURE", "stopped " + MOSEY_LOG);
        }
        if (announcer != null) announcer.shutdown();
        if (https != null) https.close();
        if (rx != null) {
            try { rx.close(); } catch (Exception e) { emit("WARN", "receiver close: " + e); }
        }
        if (ruleAdded) {
            try { sh("ip -6 rule del pref " + RULE_PREF); } catch (Exception e) { emit("WARN", "rule del: " + e); }
        }
        if (link != null) link.stop();
        emit("STOPPED", announcer == null ? "" : "announced " + announcer.sent + "x");
    }

    private static String cardPath;
    private static volatile String stage = "start";

    /** The top stack frame (and the first one in our own code, if different) of a throwable. */
    private static String where(Throwable t) {
        StackTraceElement[] st = t.getStackTrace();
        if (st.length == 0) return "?";
        String top = st[0].toString();
        for (StackTraceElement e : st) {
            if (e.getClassName().startsWith("com.namedrop.")) {
                return e == st[0] ? top : top + " via " + e;
            }
        }
        return top;
    }

    // ---- screen stills for the always-on overlay (BumpOverlay) ----
    // Only root can read another app's pixels. `still <path> <uid>`: screencap raw RGBA to <path>.tmp,
    // owned by <uid>, then rename into place. Answers `STILL ok <path> <ms>` or `STILL failed <why>`.
    private static final java.util.concurrent.ExecutorService STILLS =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private static void still(String args) {
        String[] a = args.split(" ");
        if (a.length != 2 || !a[0].startsWith("/data/") || a[0].contains("..")) {
            emit("STILL", "failed bad args");
            return;
        }
        STILLS.execute(() -> {
            long t0 = System.nanoTime();
            File out = new File(a[0]), tmp = new File(a[0] + ".tmp");
            try {
                int uid = Integer.parseInt(a[1]);
                Process p = new ProcessBuilder("/system/bin/screencap", tmp.getAbsolutePath())
                        .redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                int code = p.waitFor();
                if (code != 0 || !tmp.exists()) throw new IllegalStateException("screencap exited " + code);
                android.system.Os.chown(tmp.getAbsolutePath(), uid, uid);
                android.system.Os.chmod(tmp.getAbsolutePath(), 0600);
                if (!tmp.renameTo(out)) throw new IllegalStateException("rename failed");
                emit("STILL", "ok " + out + " " + (System.nanoTime() - t0) / 1_000_000);
            } catch (Exception e) {
                tmp.delete();
                emit("STILL", "failed " + e);
            }
        });
    }

    /** The NFC hook (the LSPosed module, below) is rewriting discovery: hooked timing. */
    private static volatile boolean hookActive;

    // ---- the ECP emit cycle, run as uid 0 ----
    // Opt-in: `touch /data/local/tmp/namedrop/root-emit`. Then the Engine owns reader mode (uid 0 isn't
    // reset when the app leaves the foreground), and the app stops touching it after
    // `ENGINE EMITTER started`. Timing: hooked 500/300, unhooked 500/2000 (NameDropControl's values).
    static final String ROOT_EMIT = "/data/local/tmp/namedrop/root-emit";
    private static RootEmitter emitter;

    private static void emitterTiming() {
        RootEmitter e = emitter;
        if (e == null) return;
        if (hookActive) e.setCycle(500, 300);   // = NameDropControl.HOOKED_ON_MS/OFF_MS
        else e.setCycle(500, 2000);
    }

    private static void startEmitter() {
        if (!new File(ROOT_EMIT).exists()) {
            emit("EMITTER", "app-driven (no " + ROOT_EMIT + ")");
            return;
        }
        try {
            RootEmitter e = new RootEmitter(Engine::emit);
            emitter = e;
            emitterTiming();
            e.start();
        } catch (Exception ex) {
            emitter = null;
            emit("EMITTER_ERROR", "root emitter unavailable: " + ex + " -- app-driven");   // never fatal
        }
    }

    // ---- the NFC coexist hook (xposed/NfcCoexistModule + cpp/nd_nfc_hook.cpp) ----
    // LSPosed loads it into com.google.android.nfc so the phone can emit ECP and stay an HCE card at
    // once. It acts only while debug.namedrop.hook=1; its "rewrite ok" log line means it's active.
    // Optional: without it the app uses the unhooked 500/2000 timing.
    static final String HOOK_PROP = "debug.namedrop.hook";
    static final long MODULE_TIMEOUT_MS = 8_000;
    private static Process moduleLog;
    private static volatile boolean moduleArmed, modulePresent;

    /**
     * Is LSPosed installed (a Magisk module named "lsposed", or "zygisk_vector" in Vector)? Without it,
     * skip the module wait. The NFC service's memory map is no use here: it maps our APK anyway.
     * Unknown counts as present.
     */
    private static boolean moduleMaybeLoaded() {
        try {
            String mods = sh("ls /data/adb/modules/ && echo __OK__");
            if (!mods.contains("__OK__")) return true;
            String m = mods.toLowerCase(java.util.Locale.ROOT);
            // JingMatrix's fork was renamed Vector in v2.0 (module id zygisk_vector).
            return m.contains("lsposed") || m.contains("vector");
        } catch (Exception e) {
            return true;
        }
    }

    private static void startHook() {
        if (!moduleMaybeLoaded()) {
            emit("HOOK", "unavailable: LSPosed/Vector is not installed -- unhooked timing");
            return;
        }
        try {
            String since = String.format(java.util.Locale.ROOT, "%.3f", System.currentTimeMillis() / 1000.0);
            Process lc = new ProcessBuilder("logcat", "-v", "brief", "-T", since, "-s", "NDHOOK:I")
                    .redirectErrorStream(true).start();
            moduleLog = lc;
            // Reset first: the module only notices a change of the switch, and a killed Engine leaves it at 1.
            sh("setprop " + HOOK_PROP + " 0");
            emit("HOOK", "arming the LSPosed module (" + HOOK_PROP + "=1) once the screen is on");
            Thread rd = new Thread(() -> readModuleLog(lc), "module-log");
            rd.setDaemon(true);
            rd.start();
        } catch (Exception e) {
            emit("HOOK", "failed: module arm: " + e + " -- unhooked timing");
            disarmModule();
            return;
        }
        // The module sees the switch only at an enableDiscovery call, and there are none with the screen
        // off. So wait for the screen to be on and unlocked, show it 0, then 1, then start the timeout.
        Thread arm = new Thread(() -> {
            RootEmitter gate = new RootEmitter((t, d) -> { });
            try {
                while (!stopped && !gate.screenOk()) Thread.sleep(300);
                if (stopped) return;
                // Until the module answers, bumps fail ("Hold closer to share"), so keep this short: flip to 1 once
                // the module logs "disarmed", or after ARM_SEE_ZERO_MS.
                long t0 = System.currentTimeMillis();
                while (!stopped && !moduleSawZero && System.currentTimeMillis() - t0 < ARM_SEE_ZERO_MS) Thread.sleep(20);
                if (stopped) return;
                sh("setprop " + HOOK_PROP + " 1");
                emit("HOOK", "switch on " + (System.currentTimeMillis() - t0) + " ms after the screen was ready ("
                        + (moduleSawZero ? "module saw the reset" : "no reset to see") + ")");
                moduleArmed = true;
            } catch (Exception e) {
                emit("HOOK", "module arm failed: " + e);
                return;
            }
            armTimeout();
        }, "module-arm");
        arm.setDaemon(true);
        arm.start();
    }

    private static void armTimeout() {
        Thread to = new Thread(() -> {
            try { Thread.sleep(MODULE_TIMEOUT_MS); } catch (InterruptedException ignored) { }
            if (stopped || hookActive) return;
            if (!modulePresent) {
                // The module may be loaded but silent (no enableDiscovery calls yet). Keep listening; its first
                // "rewrite ok" switches us to hooked timing (readModuleLog).
                emit("HOOK", "unavailable: the LSPosed module has not answered in " + MODULE_TIMEOUT_MS / 1000
                        + " s (screen off, or the module is not enabled) -- unhooked timing until it does");
            } else {
                disarmModule();
                emit("HOOK", "failed: LSPosed module answered but made no rewrite -- unhooked timing");
            }
        }, "module-timeout");
        to.setDaemon(true);
        to.start();
    }

    /** The running module handles the listen-only gap marker (it logged "caps: gap"). */
    private static volatile boolean moduleGap;

    /** The module logged "disarmed": it has seen the 0, so the 1 that follows will register. */
    private static volatile boolean moduleSawZero;
    static final long ARM_SEE_ZERO_MS = 700;

    private static void readModuleLog(Process lc) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(lc.getInputStream()))) {
            String ln;
            while ((ln = r.readLine()) != null) {
                if (!ln.contains("NDHOOK")) continue;
                modulePresent = true;
                if (ln.contains("NOT hooked") || ln.contains("MISSING") || ln.contains("failed")) {
                    // Without its native half the module refuses to rewrite; report it and stay unhooked.
                    emit("HOOK", "failed: LSPosed module without its native half (" + ln.substring(ln.indexOf("NDHOOK")) + ")");
                    disarmModule();
                    return;
                }
                // Only the code running in the NFC service counts: after an APK update that's the old code until reboot.
                if (ln.contains("caps: gap")) moduleGap = true;
                if (ln.contains("disarmed (")) moduleSawZero = true;
                if (ln.contains("rewrite ok")) {
                    if (!hookActive && !gapBypassed) {
                        hookActive = true;
                        emit("HOOK", "active rm-listen" + (moduleGap ? "+gap" : "") + " (LSPosed module)");
                        emitterTiming();
                    }
                    emit("HOOK_REWRITES", ln.replaceAll(".*rewrite ok n=(\\d+).*", "$1"));
                } else if (ln.contains("loaded:") && hookActive) {
                    emit("HOOK_LOG", "NFC service restarted; LSPosed re-hooked it: " + ln.substring(ln.indexOf("NDHOOK")));
                } else {
                    emit("HOOK_LOG", ln.substring(ln.indexOf("NDHOOK")));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void disarmModule() {
        try { sh("setprop " + HOOK_PROP + " 0"); } catch (Exception ignored) { }
        moduleArmed = false;
        if (moduleLog != null) moduleLog.destroy();
    }

    // ---- gap watch: the listen-only gap must turn polling off ----
    // The gap is a tech-A reader mode carrying the "NDGAP\0" marker, which only the hook turns into
    // "polling off". If the NFC service stops going through the hook, it airs the marker in front of
    // a type-A poll, and the iPhone opens Apple Wallet. Only a reboot clears it. So after each gap we
    // check the NFC service log for tech_mask = 00; three misses in a row -> HOOK_BYPASSED, and the app
    // falls back to the unhooked cycle.
    static final String GAP_MARKER = "annotation: 4e4447415000";
    // 3, not 2: the first gap can still slip past while the hook finishes installing.
    static final int GAP_BYPASS_LIMIT = 3;
    private static Process gapLog;
    private static volatile boolean gapBypassed;

    private static void startGapWatch() {
        try {
            String since = String.format(java.util.Locale.ROOT, "%.3f", System.currentTimeMillis() / 1000.0);
            Process lc = new ProcessBuilder("logcat", "-v", "brief", "-T", since,
                    "-s", "NfcService:D", "libnfc_nci:D").redirectErrorStream(true).start();
            gapLog = lc;
            Thread rd = new Thread(() -> readGapLog(lc), "gap-watch");
            rd.setDaemon(true);
            rd.start();
        } catch (Exception e) {
            emit("WARN", "gap watch unavailable: " + e);   // never fatal
        }
    }

    private static void readGapLog(Process lc) {
        boolean pending = false;
        int bypassed = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(lc.getInputStream()))) {
            String ln;
            while ((ln = r.readLine()) != null && !stopped) {
                if (ln.contains("setReaderMode: uid=")) {
                    pending = ln.contains("com.namedrop.card") && ln.contains(GAP_MARKER) && hookActive;
                    continue;
                }
                if (!pending) continue;
                int i = ln.indexOf("nfcManager_enableDiscovery: enter; tech_mask = ");
                if (i < 0) continue;
                pending = false;
                String mask = ln.substring(i + "nfcManager_enableDiscovery: enter; tech_mask = ".length()).trim();
                if (mask.equals("00") || mask.equals("0")) {
                    bypassed = 0;
                    continue;
                }
                if (++bypassed >= GAP_BYPASS_LIMIT && !gapBypassed) {
                    gapBypassed = true;
                    hookActive = false;
                    emit("HOOK_BYPASSED", "the listen-only gap was polled onto the air (tech_mask " + mask
                            + "): the NFC service no longer goes through the hook -- reboot the phone; unhooked timing until then");
                    emitterTiming();
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Load the user's card (written by the app's editor); fall back to the built-in one. */
    private static void loadCard() {
        if (cardPath == null) return;
        try {
            byte[] b = java.nio.file.Files.readAllBytes(new File(cardPath).toPath());
            com.namedrop.card.ui.ContactCard c = com.namedrop.card.ui.ContactCard.parse(b);
            if (c.fullName().isEmpty()) throw new IllegalStateException("card has no name");
            NameDropReceiver.setCard(b, c.fullName(), c.email, c.phone, c.first.isEmpty() ? c.fullName() : c.first + "'s Pixel");
            emit("CARD", c.fullName() + " (" + b.length + " B)");
        } catch (Throwable t) {
            emit("WARN", "card " + cardPath + ": " + t + " -- sending the built-in card");
        }
    }

    /** mosey0's link-local, or null if the interface is gone, down or has none. */
    private static String linkLocal() {
        try {
            NetworkInterface ni = NetworkInterface.getByName(IFACE);
            if (ni == null || !ni.isUp()) return null;
            for (java.util.Enumeration<java.net.InetAddress> e = ni.getInetAddresses(); e.hasMoreElements(); ) {
                java.net.InetAddress ia = e.nextElement();
                if (ia instanceof java.net.Inet6Address && ia.isLinkLocalAddress()) return ia.getHostAddress();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Bring mosey0 back after mosey_server dropped it: a fresh session, the routing rule, the capture. */
    private static synchronized void relink() throws Exception {
        if (stopped) return;
        MoseyLink old = link;
        if (old != null) old.stop();
        link = new MoseyLink();
        link.start();
        emit("LINK_REQUESTED", "IMoseyService.start ch 149 (re-raise)");
        String ll = waitLinkLocal(15000);
        if (ll == null) throw new IllegalStateException(IFACE + " did not come back with a link-local in 15 s");
        String table = findTable(5000);
        if (table == null) throw new IllegalStateException("no fe80::/64 route for " + IFACE + " in any table");
        sh("ip -6 rule del pref " + RULE_PREF + " 2>/dev/null");
        String r = sh("ip -6 rule add pref " + RULE_PREF + " oif " + IFACE + " lookup " + table).trim();
        if (!r.isEmpty()) throw new IllegalStateException("ip rule add: " + r);
        ruleAdded = true;
        try {
            if (ring != null) ring.destroy();
            ring = new ProcessBuilder("/system/bin/tcpdump", "-i", IFACE, "-n", "-s", "0", "-U",
                    "-C", "4", "-W", "3", "-w", RING).redirectErrorStream(true)
                    .redirectOutput(new File("/dev/null")).start();
        } catch (Exception e) {
            emit("CAPTURE", "unavailable after re-raise: " + e);
        }
        emit("LINK_UP", IFACE + " " + ll + " (re-raised)");
        emit("ROUTED", "pref " + RULE_PREF + " oif " + IFACE + " lookup " + table);
    }

    public static void main(String[] a) {
        if (a.length > 0) cardPath = a[0];
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown("signal")));
        try {
            emit("STARTING", "pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid());
            if (android.os.Process.myUid() != 0) throw new IllegalStateException("not root (uid " + android.os.Process.myUid() + ")");
            stage = "identity";
            checkIdentity();
            stage = "card";
            loadCard();

            stage = "mosey link (IMoseyService.start)";
            link = new MoseyLink();
            link.start();
            emit("LINK_REQUESTED", "IMoseyService.start ch 149");
            stage = "wait for link-local";
            String ll = waitLinkLocal(15000);
            if (ll == null) throw new IllegalStateException(IFACE + " did not come up with a link-local in 15 s");
            emit("LINK_UP", IFACE + " " + ll);

            stage = "routing rule";
            String table = findTable(5000);
            if (table == null) throw new IllegalStateException("no fe80::/64 route for " + IFACE + " in any table");
            sh("ip -6 rule del pref " + RULE_PREF + " 2>/dev/null");
            String r = sh("ip -6 rule add pref " + RULE_PREF + " oif " + IFACE + " lookup " + table).trim();
            if (!r.isEmpty()) throw new IllegalStateException("ip rule add: " + r);
            ruleAdded = true;
            emit("ROUTED", "pref " + RULE_PREF + " oif " + IFACE + " lookup " + table);
            try {
                new File(RING).getParentFile().mkdirs();
                ring = new ProcessBuilder("/system/bin/tcpdump", "-i", IFACE, "-n", "-s", "0", "-U",
                        "-C", "4", "-W", "3", "-w", RING).redirectErrorStream(true)
                        .redirectOutput(new File("/dev/null")).start();
                emit("CAPTURE", "ring " + RING + "{0,1,2} (3 x 4 MB)");
            } catch (Exception e) {
                emit("CAPTURE", "unavailable: " + e);   // diagnostics only; never fatal
            }
            try {
                // threadtime matches namedrop.log and the ring. -r is in KB: 3 x 8 MB, about 40 min. No -T, so the
                // minute already buffered comes along too.
                moseyLog = new ProcessBuilder("logcat", "-v", "threadtime", "-s", "mosey_daemon:V",
                        "-f", MOSEY_LOG, "-r", "8192", "-n", "3").redirectErrorStream(true)
                        .redirectOutput(new File("/dev/null")).start();
                emit("CAPTURE", "mosey_daemon log " + MOSEY_LOG + "{,.1,.2,.3} (8 MB each)");
            } catch (Exception e) {
                emit("CAPTURE", "mosey_daemon log unavailable: " + e);
            }

            stage = "TLS keystore";
            System.setProperty("tech.kwik.core.min-crypto-data-check", "disabled");
            char[] pw = "snap".toCharArray();
            KeyStore ks;
            try (InputStream c = res("snapkey-cert.pem"); InputStream k = res("snapkey-key.pem")) {
                ks = NameDropReceiver.keyStore(c, k, pw);
            }
            tlsKeys = ks;
            NameDropReceiver.onPeerConnected = peer -> emit("PEER", peer);
            // Share / Receive Only from the app (`consent …` on stdin), held per bump (h3/Consent).
            com.namedrop.card.h3.Consent.enabled = true;
            NameDropReceiver.onNoCard = () -> emit("NOCARD", "the iPhone chose Receive Only");
            NameDropReceiver.onCardReceived = (name, vcf) ->
                    emit("RECEIVED", Base64.getEncoder().encodeToString(name.getBytes())
                            + " " + Base64.getEncoder().encodeToString(vcf));
            OUT.mkdirs();
            NameDropReceiver.onAsk = summary -> emit("ASK", summary);
            NameDropReceiver.onFilesReceived = (dir, files) -> {
                emit("FILES", dir + " " + files);
                // One line per file; the app copies it into Download/AirDrop (NameDropControl.importFile).
                // Base64 because names may contain spaces.
                Base64.Encoder b = Base64.getEncoder();
                for (com.namedrop.card.h3.AirDropFiles.Entry e : files) {
                    emit("FILE", b.encodeToString(e.name.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + " "
                            + b.encodeToString(e.file.getAbsolutePath().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            + " " + e.size);
                }
            };
            stage = "QUIC/h3 receiver";
            rx = NameDropReceiver.serve(PORT, ks, pw, SnapBlobs.LISTENER_UUID, OUT);
            emit("RECEIVER", "[::]:" + PORT + " h3");

            // Also serve the legacy _airdrop._tcp HTTPS transport for file sends.
            // `touch /data/local/tmp/namedrop/no-airdrop-tcp` turns it off.
            stage = "AirDrop HTTPS server";
            int adPort = 0;
            if (new File(NO_AIRDROP_TCP).exists()) {
                emit("RECEIVER", "_airdrop._tcp disabled by " + NO_AIRDROP_TCP);
            } else {
                try {
                    https = AirDropHttpsServer.start(AIRDROP_PORT, ks, pw, NameDropReceiver.instance);
                    adPort = https.port();
                    emit("RECEIVER", "[::]:" + adPort + " https (_airdrop._tcp)");
                } catch (Exception e) {
                    emit("WARN", "AirDrop HTTPS server: " + e + " -- _asquic only");   // never fatal
                }
            }

            stage = "mDNS announcer";
            // Nothing is announced until the app hands out a listener UUID over NFC (`announce <uuid>`): a fresh
            // one per handshake, so no iPhone has it in a stale mDNS cache (SnapIdentity).
            announcer = new MdnsAnnouncer(null, IFACE, PORT, adPort);
            announcer.start();

            // Link watch: mosey_server can take mosey0 down while we hold our token (e.g. when Quick Share
            // uses it too). Gone or without a link-local for > 1.5 s -> re-raise, re-route, restart the
            // capture; back off up to 30 s.
            Thread watch = new Thread(() -> {
                boolean up = true;
                long downSince = 0, nextTry = 0, backoff = 2000;
                while (!stopped) {
                    try {
                        Thread.sleep(1000);
                        long t = System.currentTimeMillis();
                        boolean now = linkLocal() != null;
                        if (now) {
                            if (!up) emit("LINK_UP", IFACE + " (back by itself)");
                            up = true;
                            backoff = 2000;
                            continue;
                        }
                        if (up) {
                            emit("LINK_DOWN", IFACE + " gone or has no link-local");
                            up = false;
                            downSince = t;
                            nextTry = t + 1500;
                        }
                        if (t >= nextTry && !stopped) {
                            try {
                                relink();
                                up = true;
                                backoff = 2000;
                            } catch (Exception e) {
                                emit("WARN", "re-raising " + IFACE + " failed (" + e + "), retry in " + backoff / 1000 + " s");
                                nextTry = t + backoff;
                                backoff = Math.min(backoff * 2, 30_000);
                            }
                        }
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        emit("WARN", "link watch: " + e);
                    }
                }
            }, "link-watch");
            watch.setDaemon(true);
            watch.start();

            stage = "NFC hook";
            emit("READY", "bump away");
            startEmitter();
            startHook();
            startGapWatch();
        } catch (Throwable t) {
            // Name the step and the throwing frame, so an error on the app's screen is traceable without adb.
            emit("ERROR", "during " + stage + ": " + t + " (at " + where(t) + ")");
            shutdown("startup failed");
            System.exit(2);
        }

        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in))) {
            String ln;
            while ((ln = in.readLine()) != null) {
                if (ln.trim().equals("stop")) break;
                if (ln.trim().equals("card")) loadCard();
                if (ln.startsWith("connect ")) {
                    com.namedrop.card.h3.Consent.reset();   // a new bump (we are the reader)
                    connect(ln.substring(8).trim());
                }
                if (ln.startsWith("consent ")) {
                    boolean share = ln.substring(8).trim().equals("share");
                    com.namedrop.card.h3.Consent.set(share);
                    emit("CONSENT", share ? "share" : "receive only");
                }
                if (ln.startsWith("sendfile ")) queueFile(ln.substring(9).trim());
                if (ln.trim().equals("sendclear")) {
                    OUTGOING.clear();
                    emit("SEND", "queue cleared");
                }
                if (ln.startsWith("announce ")) {
                    com.namedrop.card.h3.Consent.reset();   // a new bump (we are the card)
                    String u = ln.substring(9).trim();
                    if (announcer != null) announcer.switchTo(u);
                    if (NameDropReceiver.instance != null) NameDropReceiver.instance.setListener(u);
                }
                if (ln.startsWith("still ")) still(ln.substring(6).trim());
                if (ln.startsWith("hold ") && emitter != null) {
                    try { emitter.holdFor(Long.parseLong(ln.substring(5).trim())); } catch (NumberFormatException ignored) { }
                }
            }
            shutdown(ln == null ? "stdin closed (app gone)" : "stop requested");
        } catch (Exception e) {
            shutdown("stdin: " + e);
        }
        System.exit(0);
    }
}
