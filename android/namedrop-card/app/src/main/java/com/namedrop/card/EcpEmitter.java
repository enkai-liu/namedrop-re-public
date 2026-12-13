package com.namedrop.card;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Bundle;

/**
 * Emits an ECP polling frame from the Pixel through the reader-mode polling-loop annotation.
 *
 * The annotation flag (`reader_mode_annotations_api`) is an SDK stub with no runtime check, so an
 * ordinary app can set it. NfcService logs the call ("setReaderMode: ... annotation: ..."), so
 * logcat shows whether the annotation was accepted; only a sniffer shows whether it reached the air.
 */
public final class EcpEmitter {

    /**
     * A literal, because the NfcAdapter constant is @FlaggedApi and won't compile against the public
     * SDK. The client forwards the Bundle to NfcService unread.
     */
    public static final String EXTRA_ANNOTATION =
            "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION";

    /** The vendor annotation slot. Setting it suppresses the main frame (see carriesBothFrames). */
    public static final String EXTRA_ANNOTATION_VENDOR =
            "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION_VENDOR_EXTENSION";

    // Public NfcAdapter reader flags, inlined for the same reason as above.
    private static final int FLAG_READER_NFC_A = 0x1;
    private static final int FLAG_READER_NFC_V = 0x8;
    private static final int FLAG_READER_SKIP_NDEF_CHECK = 0x80;
    private static final int FLAG_READER_NO_PLATFORM_SOUNDS = 0x100;

    /** Bare 0x1000 keeps HCE host routing on, but polling stays off (see Arm.COEXIST). */
    private static final int FLAG_POLLING_DISABLE = 0x1000;

    /**
     * Our NameDrop ECP frame (TCI 010001), 14 bytes. The NFCC appends CRC_A itself, so never pass the
     * 16-byte form: it would air an 18-byte frame with a CRC over the old CRC.
     */
    public static final String FRAME_NAMEDROP = "6a02890500010001c0ffeebeef69";
    /** For reference only; never feed this to the annotation. */
    public static final String FRAME_WITH_CRC = "6a02890500010001c0ffeebeef696e5c";
    /** The AirDrop ECP frame (TCI 010000). The all-zero payload is real: the iPhone sends exactly this. */
    public static final String FRAME_AIRDROP = "6a02890500010000000000000000";

    public static final String FRAME_NO_CRC = FRAME_NAMEDROP;

    public enum Arm {
        /** Reader mode off entirely. HCE host routing returns. */
        OFF,
        /** NameDrop frame only, held. */
        UNPRIV,
        /** Tech mask zero: refused unless the app is privileged. */
        PRIV,
        /** Main + vendor slot in one call. Doesn't work (see carriesBothFrames); kept for reproducibility. */
        BOTH,
        /**
         * Burst, then silence. A held field stops the iPhone from raising its own, so we emit for
         * cycleOnMs, then drop reader mode (HCE routing returns) for cycleOffMs.
         */
        CYCLE,
        /**
         * Bare flags 0x1000 with WRITE_SECURE_SETTINGS granted over adb. The gate opens but polling stays
         * disabled, so nothing is emitted. Kept so the negative result is reproducible.
         */
        COEXIST
    }

    private static volatile Arm arm = Arm.OFF;
    private static volatile String frameHex = FRAME_NAMEDROP;
    private static volatile String frameAirdropHex = FRAME_AIRDROP;

    /** ON must cover at least one emission (~207 ms cadence). OFF is the window for the iPhone to poll us. */
    private static volatile int cycleOnMs = 300;
    private static volatile int cycleOffMs = 300;
    private static volatile long cycleApplies = 0;

    public static long getCycleApplies() {
        return cycleApplies;
    }

    private EcpEmitter() {
    }

    public static Arm getArm() {
        return arm;
    }

    public static String getFrameHex() {
        return frameHex;
    }

    public static void setArm(Arm a) {
        arm = a;
        Probe.line("EMIT arm -> " + a);
    }

    /** Rejects frames the annotation can't carry (1-16 bytes), which the NFCC would drop silently. */
    public static boolean setFrameHex(String hex) {
        String clean = hex == null ? "" : hex.trim().replace(" ", "").toLowerCase();
        if (clean.length() < 2 || clean.length() % 2 != 0 || clean.length() > 32
                || !clean.matches("[0-9a-f]+")) {
            Probe.line("EMIT frame REJECTED (need 1-16 bytes of hex): " + hex);
            return false;
        }
        frameHex = clean;
        Probe.line("EMIT frame -> " + clean + "  (" + clean.length() / 2 + " bytes)");
        return true;
    }

    private static byte[] hexToBytes(String h) {
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] frameBytes() {
        return hexToBytes(frameHex);
    }

    /** The OFF half of CYCLE: drop reader mode so HCE routing returns. The arm stays CYCLE. */
    private static volatile ReaderSlot lastSlot;
    private static boolean rootNoted = false;

    /** The root Engine took over reader mode: drop ours once and stay out of its way. */
    static void releaseToRoot() {
        ReaderSlot sl = lastSlot;
        if (sl != null) {
            try {
                sl.disable();
            } catch (Exception ignored) {
                // not resumed: we hold no reader mode then anyway
            }
        }
        Probe.line("EMIT handed to the root Engine: the app no longer sets reader mode");
    }

    /** True (and logs once) when the root Engine owns reader mode, so the app must not touch it. */
    private static boolean rootOwns() {
        if (!NameDropControl.isRootEmitting()) {
            rootNoted = false;
            return false;
        }
        if (!rootNoted) {
            rootNoted = true;
            Probe.line("EMIT app cycle idle -- the root Engine is emitting");
        }
        return true;
    }

    /**
     * OFF step as a listen-only gap. Keeping our field up blocks the iPhone from polling, and reader
     * flags 0x1000 would force polling off for every later reader mode. So we send a normal tech-A
     * reader mode carrying GAP_ANNOTATION, which the hook (xposed/NfcCoexistModule) turns into
     * "no polling, HCE on". Unhooked, the marker would be aired, so we re-arm our frame instead.
     */
    static volatile boolean listenGapWhenHooked = true;
    static final String GAP_ANNOTATION_HEX = "4e4447415000";  // "NDGAP\0"; must match the hook
    private static int listenGapNoted = -1;

    /** Returns false when the gap can't be used, so the caller re-arms instead. */
    public static boolean cycleListenGap(ReaderSlot slot) {
        boolean ok = listenGapWhenHooked && NameDropControl.isHooked() && NameDropControl.hookKnowsGap();
        int st = ok ? 1 : 0;
        if (st != listenGapNoted) {
            listenGapNoted = st;
            Probe.line(ok ? "EMIT cycle: OFF step is a LISTEN-ONLY gap (hook: polling off, card on, no frame)"
                          : "EMIT cycle: OFF step re-arms our frame (no gap-capable hook yet)");
        }
        if (!ok || rootOwns() || slot == null) return false;
        lastSlot = slot;
        flipAltTech();  // differ from the ON step, or NfcService skips it as unchanged
        Bundle extras = new Bundle();
        extras.putByteArray(EXTRA_ANNOTATION, hexToBytes(GAP_ANNOTATION_HEX));
        try {
            slot.enable(flagsFor(Arm.CYCLE), extras);
            return true;
        } catch (Exception e) {
            Probe.line("EMIT cycle listen gap THREW: " + e);
            return false;
        }
    }

    public static void cycleOff(ReaderSlot slot) {
        if (rootOwns()) return;
        if (slot == null) {
            return;
        }
        try {
            slot.disable();
        } catch (Exception e) {
            Probe.line("EMIT cycle-off FAILED: " + e);
        }
    }

    public static int getCycleOnMs() {
        return cycleOnMs;
    }

    public static int getCycleOffMs() {
        return cycleOffMs;
    }

    public static void setCycle(int onMs, int offMs) {
        if (onMs > 0) {
            cycleOnMs = onMs;
        }
        if (offMs > 0) {
            cycleOffMs = offMs;
        }
        Probe.line("EMIT cycle -> on=" + cycleOnMs + "ms off=" + cycleOffMs + "ms");
    }

    /**
     * Setting the vendor slot makes the NFCC drop our frame and air the default ECP1 instead, so only one
     * frame can be emitted at a time. CYCLE alternates the main slot; BOTH is kept only as a negative.
     */
    private static boolean carriesBothFrames(Arm a) {
        return a == Arm.BOTH;
    }

    /** CYCLE alternates the single usable slot: NameDrop on one burst, AirDrop on the next. */
    private static volatile boolean cycleSendAirdrop = false;

    /**
     * Rotate the NameDrop payload every burst: iOS won't react twice to the same frame until a timeout.
     * The first two bytes stay as the prefix (`c0ff`), which no Apple device emits, so sniffs can tell
     * our frames apart.
     */
    private static volatile boolean rotatePayload = true;
    private static final java.util.Random RNG = new java.util.Random();
    private static final String PAYLOAD_SENTINEL_PREFIX = "c0ff";
    private static final String NAMEDROP_HEADER = "6a02890500010001";

    /**
     * The 6 payload bytes decide the iPhone's role. rapportd compares them with its own random as an
     * unsigned number: ours higher -> the iPhone becomes the reader; ours lower -> it stays a card.
     *
     *   `c0ff` NameDrop (default; either role happens)
     *   `00ff` a file is queued to send: the iPhone waits as a card for our reader
     *
     * Set by OutgoingFiles.apply.
     */
    private static volatile String payloadPrefix = PAYLOAD_SENTINEL_PREFIX;

    public static void setPayloadPrefix(String prefix) {
        if (prefix.equals(payloadPrefix)) return;
        payloadPrefix = prefix;
        Probe.line("EMIT payload prefix -> " + prefix + ("00ff".equals(prefix)
                ? " (sending: the iPhone should wait as a card, our reader runs SNAP)" : " (NameDrop default)"));
    }

    public static void setRotatePayload(boolean on) {
        rotatePayload = on;
        Probe.line("EMIT rotatePayload -> " + on
                + (on ? "  (defeats the iOS same-frame debounce)" : "  (FIXED payload - expect one glow only)"));
    }

    public static boolean isRotatePayload() {
        return rotatePayload;
    }

    /** A fresh NameDrop frame: header + role prefix + 4 random bytes. */
    private static String nextNamedropHex() {
        if (!rotatePayload) {
            return frameHex;
        }
        StringBuilder sb = new StringBuilder(NAMEDROP_HEADER).append(payloadPrefix);
        for (int i = 0; i < 4; i++) {
            sb.append(String.format("%02x", RNG.nextInt(256)));
        }
        return sb.toString();
    }

    /**
     * NameDrop bursts per AirDrop burst in CYCLE; 1 = strict alternation. The iPhone mostly answers
     * during NameDrop bursts, so the hooked cycle weights them more.
     */
    private static volatile int namedropPerAirdrop = 1;
    private static int namedropRun = 0;

    /** No AirDrop bursts at all (the NameDrop engage). */
    public static final int NAMEDROP_ONLY = Integer.MAX_VALUE;

    public static void setNamedropPerAirdrop(int n) {
        namedropPerAirdrop = Math.max(1, n);
        // Restart the pattern so a leftover AirDrop phase can't slip into a NameDrop-only run.
        cycleSendAirdrop = false;
        namedropRun = 0;
        Probe.line("EMIT namedropPerAirdrop -> "
                + (namedropPerAirdrop == NAMEDROP_ONLY ? "NameDrop frames ONLY" : String.valueOf(namedropPerAirdrop)));
    }

    public static int getNamedropPerAirdrop() {
        return namedropPerAirdrop;
    }

    /**
     * Hooked cycle with no default-frame window. The Pixel's default frame `6A01CF0000` never starts the
     * iPhone's NameDrop session, so the OFF step re-arms instead of dropping reader mode. NfcService
     * ignores annotation changes when comparing configs, so each re-arm flips NFC-V in the tech mask
     * to force a real reconfiguration.
     */
    static volatile boolean noDefaultFrameWhenHooked = true;
    private static volatile boolean altTech = false;
    private static boolean noDefaultNoted = false;

    /** True when the CYCLE OFF step should re-arm rather than call disableReaderMode. */
    public static boolean cycleSkipsDefaultFrame() {
        // Also while the hook is still coming up after Start.
        boolean on = noDefaultFrameWhenHooked && (NameDropControl.isHooked() || NameDropControl.isHookPending());
        if (on != noDefaultNoted) {
            noDefaultNoted = on;
            Probe.line(on ? "EMIT cycle: NO default-frame window (" + (NameDropControl.isHooked() ? "hooked" : "hook pending")
                          + ") - OFF step re-arms, tech mask A <-> A+V"
                          : "EMIT cycle: OFF step drops reader mode again (unhooked)");
        }
        if (!on) altTech = false;
        return on;
    }

    /** Toggle the alternate tech mask so the next apply() is a real reconfiguration. */
    public static void flipAltTech() {
        altTech = !altTech;
    }

    public static void cycleFlipFrame() {
        if (cycleSendAirdrop) {
            cycleSendAirdrop = false;
            namedropRun = 0;
        } else if (++namedropRun >= namedropPerAirdrop) {
            cycleSendAirdrop = true;
        }
    }

    public static boolean cycleIsAirdropPhase() {
        return cycleSendAirdrop;
    }

    private static int flagsFor(Arm a) {
        // Without these the platform reads every tag it finds and chirps. Neither touches the tech mask.
        int common = FLAG_READER_SKIP_NDEF_CHECK | FLAG_READER_NO_PLATFORM_SOUNDS;
        switch (a) {
            case CYCLE:
                return FLAG_READER_NFC_A | (altTech ? FLAG_READER_NFC_V : 0)
                        | FLAG_POLLING_DISABLE | common;
            case UNPRIV:
            case BOTH:
                return FLAG_READER_NFC_A | FLAG_POLLING_DISABLE | common;
            case COEXIST:
                // Exactly 4096: see Arm.COEXIST.
                return FLAG_POLLING_DISABLE;
            case PRIV:
                // Bare, so a refusal can only come from the tech-mask branch.
                return FLAG_POLLING_DISABLE;
            default:
                return 0;
        }
    }

    /** Apply the current arm. Called on every resume, since reader mode is dropped when we leave the foreground. */
    public static void apply(ReaderSlot slot, String why) {
        if (slot != null) lastSlot = slot;
        if (rootOwns()) return;
        if (slot == null) {
            Probe.line("EMIT apply SKIPPED - no NfcAdapter  [" + why + "]");
            return;
        }
        if (arm == Arm.OFF) {
            try {
                slot.disable();
                Probe.line("EMIT disableReaderMode (" + slot.name() + ")  [" + why + "]");
            } catch (Exception e) {
                Probe.line("EMIT disableReaderMode FAILED: " + e + "  [" + why + "]");
            }
            return;
        }

        // CYCLE alternates the one usable slot (see carriesBothFrames): NameDrop, then AirDrop.
        String hex;
        if (arm == Arm.CYCLE || arm == Arm.COEXIST) {
            hex = cycleSendAirdrop ? frameAirdropHex : nextNamedropHex();
        } else {
            hex = frameHex;
        }
        byte[] frame = hexToBytes(hex);
        int flags = flagsFor(arm);
        Bundle extras = new Bundle();
        extras.putByteArray(EXTRA_ANNOTATION, frame);
        String second = "";
        if (carriesBothFrames(arm)) {
            extras.putByteArray(EXTRA_ANNOTATION_VENDOR, hexToBytes(frameAirdropHex));
            second = " +vendor=" + frameAirdropHex + "  << KNOWN TO SUPPRESS THE MAIN SLOT";
        }

        // enableReaderMode doesn't report server-side refusals; check logcat's NfcService lines.
        // CYCLE re-applies about once a second, so log only every tenth pass.
        boolean quiet = why.startsWith("cycle") && (++cycleApplies % 10 != 1);
        try {
            slot.enable(flags, extras);
            if (quiet) {
                return;
            }
            Probe.line("EMIT enableReaderMode arm=" + arm
                    + " flags=0x" + Integer.toHexString(flags)
                    + " (" + flags + ")"
                    + " annotation=" + hex + second
                    + " len=" + frame.length
                    + "  [" + why + ", " + slot.name() + "]"
                    + "   << returned without throwing; score from NfcService logcat, not this");
        } catch (Exception e) {
            Probe.line("EMIT enableReaderMode arm=" + arm + " THREW: " + e + "  [" + why + "]");
        }
    }

    /** Required by enableReaderMode. Logging a discovered tag confirms polling is really running. */
    static final NfcAdapter.ReaderCallback TAG_CALLBACK = new NfcAdapter.ReaderCallback() {
        @Override
        public void onTagDiscovered(Tag tag) {
            StringBuilder sb = new StringBuilder("EMIT tag discovered id=");
            sb.append(Probe.hex(tag.getId()));
            sb.append(" tech=");
            for (String t : tag.getTechList()) {
                sb.append(t.substring(t.lastIndexOf('.') + 1)).append(' ');
            }
            sb.append("  << poll loop is LIVE");
            Probe.line(sb.toString());
            probeTagAsCard(tag);
        }
    };

    /**
     * When our reader catches an iPhone acting as a card (it does after an exchange), run SNAP at it as
     * the reader (SnapReader). Activation 1 ends in a 6A88 redirect; we then let the link drop so the
     * next poll finds the iPhone again for activation 2.
     */
    static volatile boolean READER_SNAP = true;

    private static void probeTagAsCard(Tag tag) {
        android.nfc.tech.NfcA a = android.nfc.tech.NfcA.get(tag);
        android.nfc.tech.IsoDep d = android.nfc.tech.IsoDep.get(tag);
        StringBuilder id = new StringBuilder("TAGPROBE id=").append(Probe.hex(tag.getId()));
        if (a != null) {
            id.append(" atqa=").append(Probe.hex(a.getAtqa()))
              .append(" sak=").append(Integer.toHexString(a.getSak()));
        }
        if (d == null) {
            Probe.line(id.append(" not IsoDep, skipped").toString());
            return;
        }
        Probe.line(id.toString());
        if (!READER_SNAP) return;
        NameDropHceService.holdForReader(1500);
        long t0 = System.nanoTime();
        SnapReader.Result res = null;
        try {
            // The iPhone may delay its resume answer by ~0.7 s.
            d.setTimeout(1500);
            d.connect();
            res = SnapReader.run(d::transceive, System.currentTimeMillis());
        } catch (Exception e) {
            Probe.line("READER connect THREW: " + e);
        } finally {
            try { d.close(); } catch (Exception ignored) { }
        }
        boolean redirected = res != null && res.outcome == SnapReader.Outcome.REDIRECTED;
        if (redirected) {
            // The iPhone keeps card emulation up for only ~1 s after its 6A88, so drop the link now: ignore()
            // disconnects and restarts polling. Hold cycle re-arms off so they can't tear activation 2 down.
            NameDropHceService.holdForReader(SnapReader.RESUME_WINDOW_MS);
            NameDropHceService.noteRedirect();
            boolean ok = false;
            try {
                ReaderSlot sl = lastSlot;
                NfcAdapter n = sl == null ? null : sl.adapter();
                ok = n != null && n.ignore(tag, 50, null, null);
            } catch (Exception e) {
                Probe.line("READER ignore() THREW: " + e);
            }
            Probe.line("READER dropped the link for activation 2: ignore() -> " + ok);
        } else {
            NameDropHceService.holdForReader(0);
        }
        if (res != null) {
            for (String s : res.log) Probe.line(s);
            Probe.line("READER outcome " + res.outcome + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            if (res.outcome == SnapReader.Outcome.RESUMED) {
                NameDropHceService.noteHandshake();
                // The iPhone (card) now listens and announces itself on mosey0; the engine connects to it.
                NameDropControl.sendConnect(SnapReader.getPeerUuid());
            }
        }
    }
}
