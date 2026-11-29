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
    // Hooked: short gap (it only re-arms the burst; the card answers during bursts).
    static final int HOOKED_ON_MS = 500, HOOKED_OFF_MS = 150;
    // Frames: 3 NameDrop bursts per AirDrop burst. NameDrop-ONLY was tried and is WORSE (2026-11-20,
    // same night, hooked 500/150): first boop per NameDrop-burst activation 6/9 under 3:1 vs 2/14
    // NameDrop-only. The boop comes in NameDrop bursts, but only while AirDrop frames are also on the
    // air -- a real iPhone sends both. Never drop the AirDrop frame. Ratio sweeps over adb:
    // emit_cycle --ei nd_per_ad N (EcpEmitter.NAMEDROP_ONLY = none).
    static final int ND_PER_AD = 3;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Process proc;
    private static OutputStream stdin;
    private static volatile String state = "OFF";
    private static volatile String lastCard;
    private static volatile boolean hooked;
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
        EcpEmitter.setCycle(500, 2000);
        EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
        EcpEmitter.setRotatePayload(true);
        EcpEmitter.setArm(EcpEmitter.Arm.CYCLE);
        NameDropHceService.setAnswerNdef(false);
        TakeConfig.save(ctx);

        String apk = ctx.getApplicationInfo().sourceDir;
        File received = new File(ctx.getFilesDir(), "received");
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

    private static void post(Listener l, String tag, String detail) {
        switch (tag) {
            case "READY": state = "READY"; break;
            case "PEER": state = "CONNECTED"; lastPeerMs = System.currentTimeMillis(); break;
            case "SEND":
                // Reader-role bumps: we are the QUIC client. A /Hello answered = connected.
                if (detail.startsWith("/Hello -> 200")) { state = "CONNECTED"; lastPeerMs = System.currentTimeMillis(); }
                break;
            case "RECEIVED": state = "RECEIVED"; break;
            case "LINK_DOWN": state = "LINK_DOWN"; break;
            case "ERROR": case "SU_DENIED": state = "ERROR"; break;
            case "STOPPED": case "EXITED": state = "OFF"; hooked = false; rootEmitting = false; break;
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
                if (detail.startsWith("active")) {
                    // Hooked, the card stays selectable while emitting, so the OFF window no
                    // longer buys card time; shorten it for more bursts per minute.
                    // Not TakeConfig.save()d: a relaunch must come back on the unhooked timing.
                    hooked = true;
                    EcpEmitter.setCycle(HOOKED_ON_MS, HOOKED_OFF_MS);
                    EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
                }
                break;
            case "HOOK_LOST":
                hooked = false;
                EcpEmitter.setCycle(500, 2000);
                EcpEmitter.setNamedropPerAirdrop(ND_PER_AD);
                break;
            default: break;
        }
        Probe.line("NAMEDROP " + tag + (detail.isEmpty() ? "" : " " + detail));
        MAIN.post(() -> l.onEngineEvent(tag, detail));
    }
}
