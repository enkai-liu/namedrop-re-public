package com.namedrop.card;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * "Engage NameDrop" from inside the app: owns the root engine process (root/Engine.java, started
 * through Magisk `su`) and arms the NFC card.
 *
 * Engage = card armed (CYCLE 500/2000, rotating payload, NDEF refused — the configuration that
 * completed every Pixel exchange) + the engine: mosey0 up, routed, receiver on, `_asquic`
 * announced. Disengage = `stop` to the engine, card back to OFF.
 *
 * ⚠️ Magisk v31.1 has NO root prompt. The app's uid needs a grant in Magisk → Superuser, or `su`
 * answers "Permission denied" and the engine never starts (reported as SU_DENIED).
 */
final class NameDropControl {
    interface Listener {
        void onEngineEvent(String tag, String detail);
    }

    private static final String TAG = "NDENGINE";
    /** Wall time of the engine's last PEER line; NameDropHceService reads it to flag a STALL. */
    static volatile long lastPeerMs = 0;

    /** Emitter timing while the hook is live; unhooked stays 500/2000 (the measured knee). */
    // Hooked: ON = the frame burst (the card answers during it too); OFF = the listen-only gap, the
    // iPhone's only window to poll us as a reader. 300 ms since 2026-11-29 (gap A/B, iPhone nfcd log,
    // share-sheet AirDrop takes): iPhone reader sessions found our card 6/6 at 300 vs 5/6 at 150 (and
    // 0/2 in the 20:03 take), tag verdicts 8 vs 17, no fall-backs to our reader. Small n; no cost seen.
    // evidence take pixel-gap-ab-20261129.
    static final int HOOKED_ON_MS = 500, HOOKED_OFF_MS = 300;
    // Frames: 3 NameDrop bursts per AirDrop burst. NameDrop-ONLY was tried and is WORSE (2026-11-20,
    // same night, hooked 500/150): first boop per NameDrop-burst activation 6/9 under 3:1 vs 2/14
    // NameDrop-only. The boop comes in NameDrop bursts, but only while AirDrop frames are also on the
    // air -- a real iPhone sends both. Never drop the AirDrop frame. Ratio sweeps over adb:
    // emit_cycle --ei nd_per_ad N (EcpEmitter.NAMEDROP_ONLY = none).
    static final int ND_PER_AD = 3;

    /**
     * The hooked timing actually used: HOOKED_ON_MS/OFF_MS unless overridden over adb for an A/B (the OFF
     * step is the listen-only gap, the iPhone's only chance to poll us as a reader). Persisted, so a Start
     * or a relaunch keeps it; on_ms 0 restores the defaults.
     *   adb shell am broadcast -p com.namedrop.card -a com.namedrop.card.SET_MODE \
     *       --es mode hooked_cycle --ei on_ms 500 --ei off_ms 300
     */
    private static volatile int hookedOnMs = HOOKED_ON_MS, hookedOffMs = HOOKED_OFF_MS;

    private static void loadHookedCycle(Context ctx) {
        android.content.SharedPreferences p = ctx.getSharedPreferences("hooked_cycle", Context.MODE_PRIVATE);
        hookedOnMs = p.getInt("on_ms", HOOKED_ON_MS);
        hookedOffMs = p.getInt("off_ms", HOOKED_OFF_MS);
    }

    static void setHookedCycle(Context ctx, int onMs, int offMs) {
        if (onMs <= 0 || offMs <= 0) {
            onMs = HOOKED_ON_MS;
            offMs = HOOKED_OFF_MS;
        }
        ctx.getSharedPreferences("hooked_cycle", Context.MODE_PRIVATE).edit()
                .putInt("on_ms", onMs).putInt("off_ms", offMs).apply();
        hookedOnMs = onMs;
        hookedOffMs = offMs;
        boolean live = hooked || hookPending;
        Probe.line("HOOKED CYCLE -> on=" + onMs + "ms off(gap)=" + offMs + "ms"
                + (onMs == HOOKED_ON_MS && offMs == HOOKED_OFF_MS ? " (default)" : " (override)")
                + (live ? ", applied now" : ", applies at the next hooked Start"));
        if (live) EcpEmitter.setCycle(onMs, offMs);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Process proc;
    private static OutputStream stdin;
    private static volatile String state = "OFF";
    private static volatile String lastCard;
    private static volatile boolean hooked;
    /** Engine started, hook not yet active or given up: keep the default frame off the air. */
    private static volatile boolean hookPending;

    static boolean isHookPending() {
        return hookPending;
    }

    /** The live hook is the Frida script, which implements the listen-only gap (GAP_HEX). */
    private static volatile boolean hookKnowsGap;

    static boolean hookKnowsGap() {
        return hookKnowsGap;
    }
    /**
     * The Engine is about to attach Frida to the NFC service, which freezes it. Until the hook is up
     * (or has failed), the cycle keeps reader mode OFF so the Pixel's default polling, with Apple's
     * "ignore" ECP frame, is what stays on the air (see Engine.INJECT_SETTLE_MS).
     */
    private static volatile boolean injecting;

    static boolean isInjecting() {
        return injecting;
    }
    private static volatile File lastCardFile;

    private NameDropControl() {
    }

    static String getState() {
        return state;
    }

    static String getLastCard() {
        return lastCard;
    }

    /**
     * The root Engine owns reader mode (`ENGINE EMITTER started`, always-on step 1). While true the
     * app must not call enable/disableReaderMode at all: reader mode is one global slot, so our own
     * disable would clear the Engine's burst.
     */
    private static volatile boolean rootEmitting;

    static boolean isRootEmitting() {
        return rootEmitting;
    }

    private static final java.util.concurrent.ExecutorService HOLDS =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * Tell the root emitter to defer re-arms for `ms` (0 = release). Called from the HCE service,
     * so it only enqueues: processCommandApdu must not touch IPC (project notes).
     */
    static void sendHold(long ms) {
        if (!rootEmitting) return;
        HOLDS.execute(() -> {
            synchronized (NameDropControl.class) {
                if (stdin == null) return;
                try {
                    stdin.write(("hold " + ms + "\n").getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                } catch (Exception e) {
                    Log.w(TAG, "hold: " + e);
                }
            }
        });
    }

    /**
     * Our reader completed SNAP with an iPhone (SnapReader RESUMED): tell the engine to connect to that
     * iPhone's own _asquic listener, since in this role the iPhone waits for us. Off the NFC thread.
     */
    static void sendConnect(String peerUuid) {
        if (peerUuid == null) return;
        HOLDS.execute(() -> {
            synchronized (NameDropControl.class) {
                if (stdin == null) return;
                try {
                    stdin.write(("connect " + peerUuid + "\n").getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                } catch (Exception e) {
                    Log.w(TAG, "connect: " + e);
                }
            }
        });
    }

    /** One line to a running engine, off the caller's thread (never blocks the NFC thread). */
    static void sendLine(String line) {
        HOLDS.execute(() -> {
            synchronized (NameDropControl.class) {
                if (stdin == null) return;
                try {
                    stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                } catch (Exception e) {
                    Log.w(TAG, "line '" + line + "': " + e);
                }
            }
        });
    }

    /** Queue a file in the engine for the next bump (OutgoingFiles). */
    static void sendFile(OutgoingFiles.Entry e) {
        Base64.Encoder b = Base64.getEncoder();
        sendLine("sendfile " + b.encodeToString(e.path.getBytes(StandardCharsets.UTF_8)) + " "
                + b.encodeToString(e.name.getBytes(StandardCharsets.UTF_8)) + " "
                + b.encodeToString(e.uti.getBytes(StandardCharsets.UTF_8)));
    }

    /** Tell the engine which listener UUID we just handed out over NFC (SnapIdentity.onNew). */
    static void sendAnnounce(String uuid) {
        HOLDS.execute(() -> {
            synchronized (NameDropControl.class) {
                if (stdin == null) return;
                try {
                    stdin.write(("announce " + uuid + "\n").getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                } catch (Exception e) {
                    Log.w(TAG, "announce: " + e);
                }
            }
        });
    }

    /** The rm-listen NFC hook is live: the card answers during bursts too. */
    static boolean isHooked() {
        return hooked;
    }

    static File getLastCardFile() {
        return lastCardFile;
    }

    /** The user edited their card: tell a running engine to re-read the vCard file. */
    static synchronized void cardChanged() {
        if (stdin == null) return;
        try {
            stdin.write("card\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (Exception e) {
            Log.w(TAG, "card: " + e);
        }
    }

    static synchronized boolean isEngaged() {
        return proc != null;
    }

    static synchronized void engage(Context ctx, Listener l) {
        if (proc != null) return;
        // The card half: the arm that completed every Pixel exchange so far.
        // Until the hook is decided (~1.4 s with Frida), run the hooked cycle with NO default-frame
        // window: an iPhone that hears the Pixel's default 6A01CF0000 first treats us as a tag and
        // keeps that verdict for the whole field (2026-11-29 19:02:40: heard 0.35 s before the hook
        // went live; it spoiled that tap and the next). Unhooked, the card cannot answer while
        // reader mode is up, but nothing could answer in that window anyway.
        hookPending = true;
        loadHookedCycle(ctx);
        EcpEmitter.setCycle(hookedOnMs, hookedOffMs);
        EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
        EcpEmitter.setRotatePayload(true);
        EcpEmitter.setArm(EcpEmitter.Arm.CYCLE);
        NameDropHceService.setAnswerNdef(false);
        TakeConfig.save(ctx);

        String apk = ctx.getApplicationInfo().sourceDir;
        File received = new File(ctx.getFilesDir(), "received");
        Context app = ctx.getApplicationContext();
        received.mkdirs();
        state = "STARTING";
        try {
            proc = new ProcessBuilder("su", "-c",
                    "CLASSPATH=" + apk + " exec app_process /system/bin com.namedrop.card.root.Engine '"
                            + com.namedrop.card.ui.ContactCard.vcfFile(ctx).getAbsolutePath() + "'")
                    .redirectErrorStream(true)
                    .start();
        } catch (Exception e) {
            proc = null;
            post(l, "ERROR", "could not start su: " + e);
            return;
        }
        stdin = proc.getOutputStream();
        // A fresh listener UUID per NFC handshake, announced by the engine only from then on, so no
        // iPhone can resolve us from a stale mDNS cache (SnapIdentity, run 8). The engine announces
        // nothing until the first handshake hands one out.
        SnapIdentity.onNew = NameDropControl::sendAnnounce;
        SnapIdentity.rotate = true;
        // Files queued before Start (or across an engine restart): the new engine starts empty.
        OutgoingFiles.pushAll();
        Process p = proc;
        Probe.line("NAMEDROP engage: card armed (CYCLE 500/2000, answer_ndef=false), engine starting");
        Thread reader = new Thread(() -> {
            boolean sawEngine = false;
            StringBuilder other = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String ln;
                while ((ln = in.readLine()) != null) {
                    if (!ln.startsWith("ENGINE ")) {
                        Log.d(TAG, ln);
                        DiskLog.append("engine: " + ln);
                        if (!sawEngine && other.length() < 400) other.append(ln).append(' ');
                        continue;
                    }
                    sawEngine = true;
                    String rest = ln.substring(7);
                    int sp = rest.indexOf(' ');
                    String tag = sp < 0 ? rest : rest.substring(0, sp);
                    String detail = sp < 0 ? "" : rest.substring(sp + 1);
                    if (tag.equals("RECEIVED")) {
                        detail = saveCard(received, detail);
                    } else if (tag.equals("FILE")) {
                        try {
                            detail = importFile(app, detail);
                        } catch (Exception e) {
                            tag = "FILE_ERROR";
                            detail = e.toString();
                        }
                    }
                    post(l, tag, detail);
                }
            } catch (Exception e) {
                Log.w(TAG, "engine stdout: " + e);
            }
            int code = -1;
            try {
                code = p.waitFor();
            } catch (InterruptedException ignored) {
            }
            synchronized (NameDropControl.class) {
                if (proc == p) {
                    proc = null;
                    stdin = null;
                    SnapIdentity.reset();
                    // The engine is gone (crash, su denied, killed): don't leave the card emitting
                    // for a link nobody holds. MainActivity's tick applies the change.
                    EcpEmitter.setArm(EcpEmitter.Arm.OFF);
                }
            }
            if (!sawEngine) {
                post(l, "SU_DENIED", "su exited " + code + " before the engine ran: " + other.toString().trim()
                        + "  -> grant namedrop-card in Magisk > Superuser");
            } else {
                post(l, "EXITED", "code " + code);
            }
        }, "engine-reader");
        reader.setDaemon(true);
        reader.start();
    }

    static synchronized void disengage(Context ctx) {
        EcpEmitter.setArm(EcpEmitter.Arm.OFF);
        SnapIdentity.reset();
        TakeConfig.save(ctx);
        if (proc == null) return;
        state = "STOPPING";
        try {
            stdin.write("stop\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            stdin.close();
        } catch (Exception e) {
            Log.w(TAG, "stop: " + e);
        }
        Process p = proc;
        // If the engine has not exited in 5 s, tear down su; the engine's stdin EOF / shutdown hook
        // still removes the routing rule and drops the link.
        MAIN.postDelayed(() -> {
            if (p.isAlive()) p.destroy();
        }, 5000);
        Probe.line("NAMEDROP disengage: card OFF, engine stopping");
    }

    /**
     * FILE <b64 name> <b64 root path> <size>: copy a file the engine received over AirDrop out of its
     * root-only folder (su cat) into the public Download/AirDrop via MediaStore, so the Files app and
     * any viewer can open it. Needs no storage permission (an app may add to Downloads). Returns
     * "uri\tmime\tname\tbytes" for the UI.
     */
    private static String importFile(Context ctx, String detail) throws Exception {
        String[] f = detail.split(" ");
        Base64.Decoder d = Base64.getDecoder();
        String name = new String(d.decode(f[0]), StandardCharsets.UTF_8);
        String path = new String(d.decode(f[1]), StandardCharsets.UTF_8);
        String safe = new File(name).getName().replaceAll("[\\x00-\\x1f/\\\\]", "_").trim();
        if (safe.isEmpty() || safe.startsWith(".")) safe = "airdrop-" + System.currentTimeMillis() / 1000 + safe;
        int dot = safe.lastIndexOf('.');
        String mime = dot < 0 ? null : android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(safe.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
        if (mime == null) mime = "application/octet-stream";

        android.content.ContentResolver cr = ctx.getContentResolver();
        android.content.ContentValues v = new android.content.ContentValues();
        v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, safe);
        v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_DOWNLOADS + "/AirDrop");
        v.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        android.net.Uri uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IllegalStateException("MediaStore refused " + safe);
        long n;
        try {
            Process p = new ProcessBuilder("su", "-c", "cat '" + path.replace("'", "'\\''") + "'").start();
            try (java.io.InputStream in = p.getInputStream(); OutputStream o = cr.openOutputStream(uri)) {
                n = in.transferTo(o);
            }
            int code = p.waitFor();
            if (code != 0) throw new IllegalStateException("su cat exited " + code + " for " + path);
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        }
        v.clear();
        v.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, v, null, null);
        Log.i(TAG, "AirDrop file " + safe + " (" + n + " B, " + mime + ") -> Download/AirDrop " + uri);
        return uri + "\t" + mime + "\t" + safe + "\t" + n;
    }

    /** RECEIVED <b64 name> <b64 vcf> -> save the vCard, return a human detail line. */
    private static String saveCard(File dir, String detail) {
        try {
            String[] f = detail.split(" ");
            String name = new String(Base64.getDecoder().decode(f[0]), StandardCharsets.UTF_8);
            byte[] vcf = Base64.getDecoder().decode(f[1]);
            String safe = name.replaceAll("[^A-Za-z0-9 ._-]", "_").trim();
            File out = new File(dir, System.currentTimeMillis() / 1000 + "-" + (safe.isEmpty() ? "card" : safe) + ".vcf");
            try (FileOutputStream o = new FileOutputStream(out)) {
                o.write(vcf);
            }
            lastCard = name;
            lastCardFile = out;
            return name + " (" + vcf.length + " B) -> " + out.getAbsolutePath();
        } catch (Exception e) {
            return "undecodable card: " + e;
        }
    }

    private static void endHookPending() {
        if (!hookPending) return;
        hookPending = false;
        if (!hooked) EcpEmitter.setCycle(500, 2000);
    }

    private static void post(Listener l, String tag, String detail) {
        switch (tag) {
            case "READY": state = "READY"; break;
            case "PEER": state = "CONNECTED"; lastPeerMs = System.currentTimeMillis(); break;
            case "SEND":
                // Reader-role bumps: we are the QUIC client. A /Hello answered = connected.
                if (detail.startsWith("/Hello -> 200")) { state = "CONNECTED"; lastPeerMs = System.currentTimeMillis(); }
                break;
            case "RECEIVED": state = "RECEIVED"; break;
            case "SENT": state = "SENT"; OutgoingFiles.onSent(detail); break;
            case "SEND_FAILED": OutgoingFiles.onFailed(detail); break;
            case "LINK_DOWN": state = "LINK_DOWN"; break;
            // The Engine re-raises a dropped link by itself (2026-12-06): back to Ready.
            case "LINK_UP": if ("LINK_DOWN".equals(state)) state = "READY"; break;
            case "ERROR": case "SU_DENIED": state = "ERROR"; injecting = false; endHookPending(); break;
            case "STOPPED": case "EXITED": state = "OFF"; hooked = false; injecting = false; rootEmitting = false; endHookPending(); break;
            case "EMITTER":
                if (detail.startsWith("started")) {
                    rootEmitting = true;
                    // Hand reader mode over: clear the app's own burst, once, before going hands-off.
                    MAIN.post(EcpEmitter::releaseToRoot);
                } else if (detail.startsWith("stopped")) {
                    rootEmitting = false;
                }
                break;
            case "EMITTER_ERROR": rootEmitting = false; break;
            case "HOOK":
                if (detail.startsWith("preparing to inject")) injecting = true;
                else if (!detail.startsWith("injecting") && !detail.startsWith("activation guard")) injecting = false;
                if (detail.startsWith("active")) {
                    // Hooked, the card stays selectable while emitting, so the OFF window no
                    // longer buys card time; shorten it for more bursts per minute.
                    // Not TakeConfig.save()d: a relaunch must come back on the unhooked timing.
                    hooked = true;
                    hookPending = false;
                    hookKnowsGap = true;   // the Frida hook handles the listen-only gap marker
                    EcpEmitter.setCycle(hookedOnMs, hookedOffMs);
                    EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
                } else if (detail.startsWith("failed") || detail.startsWith("unavailable")) {
                    // No hook this run: back to the unhooked toggle, whose OFF phase is the card.
                    endHookPending();
                }
                break;
            case "HOOK_STUCK":
                injecting = false;
                // A leftover Frida agent: this inject cannot succeed, so stop waiting for it now
                // rather than at the 15 s timeout. The Engine's "HOOK failed" follows.
                endHookPending();
                break;
            case "HOOK_LOST":
            case "HOOK_BYPASSED":
                // BYPASSED: the hook is loaded but the NFC service no longer goes through it, so the
                // gap marker was aired (Apple Wallet on the iPhone). Same as lost: unhooked cycle,
                // whose OFF step airs the Pixel's own "ignore" frame and leaves the card listening.
                hooked = false;
                hookKnowsGap = false;
                EcpEmitter.setCycle(500, 2000);
                EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
                break;
            default: break;
        }
        Probe.line("NAMEDROP " + tag + (detail.isEmpty() ? "" : " " + detail));
        MAIN.post(() -> l.onEngineEvent(tag, detail));
    }
}
