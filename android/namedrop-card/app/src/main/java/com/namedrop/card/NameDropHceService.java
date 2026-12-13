package com.namedrop.card;

import android.nfc.cardemulation.HostApduService;
import android.nfc.cardemulation.PollingFrame;
import android.os.Bundle;

import java.util.List;

/**
 * The card half of the bump. A NameDrop bump is an ISO-DEP card transaction: after the ECP frames,
 * the iPhone selects us and sends SELECT-AID. Android handles anticollision and RATS, so the first
 * thing we see is the SELECT APDU.
 */
public class NameDropHceService extends HostApduService {

    /** The boop/SNAP applet. Reset at deactivation, since its state belongs to one activation. */
    private final SnapApplet snap = new SnapApplet();

    private static final byte[] SW_OK = {(byte) 0x90, 0x00};
    private static final byte[] SW_FILE_NOT_FOUND = {0x6A, (byte) 0x82};

    /** "c1.1" plus the shape the real card's 00CA0104 answer had. */
    private static final byte[] C11 = {0x63, 0x31, 0x2E, 0x31};
    private static final byte[] C11_0104 = {0x63, 0x31, 0x2E, 0x31, 0x04, 0x6F, 0x00};

    @Override
    public void onCreate() {
        super.onCreate();
        Probe.line("SERVICE onCreate");
        // Before the first activation, so a restarted process doesn't answer with defaults.
        TakeConfig.restore(this);
        // Pick a record before the first activation.
        applyNdefPolicy("onCreate");
    }

    /**
     * Polling frames seen while in observe mode. processCommandApdu() only runs after SELECT, so this
     * is what tells "polled but no transaction" apart from "never polled". Frames are delivered only
     * for the filters registered in apduservice.xml and MainActivity.registerPollingFilters().
     * "!AT" marks a frame that triggered auto-transact. Identical consecutive batches collapse into a
     * count; any change prints at once.
     */
    @Override
    public void processPollingFrames(List<PollingFrame> frames) {
        if (frames == null || frames.isEmpty()) {
            return;
        }

        StringBuilder sig = new StringBuilder();
        int ecp = 0;
        int autoTransact = 0;
        int gain = -1;
        long stamp = 0;

        for (PollingFrame f : frames) {
            byte[] data = f.getData();
            String hex = Probe.hex(data);
            if (hex.startsWith("6A02")) {
                ecp++;
            }
            boolean at = f.getTriggeredAutoTransact();
            if (at) {
                autoTransact++;
            }
            if (sig.length() > 0) {
                sig.append(' ');
            }
            sig.append(typeName(f.getType()));
            if (data != null && data.length > 0) {
                sig.append(':').append(hex);
            }
            if (at) {
                sig.append("!AT");
            }
            gain = f.getVendorSpecificGain();
            stamp = f.getTimestamp();
        }

        Probe.countPollingFrames(frames.size(), ecp, autoTransact);
        emitPolling(sig.toString(), frames.size(), gain, stamp);
    }

    private static final Object POLL_LOCK = new Object();
    private static String lastPollSig = null;
    private static int pollRepeats = 0;
    private static long lastPollEmitMs = 0;

    /** Print a changed batch at once; collapse an unchanged one to a count. */
    private static void emitPolling(String sig, int n, int gain, long stamp) {
        synchronized (POLL_LOCK) {
            long now = Probe.elapsedMs();
            if (sig.equals(lastPollSig)) {
                pollRepeats++;
                if (now - lastPollEmitMs >= 5000) {
                    flushPollingLocked();
                    lastPollEmitMs = now;
                }
                return;
            }
            flushPollingLocked();
            Probe.line("POLL n=" + n + " gain=" + gain + " t=" + stamp + "  " + sig);
            lastPollSig = sig;
            lastPollEmitMs = now;
        }
    }

    private static void flushPollingLocked() {
        if (lastPollSig != null && pollRepeats > 0) {
            Probe.line("POLL   ... x" + pollRepeats + " more identical");
            pollRepeats = 0;
        }
    }

    /** Flush before anything else prints, so the log reads in true order. */
    private static void flushPolling() {
        synchronized (POLL_LOCK) {
            flushPollingLocked();
        }
    }

    private static String typeName(int type) {
        switch (type) {
            case PollingFrame.POLLING_LOOP_TYPE_A:
                return "A";
            case PollingFrame.POLLING_LOOP_TYPE_B:
                return "B";
            case PollingFrame.POLLING_LOOP_TYPE_F:
                return "F";
            case PollingFrame.POLLING_LOOP_TYPE_ON:
                return "ON";
            case PollingFrame.POLLING_LOOP_TYPE_OFF:
                return "OFF";
            case PollingFrame.POLLING_LOOP_TYPE_UNKNOWN:
                return "U";
            default:
                return "?" + type;
        }
    }

    private static String lastApduHex = null;
    private static int apduRepeats = 0;
    private static boolean quiet = false;

    /** A log line that a collapsed repeat suppresses. */
    private static void say(String msg) {
        if (!quiet) {
            Probe.line(msg);
        }
    }

    /**
     * Collapse an identical command repeated back to back, so a reader stuck retrying can't flood the
     * log ring and push the start of the conversation out.
     */
    @Override
    public byte[] processCommandApdu(byte[] apdu, Bundle extras) {
        // A read is in flight: keep the served record fixed until onDeactivated.
        if (!inSession) {
            NameDropControl.sendHold(SESSION_HOLD_MS);   // root emitter: no re-arm mid-ISO-DEP
            activationAt = android.os.SystemClock.uptimeMillis();
            activations++;
            // Tell the UI now rather than at its next 150 ms poll.
            postActivation();
        }
        inSession = true;
        flushPolling();
        String hex = Probe.hex(apdu);
        // respond() logs what it decoded, so silence it on a repeat too.
        boolean repeat = hex.equals(lastApduHex);
        quiet = repeat;
        byte[] resp = respond(apdu);
        quiet = false;
        noteSnapPhase(apdu, resp);

        if (repeat) {
            apduRepeats++;
            // Still count it, but don't print it.
            Probe.nextApduIndex();
            return resp;
        }
        flushApdu();
        lastApduHex = hex;

        int n = Probe.nextApduIndex();
        Probe.line("APDU #" + n + " len=" + (apdu == null ? -1 : apdu.length)
                + " <- " + hex);
        decodeSelect(apdu);
        Probe.line("APDU #" + n + " -> " + Probe.hex(resp));
        return resp;
    }

    private static void flushApdu() {
        if (lastApduHex != null && apduRepeats > 0) {
            Probe.line("APDU   ... x" + apduRepeats + " more identical ("
                    + lastApduHex + ")");
            apduRepeats = 0;
        }
    }

    @Override
    public void onDeactivated(int reason) {
        flushPolling();
        flushApdu();
        lastApduHex = null;
        ndefFile = FILE_NONE;
        // 0 = DEACTIVATION_LINK_LOSS, 1 = DEACTIVATION_DESELECTED
        Probe.line("DEACTIVATED reason=" + reason + "  " + Probe.pollSummary());
        // The session is over: the only safe moment to change the served record (see NDEF_URI_PREFIX).
        inSession = false;
        snapActivation = false;
        long resumeLeft = resumeHoldUntil - System.currentTimeMillis();
        NameDropControl.sendHold(Math.max(0, resumeLeft));   // keep a 6A88's resume hold, else release
        // Per-activation SNAP state ends here. The resume in activation 2 still needs the capabilities blob,
        // so SnapApplet falls back to SnapBlobs.CAPS when its copy is gone.
        snap.reset();
        applyNdefPolicy("post-activation");
    }

    /**
     * Log the AID from a SELECT-by-AID and whether it's complete. Android strips the ISO-DEP layer, so
     * there is no leading PCB byte.
     */
    private void decodeSelect(byte[] apdu) {
        if (apdu == null || apdu.length < 5) {
            return;
        }
        if (!(apdu[0] == 0x00 && apdu[1] == (byte) 0xA4 && apdu[2] == 0x04)) {
            return;
        }
        int lc = apdu[4] & 0xFF;
        int end = Math.min(5 + lc, apdu.length);
        byte[] aid = new byte[Math.max(0, end - 5)];
        System.arraycopy(apdu, 5, aid, 0, aid.length);
        Probe.line("    SELECT-by-AID Lc=" + lc + " aid=" + Probe.hex(aid)
                + (aid.length < lc
                        ? "  << SHORT, " + (lc - aid.length) + " missing"
                        : "  << COMPLETE"));
    }

    // ---- NDEF Type 4 Tag emulation ----
    //
    // iOS runs Background Tag Reading against us, and keeps retrying a read it doesn't get answered. So
    // we are a real NFC Forum Type 4 tag: SELECT AID -> SELECT E103 (CC) -> READ CC -> SELECT E104
    // (NDEF) -> READ NLEN -> READ message.

    private static final int FILE_NONE = 0;
    private static final int FILE_CC = 1;
    private static final int FILE_NDEF = 2;
    private static int ndefFile = FILE_NONE;

    /** 15 bytes, the Le iOS asks for. */
    private static final byte[] CC_FILE = {
            0x00, 0x0F,             // CCLEN = 15
            0x20,                   // mapping version 2.0
            0x00, 0x3B,             // MLe  - max bytes we return to a READ
            0x00, 0x34,             // MLc  - max bytes we accept in an UPDATE
            0x04, 0x06,             // NDEF File Control TLV, length 6
            (byte) 0xE1, 0x04,      // NDEF file id
            0x04, 0x00,             // max NDEF file size = 1024
            0x00,                   // read access granted
            0x00                    // write access granted
    };

    /**
     * NLEN + one NDEF URI record, "https://example.com/<8 hex>". iOS surfaces URI records, not Text.
     *
     * The path rotates on each activation, because iOS stops re-reading a tag whose content never
     * changes. It only changes at deactivation: iOS reads NLEN and the message separately, and changing
     * the file between those reads would serve a malformed record. Only the path varies, so the length
     * stays fixed and fits the CC's MLe.
     */
    private static final String NDEF_URI_PREFIX = "example.com/";
    private static final int NDEF_NONCE_CHARS = 8;

    /** The nonce the control arm pins to: identical content on every activation. */
    private static final String NDEF_FIXED_NONCE = "00000000";

    private static volatile boolean rotateNdef = true;
    private static final java.util.Random NDEF_RNG = new java.util.Random();

    private static volatile byte[] ndefFileBytes = buildNdefFile(NDEF_FIXED_NONCE);
    private static volatile String ndefUri = NDEF_URI_PREFIX + NDEF_FIXED_NONCE;

    /**
     * Whether a reader is mid-transaction. A mode broadcast can arrive at any time, so the NDEF file
     * must not change while this is set. Set on the first APDU, cleared at deactivation.
     */
    private static volatile boolean inSession = false;

    /**
     * Card activations so far. The UI polls every 150 ms and a tag read takes ~70 ms, so it watches
     * this counter rather than isInSession().
     */
    private static volatile long activations = 0;

    public static long activationCount() {
        return activations;
    }

    /** SystemClock.uptimeMillis() of the latest activation's first APDU. */
    private static volatile long activationAt = 0;

    public static long lastActivationAt() {
        return activationAt;
    }

    /** SNAP redirects (6A88), either role. The resume follows ~1 s later, so the UI times the glow from here. */
    private static volatile long redirects = 0, redirectAt = 0;

    public static long redirectCount() {
        return redirects;
    }

    public static long lastRedirectAt() {
        return redirectAt;
    }

    static void noteRedirect() {
        redirectAt = android.os.SystemClock.uptimeMillis();
        redirects++;
        postActivation();
    }

    /** SNAP handshakes completed (card resume, or our reader's RESUMED). The UI pops on a change. */
    private static volatile long handshakes = 0;

    public static long handshakeCount() {
        return handshakes;
    }

    /** The SNAP handshake just completed, in either role: tell the UI now. */
    static void noteHandshake() {
        handshakes++;
        postActivation();
    }

    /** Run on the main thread at every new activation and handshake (the UI's triggers); null = none. */
    public static volatile Runnable activationListener;
    /** The same, for the always-on overlay (BumpOverlay). */
    static volatile Runnable overlayListener;

    private static void postActivation() {
        Runnable l = activationListener, o = overlayListener;
        if (l != null) MAIN.post(l);
        if (o != null) MAIN.post(o);
    }
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Is an ISO-DEP transaction in flight? The duty cycle checks this so it doesn't raise our reader
     * field mid-handshake, which would tear the session down.
     */
    public static boolean isInSession() {
        long now = System.currentTimeMillis();
        return inSession || now < resumeHoldUntil || now < readerHoldUntil;
    }

    /** Our reader is mid-SNAP with a caught iPhone (SnapReader), so the duty cycle holds off. */
    private static volatile long readerHoldUntil = 0;

    static void holdForReader(long ms) {
        boolean starting = ms > 0 && !isReaderSnap();
        readerHoldUntil = ms <= 0 ? 0 : System.currentTimeMillis() + ms;
        if (starting) postActivation();  // our reader caught an iPhone: start the glow
    }

    static boolean isReaderSnap() {
        return System.currentTimeMillis() < readerHoldUntil;
    }

    /** Set when THIS activation's SELECT was the boop AID; cleared at deactivation. */
    private static volatile boolean snapActivation = false;

    /**
     * Is a real NameDrop bump (SNAP) in flight: a boop SELECT this activation, or the gap between our
     * 6A88 redirect and the iPhone's resume? False for background tag reads, so the UI uses this one.
     * The duty cycle uses isInSession(), which covers every activation.
     */
    public static boolean isSnapSession() {
        return snapActivation || System.currentTimeMillis() < resumeHoldUntil || isReaderSnap();
    }

    /**
     * The SNAP handshake spans two activations ~1.1-1.4 s apart, and a cycle re-arm in between kills
     * the resume. So our 6A88 redirect opens a hold and the resume (00 CA 01 04) closes it; the duty
     * cycle sees it through isInSession(). Capped at RESUME_HOLD_MS in case the phone walks away.
     */
    private static final byte[] BOOP_SELECT_HEAD = {0x00, (byte) 0xA4, 0x04, 0x00, 0x0E,
            (byte) 0xA0, 0x00, 0x00, 0x08, 0x58, 0x04, 0x4F, 0x53, 0x45, 0x2E, 0x43, 0x48, 0x2E, 0x01};

    /** SELECT-by-AID of the full 14-byte boop AID A000000858044F53452E43482E01. */
    static boolean isBoopSelect(byte[] apdu) {
        if (apdu == null || apdu.length < BOOP_SELECT_HEAD.length) return false;
        for (int i = 0; i < BOOP_SELECT_HEAD.length; i++) if (apdu[i] != BOOP_SELECT_HEAD[i]) return false;
        return true;
    }

    static final long RESUME_HOLD_MS = 2000;
    /** Root emitter hold for a live activation; released at onDeactivated (capped in case that never comes). */
    static final long SESSION_HOLD_MS = 1500;
    static final long STALL_MS = 6000;
    private static final android.os.Handler STALL_CHECK = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile long resumeHoldUntil = 0;
    /** The listener UUID the iPhone pushed in activation 1 (the applet resets between activations). */
    private static volatile String lastCardPeerUuid;

    private static void noteSnapPhase(byte[] apdu, byte[] resp) {
        if (isBoopSelect(apdu)) snapActivation = true;
        if (resp != null && resp.length >= 2 && resp[resp.length - 2] == (byte) 0x6A
                && resp[resp.length - 1] == (byte) 0x88) {
            resumeHoldUntil = System.currentTimeMillis() + RESUME_HOLD_MS;
            NameDropControl.sendHold(RESUME_HOLD_MS);
            noteRedirect();
            Probe.line("SNAP resume hold ON (" + RESUME_HOLD_MS + " ms) - cycle re-arms paused until the re-select");
        } else if (apdu != null && apdu.length >= 4 && apdu[0] == 0x00 && apdu[1] == (byte) 0xCA
                && apdu[2] == 0x01 && apdu[3] == 0x04) {
            resumeHoldUntil = 0;   // inSession covers the rest of this activation
            noteHandshake();
            // A file is queued, so we are the sender and the iPhone should listen. Look for its listener; the
            // engine keeps serving ours in case it connects to us instead.
            if (OutgoingFiles.hasQueued()) NameDropControl.sendConnect(lastCardPeerUuid);
            // The iPhone should open QUIC within ~1-2 s. If it doesn't, log it loudly.
            final long resumedAt = System.currentTimeMillis();
            STALL_CHECK.postDelayed(() -> {
                if (NameDropControl.lastPeerMs < resumedAt) {
                    Probe.line("NAMEDROP STALL: SNAP resumed at " + resumedAt + " but no QUIC peer within "
                            + STALL_MS + " ms -- pull /data/local/tmp/namedrop/ring.pcap*");
                }
            }, STALL_MS);
        }
    }

    /**
     * Answer Background Tag Reading, or refuse it with 6A82 (as the PM3 firmware does). On the home
     * screen a successful tag read can stop iOS from moving on to NameDrop. Default true: the tag flow
     * shows the card is alive. `--ez answer_ndef false` turns it off.
     */
    private static volatile boolean answerNdef = true;

    public static void setAnswerNdef(boolean on) {
        answerNdef = on;
        NdefTagService.setRegistered(appContext, on);
        Probe.line("NDEF answer -> " + on
                + (on ? "  (tag flow ENABLED - the control arm)"
                      : "  (tag flow REFUSED 6A82 - PM3 parity, hf_namedrop.c:84)"));
    }

    private static volatile android.content.Context appContext;

    /** Give the static knobs a Context (the NDEF component toggle needs one). Call before setAnswerNdef. */
    public static void init(android.content.Context c) {
        appContext = c.getApplicationContext();
        DiskLog.init(appContext);
    }

    public static boolean isAnswerNdef() {
        return answerNdef;
    }

    public static void setRotateNdef(boolean on) {
        rotateNdef = on;
        Probe.line("NDEF rotate -> " + on
                + (on ? "  (tests the tag-content debounce)"
                      : "  (FIXED record - the control arm; expect decay to persist)"));
        // Apply now when idle; if a read is in flight, onDeactivated applies it.
        if (!inSession) {
            applyNdefPolicy("policy change");
        }
    }

    public static boolean isRotateNdef() {
        return rotateNdef;
    }

    /** Build NLEN + one URI record for "https://" + NDEF_URI_PREFIX + nonce. */
    private static byte[] buildNdefFile(String nonce) {
        byte[] uri = (NDEF_URI_PREFIX + nonce).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int payload = 1 + uri.length;          // 04 ("https://") + the URI
        int record = 4 + payload;              // D1 01 <len> 55 + payload
        byte[] out = new byte[2 + record];
        out[0] = (byte) ((record >> 8) & 0xFF);
        out[1] = (byte) (record & 0xFF);
        out[2] = (byte) 0xD1;                  // MB|ME|SR, TNF 1 (well known)
        out[3] = 0x01;                         // type length
        out[4] = (byte) payload;
        out[5] = 0x55;                         // 'U'
        out[6] = 0x04;                         // "https://"
        System.arraycopy(uri, 0, out, 7, uri.length);
        return out;
    }

    /**
     * Set the record the next activation will be served: a fresh nonce when rotating, the pinned one
     * when not. Never called while a read is in flight.
     */
    private static void applyNdefPolicy(String why) {
        String nonce;
        if (rotateNdef) {
            StringBuilder sb = new StringBuilder(NDEF_NONCE_CHARS);
            for (int i = 0; i < NDEF_NONCE_CHARS / 2; i++) {
                sb.append(String.format("%02x", NDEF_RNG.nextInt(256)));
            }
            nonce = sb.toString();
        } else {
            nonce = NDEF_FIXED_NONCE;
        }
        String uri = NDEF_URI_PREFIX + nonce;
        if (uri.equals(ndefUri)) {
            return;                    // pinned control re-applying; say nothing
        }
        ndefFileBytes = buildNdefFile(nonce);
        ndefUri = uri;
        // Log each new record, so the log shows every activation got a different one.
        Probe.line("NDEF next record -> https://" + ndefUri
                + "  (" + Probe.hex(ndefFileBytes) + ")  [" + why + "]");
    }

    /** Serve READ BINARY out of whichever file is currently selected. */
    private byte[] readBinary(byte[] apdu) {
        // No file selected: serve the CC rather than fail. Read the field once, since the array is
        // swapped wholesale at deactivation.
        byte[] file = ndefFile == FILE_NDEF ? ndefFileBytes : CC_FILE;
        int offset = ((apdu[2] & 0xFF) << 8) | (apdu[3] & 0xFF);
        int le = apdu.length >= 5 ? (apdu[4] & 0xFF) : 0;
        if (le == 0) {
            le = 256;
        }
        if (offset >= file.length) {
            return SW_FILE_NOT_FOUND;
        }
        int len = Math.min(le, file.length - offset);
        byte[] out = new byte[len + 2];
        System.arraycopy(file, offset, out, 0, len);
        out[len] = (byte) 0x90;
        out[len + 1] = 0x00;
        return out;
    }

    private byte[] respond(byte[] apdu) {
        if (apdu == null || apdu.length < 4) {
            return SW_OK;
        }

        // SELECT by file id: 00 A4 00 0C 02 <fid>
        if (apdu[0] == 0x00 && apdu[1] == (byte) 0xA4 && apdu[2] == 0x00
                && apdu.length >= 7) {
            int fid = ((apdu[5] & 0xFF) << 8) | (apdu[6] & 0xFF);
            if (!answerNdef && (fid == 0xE103 || fid == 0xE104)) {
                // Refuse the whole Type 4 sequence: on a re-activation iOS selects the file directly.
                ndefFile = FILE_NONE;
                say("    SELECT FILE " + String.format("%04X", fid)
                        + " -> REFUSED 6A82 (answer_ndef=false)");
                return SW_FILE_NOT_FOUND;
            }
            if (fid == 0xE103) {
                ndefFile = FILE_CC;
                say("    SELECT FILE E103 (capability container)");
                return SW_OK;
            }
            if (fid == 0xE104) {
                ndefFile = FILE_NDEF;
                say("    SELECT FILE E104 (NDEF message)");
                return SW_OK;
            }
            ndefFile = FILE_NONE;
            say("    SELECT FILE " + String.format("%04X", fid) + " - unknown");
            return SW_FILE_NOT_FOUND;
        }

        // READ BINARY: 00 B0 <offset hi> <offset lo> <Le>
        if (apdu[0] == 0x00 && apdu[1] == (byte) 0xB0) {
            if (!answerNdef) {
                say("    READ BINARY -> REFUSED 6A82 (answer_ndef=false)");
                return SW_FILE_NOT_FOUND;
            }
            return readBinary(apdu);
        }

        boolean isSelect = apdu[0] == 0x00 && apdu[1] == (byte) 0xA4
                && apdu[2] == 0x04 && apdu[3] == 0x00;
        // Selecting the NDEF application always succeeds, whatever the Step-2 ladder does to our AID.
        if (isSelect && isNdefAid(apdu)) {
            ndefFile = FILE_NONE;
            if (!answerNdef) {
                say("    SELECT NDEF application -> REFUSED 6A82 (answer_ndef=false)");
                return SW_FILE_NOT_FOUND;
            }
            return SW_OK;
        }

        // ---- com.apple.boop.SNAP ----
        // SnapApplet returns null for anything that isn't its business, so the NDEF path below still runs.
        // Only in mode SNAP.
        if (Probe.getMode() == Probe.Mode.SNAP) {
            SnapApplet.Result r = snap.dispatch(apdu);
            if (r != null) {
                if (r.boopSelect) {
                    say("    *** [APPLE-AID] iOS SELECTED com.apple.boop -- PEER FLOW ***");
                } else if (r.serverInfoPush) {
                    say("    *** [SNAP] " + r.label + " ***");
                    say("    [SNAP] peer bonjourListenerUUID = " + snap.getPeerUuid());
                    lastCardPeerUuid = snap.getPeerUuid();
                } else {
                    say("    [SNAP] " + r.label);
                }
                return r.response;
            }
        }

        boolean isGetData = apdu[0] == 0x00 && apdu[1] == (byte) 0xCA;

        switch (Probe.getMode()) {
            case SELECT_FAIL:
                return isSelect ? SW_FILE_NOT_FOUND : SW_OK;

            case C11:
                if (isGetData && apdu.length >= 4) {
                    if (apdu[2] == 0x01 && apdu[3] == 0x03) {
                        return concat(C11, SW_OK);
                    }
                    if (apdu[2] == 0x01 && apdu[3] == 0x04) {
                        return concat(C11_0104, SW_OK);
                    }
                }
                return SW_OK;

            case OK:
            default:
                return SW_OK;
        }
    }

    /** D2760000850101 / ...00 - the NFC Forum Type 4 application. */
    private static boolean isNdefAid(byte[] apdu) {
        String hex = Probe.hex(apdu);
        return hex.contains("D276000085010");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
