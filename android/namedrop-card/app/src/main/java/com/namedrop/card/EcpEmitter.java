package com.namedrop.card;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Bundle;

/**
 * Emit an ECP frame from the Pixel via the reader-mode polling-loop annotation.
 *
 * This is the live test of the 2026-08-14 desk finding
 * (evidence take pixel-annotation-flag-not-a-runtime-gate-20260814): that
 * `reader_mode_annotations_api` has ZERO runtime consumers and is therefore a
 * @FlaggedApi SDK-stub flag rather than an enforcement point, and that the only
 * real gate is a privilege check which binds ONE of the two usable flag
 * configurations. If that reading is right, an ordinary unprivileged app on an
 * unrooted phone can already put our ECP frame on the air - which would delete
 * the single largest cost item on the Pixel critical path.
 *
 * <h2>Why two arms, and why both must run</h2>
 *
 * A single arm cannot distinguish "the annotation mechanism is closed to us"
 * from "we picked the wrong flags". The two arms have OPPOSITE predictions, so
 * the pair is self-validating in the way this project's methodology asks for:
 *
 * <pre>
 *   arm U (UNPRIV):  flags = FLAG_READER_NFC_A | POLLING_DISABLE
 *                    tech mask != 0  ->  the privilege branch is NOT taken
 *                    predicted: ACCEPTED, frame on the air, HCE host routing OFF
 *
 *   arm P (PRIV):    flags = POLLING_DISABLE alone
 *                    tech mask == 0  ->  privilege branch TAKEN
 *                    predicted: REJECTED for an ordinary app, with
 *                    "setReaderMode: called with invalid flag parameter."
 * </pre>
 *
 * U accepted + P rejected  => the model is exactly right; emit is ours unrooted,
 *                             and only emit+HCE-in-one-call needs privilege.
 * both rejected            => something gates the annotation that we have not
 *                             found; the flag reading survives but the route does not.
 * both accepted            => we are privileged somehow, or the tech-mask
 *                             derivation is wrong. Check the uid in the log line.
 *
 * <h2>Two independent gates, one of them free</h2>
 *
 * The API half is scoreable with NO RF hardware at all, because NfcService logs
 * what it received before doing anything with it:
 *
 * <pre>
 *   Log.d("NfcService", "setReaderMode: uid=" + uid + ", packageName: " + pkg
 *                     + ", flags: " + flags + ", annotation: " + hex);
 * </pre>
 *
 * So "did our annotation reach the server intact" is answered by logcat, and is
 * a different question from "did the NFCC put it on the air", which needs the
 * PM3 sniffing. Scoring them separately is the point: an on-air null with the
 * log line present is a native-layer result, while an on-air null with no log
 * line is just a rejected call.
 *
 * <h2>The CRC unknown</h2>
 *
 * We do not know whether the NFCC appends CRC_A to an annotation frame. The
 * Proxmark3's `--pla`, the closest analogue we have measured, DOES append it -
 * feed it our 16-byte frame and you get an 18-byte frame carrying a CRC over the
 * old CRC, which looks entirely plausible in a log. So the default here is the
 * 14-byte CRC-less form, and the 16-byte form is one broadcast away. Whichever
 * one appears correctly on the sniffer settles it; a malformed frame on the air
 * is a RESULT, not a failure.
 */
public final class EcpEmitter {

    /**
     * The Bundle key. Deliberately a literal rather than
     * NfcAdapter.EXTRA_READER_TECH_A_POLLING_LOOP_ANNOTATION: that symbol is
     * hidden behind the @FlaggedApi stub flag so it will not compile against a
     * public SDK, and the desk RE showed the client never inspects the Bundle -
     * it forwards it to the binder untouched. So the string is all we need, and
     * using it keeps this buildable with a stock SDK and no root.
     */
    public static final String EXTRA_ANNOTATION =
            "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION";

    /**
     * The second annotation slot. NfcService reads this into ReaderModeParams.extra_annotation
     * and computeDiscoveryParameters passes it to setExtraAnnotation(), independently of the
     * main one -- so the Java layer carries exactly TWO byte arrays, not the NCI table's four.
     *
     * ⚠️ ITS SEMANTICS ARE UNKNOWN. "Vendor extension" in NCI usually means a vendor-specific
     * TLV rather than a second polling frame, so putting the AirDrop frame here is a HYPOTHESIS.
     * It is cheap to falsify without an iPhone: run the PM3 sniff on arm BOTH and count how many
     * distinct frames reach the air. One frame => this slot is not a second frame and CYCLE is
     * the route. Do not take an iPhone null as evidence about the annotation until that is settled.
     */
    public static final String EXTRA_ANNOTATION_VENDOR =
            "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION_VENDOR_EXTENSION";

    // Public NfcAdapter reader flags, inlined for the same reason as above.
    private static final int FLAG_READER_NFC_A = 0x1;
    private static final int FLAG_READER_NFC_V = 0x8;
    private static final int FLAG_READER_SKIP_NDEF_CHECK = 0x80;
    private static final int FLAG_READER_NO_PLATFORM_SOUNDS = 0x100;

    /**
     * 0x1000 - the value NfcService special-cases.
     *
     * Named from behaviour, not from a header: computeDiscoveryParameters turns
     * host routing back ON for `flags == 4096`, and setReaderMode gates
     * `flags != 0 && techMask == 0` on mPollingDisableAllowed. Both are exactly
     * what a "keep listening, stop polling" flag would do. Treat the NAME as a
     * hypothesis; the VALUE is read straight out of the decompiled server.
     */
    private static final int FLAG_POLLING_DISABLE = 0x1000;

    /**
     * Our NameDrop ECP frame (TCI 010001), 14 bytes, NO CRC_A.
     *
     * ✅ MEASURED 2026-08-15: the NFCC appends CRC_A itself. We transmit these 14 bytes and the air
     * carries 16 ending 6E 5C. Same convention as the Proxmark3's --pla. Passing the 16-byte form
     * would put an 18-byte frame with a CRC computed over the old CRC on the air -- a wrong frame
     * that looks entirely plausible in a log. So: always the CRC-LESS form here.
     */
    public static final String FRAME_NAMEDROP = "6a02890500010001c0ffeebeef69";
    /** Kept only to document the trap above; do NOT feed this to the annotation. */
    public static final String FRAME_WITH_CRC = "6a02890500010001c0ffeebeef696e5c";
    /**
     * The AirDrop ECP frame (TCI 010000), 14 bytes, no CRC. ALL ZEROS in the payload -- and that is
     * real, not a placeholder: it is byte-identical (incl. CRC 9525) in both PM3 ground-truth takes,
     * so the frame immediately preceding the Apple-AID select carries NO device identity.
     */
    public static final String FRAME_AIRDROP = "6a02890500010000000000000000";

    /** Back-compat alias for the gate-1/gate-2 takes, which named it this. */
    public static final String FRAME_NO_CRC = FRAME_NAMEDROP;

    public enum Arm {
        /** Reader mode off entirely. HCE host routing returns. */
        OFF,
        /** NameDrop frame only, held. Tech mask non-zero, so no privilege branch. */
        UNPRIV,
        /** Tech mask zero. Predicted to be REJECTED unless we are privileged. */
        PRIV,
        /** Both frames in one call: NameDrop in the main slot, AirDrop in the vendor slot. Held. */
        BOTH,
        /**
         * Both frames, but BURST then SILENT -- the arm an iPhone test actually needs.
         *
         * A held reader field is self-defeating here: a device that detects an external RF field
         * will not raise its own, and a phone that is not polling cannot select us. (Measured on
         * the PN532: an iPhone's polling collapsed across every class at once under a continuous
         * field.) So we emit for CYCLE_ON_MS, drop reader mode entirely -- which also restores HCE
         * host routing, so we are a card again -- and stay quiet for CYCLE_OFF_MS.
         *
         * This is the same shape firmware/hf_namedrop.c runs on the PM3, and the same toggle the
         * flag RE identified as the unrooted route.
         */
        CYCLE,
        /**
         * Emit AND stay a card, no toggle: bare flags 0x1000, re-armed every (cycleOn + cycleOff) ms.
         *
         * Gate (read 2026-11-16 from NfcNciApexGoogle @372038780, NfcService.setReaderMode):
         * `flags != 0 && techMask == 0` is refused unless `(uid in {0,1000,1027} ||
         * WRITE_SECURE_SETTINGS || pkg == systemui) && mPollingDisableAllowed`. The permission is a
         * DEVELOPMENT permission -- `adb shell pm grant com.namedrop.card
         * android.permission.WRITE_SECURE_SETTINGS` -- no root, no priv-app. mPollingDisableAllowed
         * = device_config nfc/polling_disable_allowed (unset) -> resource, which Pixel's enabled
         * overlay PixelNfcOverlayTokay sets TRUE.
         *
         * ⚠️ Flags must be EXACTLY 0x1000 (4096): computeDiscoveryParameters keeps HCE host routing
         * on for `flags == 4096`. (`flags != 0 && techMask == 0` also does, but bare is the only
         * value both branches agree on.) Do not add the hygiene flags.
         *
         * ⛔ MEASURED 2026-11-16 (libnfc_nci, granted, foreground): the gate OPENS -- no "invalid
         * flag parameter" -- but the arm does NOT emit. `enableDiscovery: tech_mask = 00`, the
         * annotation is loaded ("Android proprietary cmd 9", status 0) and then polling stays
         * DISABLED: no "startPolling ... enable polling" line, which CYCLE (tech_mask 01) prints
         * every burst. No poll loop => no polling-loop frame. And every re-arm after the first is
         * "applyRouting: Discovery configuration equal, not updating" -- a no-op, even with a new
         * annotation. ⇒ 0x1000 is listen-only, as its name says; the table row claiming it emits
         * was a prediction. Kept so the negative is reproducible. Not yet confirmed on-air by PM3.
         */
        COEXIST
    }

    private static volatile Arm arm = Arm.OFF;
    private static volatile String frameHex = FRAME_NAMEDROP;
    private static volatile String frameAirdropHex = FRAME_AIRDROP;

    /**
     * Cycle timing. ON must cover at least one annotation emission -- measured cadence is ~207 ms,
     * so 400 ms buys one or two. OFF is the window in which the iPhone can raise its own field and
     * poll us; the real bump's AirDrop-frame -> select gap is ~300 ms, so 700 ms is comfortable.
     */
    private static volatile int cycleOnMs = 300;
    private static volatile int cycleOffMs = 300;
    /** How many times the CYCLE arm has re-armed; used to rate-limit its log line. */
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

    /**
     * Set the frame to emit. Rejects anything the annotation cannot carry rather
     * than letting the NFCC fail silently: the NCI custom-poll-frame table takes
     * 1-16 bytes per entry, and a 17-byte frame would be a silent no-op that
     * reads on a sniffer exactly like the mechanism being closed to us.
     */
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

    /**
     * The OFF half of the CYCLE arm: drop reader mode so our field falls and HCE host routing
     * returns. Separate from apply() so MainActivity can drive the duty cycle without the arm
     * state flapping -- the arm stays CYCLE throughout; only the RF phase changes.
     */
    private static volatile Activity lastActivity;
    private static volatile NfcAdapter lastAdapter;
    private static boolean rootNoted = false;

    /** The root Engine just took reader mode over: drop ours once, then stay hands-off. */
    static void releaseToRoot() {
        Activity a = lastActivity;
        NfcAdapter n = lastAdapter;
        if (a != null && n != null) {
            try {
                n.disableReaderMode(a);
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
     * The no-default cycle's OFF step as a LISTEN-ONLY GAP (2026-11-29).
     *
     * Re-arming our frame in the OFF step kept the default frame off the air, but it also kept our
     * FIELD up almost continuously, and an NFC reader may not raise its own field while another is
     * present. The iPhone's NameDrop reader session then never polled: 4/4 "Hold closer to share"
     * sessions show the iPhone sensing our field for their whole 2.8-3.2 s (iPhone nfcd "NFCC field
     * on/off"), and the Pixel's card saw 0 activations (captures/iphone-20261129-192004).
     *
     * ⛔ NOT via reader-mode flags 0x1000: NfcService then adds us to mPollingDisableDeathRecipients
     * and forces polling off for every later reader mode ("active polling is forced to disable now",
     * 0 "enable polling" in 5 s) until a flags-0 call, which airs the default frame (dexdump of
     * NfcNciApexGoogle@372038780, measured 19:23). Instead we send an ordinary tech-A reader mode
     * carrying the GAP annotation, and the hook (nfc-coexist-hook.js, GAP_HEX) turns exactly that
     * into native discovery with polling OFF and HCE listening ON. Only with the hook live: unhooked,
     * the marker would be polled onto the air, so then we re-arm our frame.
     */
    static volatile boolean listenGapWhenHooked = true;
    static final String GAP_ANNOTATION_HEX = "4e4447415000";   // "NDGAP\0"; keep in step with the hook
    private static int listenGapNoted = -1;

    /** Returns false (did nothing) when the gap cannot be used, so the caller re-arms instead. */
    public static boolean cycleListenGap(Activity activity, NfcAdapter adapter) {
        boolean ok = listenGapWhenHooked && NameDropControl.isHooked() && NameDropControl.hookKnowsGap();
        int st = ok ? 1 : 0;
        if (st != listenGapNoted) {
            listenGapNoted = st;
            Probe.line(ok ? "EMIT cycle: OFF step is a LISTEN-ONLY gap (hook: polling off, card on, no frame)"
                          : "EMIT cycle: OFF step re-arms our frame (no gap-capable hook yet)");
        }
        if (!ok || rootOwns() || adapter == null) return false;
        flipAltTech();   // differ from the ON step, or NfcService skips the reconfiguration as equal
        Bundle extras = new Bundle();
        extras.putByteArray(EXTRA_ANNOTATION, hexToBytes(GAP_ANNOTATION_HEX));
        try {
            adapter.enableReaderMode(activity, TAG_CALLBACK, flagsFor(Arm.CYCLE), extras);
            return true;
        } catch (Exception e) {
            Probe.line("EMIT cycle listen gap THREW: " + e);
            return false;
        }
    }

    public static void cycleOff(Activity activity, NfcAdapter adapter) {
        if (rootOwns()) return;
        if (adapter == null) {
            return;
        }
        try {
            adapter.disableReaderMode(activity);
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
     * ⚠️ MEASURED DEAD 2026-08-15 — setting the vendor slot SUPPRESSES our annotation.
     *
     * Back-to-back A/B on the PM3, same geometry, one variable:
     *
     *   emit_both (main + vendor)  ->  0 × our ECP2, 5 × ECP1 `6A01CF0000` in our slot
     *   emit_u    (main only)      ->  3 × our ECP2, ECP1 only AFTER emit_off
     *
     * So the vendor slot is not a second polling-frame entry: loading it makes the NFCC drop
     * our frame and fall back to the default ECP1. (ECP1 is what plain discovery emits, which
     * is why the control shows it once reader mode is off.)
     *
     * ⇒ **ONE frame at a time is all this API gives us.** Emitting NameDrop *and* AirDrop means
     * alternating the MAIN slot across bursts, which is what CYCLE now does. Arm BOTH is kept
     * only so the negative is reproducible; do not use it.
     */
    private static boolean carriesBothFrames(Arm a) {
        return a == Arm.BOTH;
    }

    /** CYCLE alternates the single usable slot: NameDrop on one burst, AirDrop on the next. */
    private static volatile boolean cycleSendAirdrop = false;

    /**
     * Rotate the NameDrop payload every burst.
     *
     * 🔑 WHY: iOS debounces the warp and "won't re-fire for THE SAME FRAME until it times out".
     * Our sentinel was byte-identical on every burst, so the first bump glowed and every later one
     * got nothing but Background Tag Reading -- measured 2026-08-15: two activations in 90 s, both
     * NDEF, then 70 s of silence while the user kept tapping. A real iPhone's 6-byte payload
     * ROTATES, and the PM3 cleared gap #1 by ECHOING that rotating payload, so it never presented
     * the same frame twice.
     *
     * Rotating our own payload is the cheap half of that fix: it needs no polling-frame reception,
     * only a fresh 4 bytes per burst. It does NOT test the echo hypothesis (whether iOS wants ITS
     * payload specifically) -- it tests only whether novelty restores repeat engagement.
     *
     * ⚠️ The first two bytes stay `c0ff` on purpose. That is the attribution sentinel: no Apple
     * device emits it, so a PM3 trace can still tell our frames from theirs. Randomising all six
     * would make every future sniff ambiguous.
     */
    private static volatile boolean rotatePayload = true;
    private static final java.util.Random RNG = new java.util.Random();
    private static final String PAYLOAD_SENTINEL_PREFIX = "c0ff";
    private static final String NAMEDROP_HEADER = "6a02890500010001";

    /**
     * 🔑 THE 6 PAYLOAD BYTES PICK THE iPHONE'S ROLE (2026-11-29, from the iPhone's rapportd log). They are a
     * Connection Handover auto-negotiation random: rapportd compares its own `CHLocalRandom` with ours
     * (`CHRemoteRandom`) as a plain unsigned 6-byte number. Ours HIGHER -> "auto-negotiation receiver
     * detected" -> the iPhone starts its READER. Ours LOWER -> "auto-negotiation initiator detected" -> the
     * iPhone stays a CARD and waits for our reader. 35/35 fields, 15 iPhone randoms; the NFC Forum LSB
     * tie-break, little-endian and signed-byte readings all contradict the data
     * (evidence take pixel-airdrop-file-SEND-20261129iphone-role-rule.txt). With `c0ff` the iPhone was the
     * reader ~75% of the time, so a send (which needs OUR reader) only ran by luck.
     *
     *   `c0ff` NameDrop (default; both roles happen)
     *   `00ff` a file is queued to SEND: ours lower -> the iPhone waits as a card -> our reader pushes share-sheet
     *
     * Set by OutgoingFiles.apply. Untested below `c0`: every payload aired before 2026-11-30 started `c0ff`.
     * ⚠️ PM3 scoring that anchors on `…0001c0ff` misses `00ff` frames.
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

    /** A fresh NameDrop frame: fixed header + the role prefix (`c0ff` by default) + 4 random bytes. */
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
     * NameDrop bursts per AirDrop burst in CYCLE. 1 = strict alternation (the unhooked default).
     *
     * Why raise it under the coexist hook (2026-11-20, four handshakes over three takes): the first
     * boop SELECT of 3 of 4 handshakes landed inside a NameDrop-frame burst, 1 in an AirDrop-frame
     * burst, 0 in the gap. Per activation: 3/9 boop during NameDrop, 1/12 during AirDrop, 0/13 in the
     * gap. Small n, but strict alternation spends half the on-air time on the weaker frame. The
     * AirDrop frame is kept (1 in N), not dropped: it produced one handshake, and gap #1 was cleared
     * with both frames on the air (project notes).
     */
    private static volatile int namedropPerAirdrop = 1;
    private static int namedropRun = 0;

    /** No AirDrop bursts at all: what the NameDrop engage uses (user, 2026-11-20). */
    public static final int NAMEDROP_ONLY = Integer.MAX_VALUE;

    public static void setNamedropPerAirdrop(int n) {
        namedropPerAirdrop = Math.max(1, n);
        // Restart the pattern, so a leftover AirDrop phase cannot slip into a NameDrop-only run.
        cycleSendAirdrop = false;
        namedropRun = 0;
        Probe.line("EMIT namedropPerAirdrop -> "
                + (namedropPerAirdrop == NAMEDROP_ONLY ? "NameDrop frames ONLY" : String.valueOf(namedropPerAirdrop)));
    }

    public static int getNamedropPerAirdrop() {
        return namedropPerAirdrop;
    }

    /**
     * Hooked cycle with NO default-frame window (2026-11-29).
     *
     * The iPhone acts on one field notification per field arrival, and the Pixel's default
     * polling frame `6A01CF0000` (aired whenever reader mode is off, i.e. the CYCLE OFF phase)
     * never starts its NameDrop reader session: our frame (category 0x8) did 7/7, the default
     * (category 0x2) 0/4. Evidence: evidence take pixel-post-exchange-silence-20261129.
     *
     * Under the rm-listen hook the card answers during bursts, so the OFF phase buys nothing.
     * The OFF step therefore re-arms reader mode instead of dropping it. A re-arm with equal
     * flags is a no-op: NfcDiscoveryParameters.equals compares tech mask, low-power, reader-mode
     * and host-routing only, NOT the annotation (dexdump, NfcNciApexGoogle). So every re-arm
     * flips NFC-V in and out of the tech mask to force a real reconfiguration, which is what
     * fires the burst. The hook keys on `(tech & 1) != 0`, so both masks stay hooked.
     */
    static volatile boolean noDefaultFrameWhenHooked = true;
    private static volatile boolean altTech = false;
    private static boolean noDefaultNoted = false;

    /** True when the CYCLE OFF step should be a re-arm rather than disableReaderMode. */
    public static boolean cycleSkipsDefaultFrame() {
        // Also while the hook is still coming up after Start (NameDropControl.isHookPending).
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
        // SKIP_NDEF_CHECK and NO_PLATFORM_SOUNDS are hygiene, not part of the
        // hypothesis: without them the platform tries to read every tag it finds
        // and chirps, which during a bump take is noise on the air and noise in
        // the room. Neither touches the tech mask, so neither can move the arm
        // across the privilege branch.
        int common = FLAG_READER_SKIP_NDEF_CHECK | FLAG_READER_NO_PLATFORM_SOUNDS;
        switch (a) {
            case CYCLE:
                return FLAG_READER_NFC_A | (altTech ? FLAG_READER_NFC_V : 0)
                        | FLAG_POLLING_DISABLE | common;
            case UNPRIV:
            case BOTH:
                return FLAG_READER_NFC_A | FLAG_POLLING_DISABLE | common;
            case COEXIST:
                // EXACTLY 4096 -- see Arm.COEXIST. Hygiene flags would be harmless to the gate
                // but leave the `flags == 4096` host-routing branch to the other one alone.
                return FLAG_POLLING_DISABLE;
            case PRIV:
                // Deliberately BARE. Adding the hygiene flags here would leave the
                // tech mask at zero but make `flags != 0` true for a different
                // reason, muddying which branch a rejection came from.
                return FLAG_POLLING_DISABLE;
            default:
                return 0;
        }
    }

    /**
     * Apply the current arm. Safe to call repeatedly - MainActivity re-applies on
     * every resume, because reader mode is bound to the foreground activity and
     * is dropped the moment we lose it.
     */
    public static void apply(Activity activity, NfcAdapter adapter, String why) {
        lastActivity = activity;
        lastAdapter = adapter;
        if (rootOwns()) return;
        if (adapter == null) {
            Probe.line("EMIT apply SKIPPED - no NfcAdapter  [" + why + "]");
            return;
        }
        if (arm == Arm.OFF) {
            try {
                adapter.disableReaderMode(activity);
                Probe.line("EMIT disableReaderMode  [" + why + "]");
            } catch (Exception e) {
                Probe.line("EMIT disableReaderMode FAILED: " + e + "  [" + why + "]");
            }
            return;
        }

        // CYCLE alternates the ONE usable slot, because the vendor slot suppresses us (see
        // carriesBothFrames). NameDrop on one burst, AirDrop on the next: with the default
        // 300/300 timing the two land ~600 ms apart, which is inside the Session-B range for
        // the real NameDrop->AirDrop leg (~650 ms), though far off the PM3's 92.75 ms.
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

        // enableReaderMode is void and throws nothing on a server-side refusal -
        // NfcService just logs and returns. So the call "succeeding" here is NOT
        // evidence of anything, and the only honest scoring is logcat's own
        // NfcService lines. Say so in the log so a later reader cannot mistake
        // the absence of an exception for a positive.
        // The CYCLE arm re-enters here ~once a second for the whole take, so logging every pass
        // would bury the APDU and tag-discovery lines that actually matter. Count them all, print
        // every tenth -- a silent arm and a dead one still have to be distinguishable.
        boolean quiet = why.startsWith("cycle") && (++cycleApplies % 10 != 1);
        try {
            adapter.enableReaderMode(activity, TAG_CALLBACK, flags, extras);
            if (quiet) {
                return;
            }
            Probe.line("EMIT enableReaderMode arm=" + arm
                    + " flags=0x" + Integer.toHexString(flags)
                    + " (" + flags + ")"
                    + " annotation=" + hex + second
                    + " len=" + frame.length
                    + "  [" + why + "]"
                    + "   << returned without throwing; score from NfcService logcat, not this");
        } catch (Exception e) {
            Probe.line("EMIT enableReaderMode arm=" + arm + " THREW: " + e + "  [" + why + "]");
        }
    }

    /**
     * Required by enableReaderMode. We are not here to read tags, but a tag
     * discovery is worth recording: it proves the poll loop is genuinely running
     * (arm U polls NFC-A for real), which is a free positive control that the
     * reader mode we asked for was actually installed.
     */
    private static final NfcAdapter.ReaderCallback TAG_CALLBACK = new NfcAdapter.ReaderCallback() {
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
     * When our reader catches an iPhone, run SNAP at it as the READER (2026-11-29).
     *
     * After an exchange the iPhone takes the card role, and our always-polling reader catches it
     * there (5x in a row in run 4, each answering the boop SELECT with A503CE0101 9000, the iPhone
     * looping in "Hold closer to share"). A real iPhone reader would run SNAP at it, so we do the
     * same: SnapReader. Activation 1 ends in a 6A88 redirect; we then release the hold so our next
     * cycle re-arm drops the link and the poll re-finds the iPhone for activation 2 (the resume).
     * Evidence: evidence take pixel-post-exchange-silence-20261129. Log tag: READER.
     * TAGPROBE (the bare SELECT probe this replaced) is still what the first line reports.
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
            // 1.5 s: on the resume the iPhone may hold its answer for the delay it named in key 1
            // of its redirect (~0.7 s; rapportd "send handover select ... with delay 0.70s").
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
            // The iPhone (card) restarts discovery the moment we go quiet after its 6A88 and keeps
            // card emulation up for only ~1.0 s ("Assertion timer (1.003973s)"); a real reader is back
            // in 0.92-0.97 s. Left alone, Android presence-checked this dead link for 1.3 s and we were
            // back at 2.5 s -> 6900, 4/4 (2026-11-29 14:21-14:22). So drop it NOW: ignore() disconnects
            // and restarts polling; its debounce is per UID and the iPhone's UID is fresh each time.
            // Hold the cycle re-arms off until the resume, so none can tear activation 2 down.
            NameDropHceService.holdForReader(SnapReader.RESUME_WINDOW_MS);
            NameDropHceService.noteRedirect();
            boolean ok = false;
            try {
                NfcAdapter n = lastAdapter;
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
                // The iPhone is the card: it now LISTENS (sharingd "Starting AirDrop Near Field Server")
                // and announces its listener on mosey0. The engine connects to it.
                NameDropControl.sendConnect(SnapReader.getPeerUuid());
            }
        }
    }
}
