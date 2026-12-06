package com.namedrop.card;

import android.nfc.cardemulation.HostApduService;
import android.nfc.cardemulation.PollingFrame;
import android.os.Bundle;

import java.util.List;

/**
 * The card half of the bump.
 *
 * Session B established that a real NameDrop bump is an ISO-DEP card
 * transaction: after the ECP frames, the reader halts/wakes/anticollision-selects
 * the peer, takes it to ISO-DEP, and sends SELECT-AID + GET DATA. Every negative
 * in this project traces to the PN532 being a reader, and so never selectable.
 *
 * Here we are the card. Android runs REQA / anticollision / RATS itself, so the
 * first thing we see is the SELECT APDU - which is precisely the frame we could
 * not read in full from Observe Mode.
 *
 * Ground truth to score against (evidence take session-b-20260802):
 *   02 00A40400 0E A000000858044F0100 ....   SELECT by AID (5 bytes truncated there)
 *   .. 00CA0103 ..                           GET DATA, response contains ASCII "c1.1"
 *   .. 00CA0104 ..                           GET DATA, one per-session varying byte
 */
public class NameDropHceService extends HostApduService {

    /**
     * The boop/SNAP applet. One instance per service, reset at deactivation: the
     * session state it holds (the reader's capabilities blob, its timestamp and
     * listener UUID) is per-activation, and carrying it across would hand a new
     * reader the previous one's bytes.
     */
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
        // Before the first activation: a restarted process must not answer on defaults.
        TakeConfig.restore(this);
        // Mint one before the first activation, so take #1 is not served the
        // same fixed record every previous take was.
        applyNdefPolicy("onCreate");
    }

    /**
     * The layer below the APDU - and the one that makes a null take readable.
     *
     * processCommandApdu() is not called until SELECT-AID, so on its own it
     * cannot tell "the iPhone polled us and we never transacted" apart from
     * "the iPhone never polled us at all". Both are silence. Here we see the
     * poll itself, so those two become different observations.
     *
     * Delivery is gated on the polling-loop filters registered in
     * apduservice.xml and MainActivity.registerPollingFilters(); the base
     * implementation drops every frame unless this method is overridden.
     *
     * getTriggeredAutoTransact() is the direct read on the load-bearing bit: it
     * says whether THIS frame dropped the device out of observe mode. An ECP
     * frame logged without "!AT" is a filter that matched but did not arm us.
     *
     * Frames arrive several times a second, so identical consecutive batches
     * collapse into a repeat count. A batch that differs in any way is always
     * printed in full and immediately - a new frame from an iPhone can never be
     * swallowed by the filter.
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
     * Collapse an identical command repeated back to back.
     *
     * The 13:36 take produced 4107 lines of one command, overran the log ring,
     * and evicted the SELECT that opened the conversation - so the only part of
     * the exchange we actually wanted was the part we lost. A reader that is
     * stuck retrying says the same thing thousands of times; a change in what it
     * says is the whole signal, and must never be buried by a repeat.
     */
    @Override
    public byte[] processCommandApdu(byte[] apdu, Bundle extras) {
        // A read is now in flight: hold the served record steady until
        // onDeactivated, whatever a mode broadcast asks for meanwhile.
        if (!inSession) {
            NameDropControl.sendHold(SESSION_HOLD_MS);   // root emitter: no re-arm mid-ISO-DEP
            activationAt = android.os.SystemClock.uptimeMillis();
            activations++;
            // Tell the UI now rather than at its next 150 ms poll: the iPhone is already glowing.
            // A Handler post is a queue insert, no IO, so it fits processCommandApdu()'s budget.
            postActivation();
        }
        inSession = true;
        flushPolling();
        String hex = Probe.hex(apdu);
        // respond() narrates what it decoded, so silence it on a repeat too -
        // otherwise collapsing the command line just moves the flood one line
        // down and the ring still eats the head of the conversation.
        boolean repeat = hex.equals(lastApduHex);
        quiet = repeat;
        byte[] resp = respond(apdu);
        quiet = false;
        noteSnapPhase(apdu, resp);

        if (repeat) {
            apduRepeats++;
            // Still count it, so the totals are honest, but do not print it.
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
        // The session is over, so this is the one safe moment to change what the
        // card says. See the NDEF_URI_PREFIX block for why it must not happen
        // any earlier than this. Unconditional, so a policy change deferred
        // while a read was in flight lands here.
        inSession = false;
        snapActivation = false;
        long resumeLeft = resumeHoldUntil - System.currentTimeMillis();
        NameDropControl.sendHold(Math.max(0, resumeLeft));   // keep a 6A88's resume hold, else release
        // Per-activation SNAP state dies with the activation. ⚠️ Note the ASYMMETRY
        // with the two-activation handshake: a real bump re-activates with a fresh
        // UID and resumes by quoting the session id back at us (00 CA 01 04), so the
        // CAPABILITIES blob legitimately has to outlive one activation. That is why
        // SnapApplet falls back to SnapBlobs.CAPS when its cached copy is gone --
        // dropping it here is safe, answering nothing would not be.
        snap.reset();
        applyNdefPolicy("post-activation");
    }

    /**
     * Pull the AID out of a SELECT-by-AID and say plainly whether it is complete.
     *
     * This is the single line the whole experiment is for. Session B could only
     * ever see 9 of the 14 AID bytes, because Observe Mode truncates every frame
     * at 15 bytes. Here the APDU arrives over the card-emulation path, uncapped,
     * so Lc and the AID should agree - and if they do, the five missing bytes are
     * recovered, with no root and no device wipe.
     *
     * Framing note: Android strips the ISO-DEP layer, so there is no leading PCB
     * byte. Session B logged "02 00A40400 0E ..."; here it is "00A40400 0E ...".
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

    // ---- NDEF Type 4 Tag emulation -------------------------------------------
    //
    // A bumping iPhone does not ask us for Apple's AID. It asks for the NDEF
    // Type 4 application (measured 2026-08-05), i.e. it runs Background Tag
    // Reading against us. Answering 9000 with no body is not "answering": the
    // 13:36 take shows iOS asking 00B000000F - read 15 bytes of the Capability
    // Container - roughly 100 times a second for 99 seconds, because it never
    // got the 15 bytes and would not give up.
    //
    // So actually be a tag. This is the standard NFC Forum Type 4 layout:
    // SELECT AID -> SELECT file E103 (CC) -> READ CC -> SELECT file E104 (NDEF)
    // -> READ 2-byte NLEN -> READ the message.

    private static final int FILE_NONE = 0;
    private static final int FILE_CC = 1;
    private static final int FILE_NDEF = 2;
    private static int ndefFile = FILE_NONE;

    /** 15 bytes, which is exactly the Le iOS asked for. */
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
     * NLEN followed by one NDEF URI record, "https://example.com/<8 hex>".
     *
     * A Text record produced no UI on the iPhone, which is expected - iOS
     * banners URI and app-launch records, not Text. So this is the same tag
     * read carrying a record iOS is documented to surface: if a notification
     * appears, a bump can drive iOS UI from a non-Apple device.
     *
     * D1 = MB|ME|SR, TNF 1 (well known); type 'U'; payload = 04 ("https://")
     * followed by the URI. 20 URI bytes -> payload 21, record 25, NLEN 0x0019,
     * file 27 - inside the CC's MLe of 0x3B, so one READ still returns it all
     * and CC_FILE needs no change.
     *
     * The previous Text record, kept for reference:
     *   D1 01 0C 54 02 65 6E 68 63 65 2D 70 72 6F 62 65   ("en", "namedrop-card")
     *
     * 🔑 WHY THE PATH ROTATES (2026-08-15, the activation-decay move).
     *
     * iOS engaged this card ~9 times in the first ~50 s and then stopped
     * permanently, whatever we transmitted. Every one of those activations was
     * served the byte-identical record D1010C55046578616D706C652E636F6D. The
     * symmetric fact on the emit side is established: iOS debounces the warp on
     * the SAME ECP FRAME, and rotating the ECP payload is what restored repeat
     * glows (EcpEmitter.nextNamedropHex). The hypothesis here is that tag
     * content is debounced the same way, so a static record stops earning
     * re-reads.
     *
     * This tests NOVELTY only. It does not test whether iOS wants any
     * particular content, and it is NOT yet distinguished from a thermal/power
     * backoff or from drift in tapping - if rotation does not fix it, park the
     * phone for 60 s and see whether activations return, which separates a
     * state-based debounce from a time-based backoff.
     *
     * ⚠️ ROTATION HAPPENS AT DEACTIVATION, NEVER MID-ACTIVATION. iOS reads the
     * 2-byte NLEN at offset 0 and then the message, as separate READ BINARYs
     * against offsets into this file. Mutating it between those reads would
     * hand out an NLEN and a body from different records - a malformed record
     * that would read on a trace exactly like a broken card, and would confound
     * the very count we are trying to raise. One activation always sees one
     * self-consistent file.
     *
     * The host stays example.com on purpose: only the path varies, so the
     * record's length is fixed and NLEN/CC can never drift out of agreement.
     */
    private static final String NDEF_URI_PREFIX = "example.com/";
    private static final int NDEF_NONCE_CHARS = 8;

    /**
     * The nonce the CONTROL arm pins to. Chosen so the control reproduces the
     * pre-fix condition exactly - byte-identical content on every activation,
     * which is the state the 9-then-silence decay was measured in.
     */
    private static final String NDEF_FIXED_NONCE = "00000000";

    private static volatile boolean rotateNdef = true;
    private static final java.util.Random NDEF_RNG = new java.util.Random();

    private static volatile byte[] ndefFileBytes = buildNdefFile(NDEF_FIXED_NONCE);
    private static volatile String ndefUri = NDEF_URI_PREFIX + NDEF_FIXED_NONCE;

    /**
     * Whether a reader is mid-transaction with us right now.
     *
     * Guards the same invariant as the rotation-at-deactivation rule, but for
     * the OTHER way the file can change: a mode broadcast can land at any
     * moment, including between iOS's NLEN read and its message read. Set on
     * the first APDU of a session, cleared at deactivation.
     */
    private static volatile boolean inSession = false;

    /**
     * Card activations seen so far (one per first APDU). The UI polls every 150 ms and a tag read
     * lasts ~70 ms, so it reads this counter rather than isInSession() to see every bump attempt.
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

    /**
     * SNAP redirects (6A88), either role: the handshake's midpoint. The resume follows ~0.9-1.2 s
     * later in both roles (2026-11-29), so the UI aims the glow's climb at it from here.
     */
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

    /** The SNAP handshake just completed, in either role: tell the UI now, so the pop is not late. */
    static void noteHandshake() {
        handshakes++;
        postActivation();
    }

    /** Run on the main thread at every new activation and handshake (the UI's triggers); null = none. */
    public static volatile Runnable activationListener;
    /** The same, for the always-on overlay (BumpOverlay), which plays the animation over other apps. */
    static volatile Runnable overlayListener;

    private static void postActivation() {
        Runnable l = activationListener, o = overlayListener;
        if (l != null) MAIN.post(l);
        if (o != null) MAIN.post(o);
    }
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * Is an ISO-DEP transaction in flight right now?
     *
     * Read by MainActivity's duty cycle so the emit ON phase cannot raise our own reader
     * field in the middle of a handshake. The SNAP handshake spans TWO activations and
     * several hundred ms; a 500 ms ON window inside a 2.5 s cycle will eventually land on
     * one, and the result would be a torn-down session that looks exactly like the phone
     * walking away (both surface as DEACTIVATION_LINK_LOSS, reason=0).
     *
     * ⚠️ This was NOT the cause of the 2026-09-10 22:39 teardown -- there the log order was
     * answer .354 -> DEACTIVATED .391 -> setReaderMode ON .412, i.e. the emit came 21 ms
     * AFTER the link was already lost, and the phone really had moved. This guard removes
     * the confound so that reading stays clean next time.
     */
    public static boolean isInSession() {
        long now = System.currentTimeMillis();
        return inSession || now < resumeHoldUntil || now < readerHoldUntil;
    }

    /**
     * Our READER is mid-SNAP with a caught iPhone (SnapReader). A cycle re-arm would tear that
     * link down exactly as it tears down a card session, so the duty cycle defers on it too.
     */
    private static volatile long readerHoldUntil = 0;

    static void holdForReader(long ms) {
        boolean starting = ms > 0 && !isReaderSnap();
        readerHoldUntil = ms <= 0 ? 0 : System.currentTimeMillis() + ms;
        if (starting) postActivation();   // our reader caught an iPhone: start the glow now
    }

    static boolean isReaderSnap() {
        return System.currentTimeMillis() < readerHoldUntil;
    }

    /** Set when THIS activation's SELECT was the boop AID; cleared at deactivation. */
    private static volatile boolean snapActivation = false;

    /**
     * Is a real NameDrop bump (SNAP) in flight: a boop SELECT in this activation, or the gap between
     * our 6A88 redirect and the iPhone's resume? Unlike isInSession() this is FALSE for the iPhone's
     * background tag reads (NDEF SELECT, refused 6A82). The UI reads this one: on isInSession() every
     * tag read played the bump animation and offered Share / Receive Only with no NameDrop at all
     * (2026-11-28). The duty cycle keeps isInSession(), which must protect every activation.
     */
    public static boolean isSnapSession() {
        return snapActivation || System.currentTimeMillis() < resumeHoldUntil || isReaderSnap();
    }

    /**
     * The SNAP handshake is TWO activations ~1.1–1.4 s apart, and nothing of ours is "in session"
     * between them. Measured 2026-11-20 (hooked, CYCLE 500/150): an iPhone whose resume came ~1.1 s
     * after the redirect had it torn down 3/3 by our own cycle re-arm (`setReaderMode flags 0` 55 ms
     * into the activation, before our service had seen its SELECT -> "service no longer active").
     * The iPhone's first activation lands at a steady phase of our burst, so the resume lands at a
     * steady phase too: with a 650 ms period that one phone hit a re-arm every time; the other phone
     * (1.4 s resume) never did. So: our 6A88 redirect opens a hold, the resume (00 CA 01 04) closes it,
     * and the duty cycle reads it through isInSession(). Capped so a phone that walks away after the
     * redirect only costs RESUME_HOLD_MS of emission.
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
    /** Root emitter hold for a live activation; released at onDeactivated (capped, in case it never comes). */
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
            // A file is queued: we offered the share-sheet label, so we are the SENDER and the iPhone
            // should be the one listening. Look for its listener (the engine also keeps serving ours, in
            // case it connects to us instead).
            if (OutgoingFiles.hasQueued()) NameDropControl.sendConnect(lastCardPeerUuid);
            // The NFC half is done; the iPhone should open QUIC within ~1–2 s. If it does not,
            // say so loudly, so a "Waiting…" on the iPhone can be matched to the ring capture.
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
     * Answer Background Tag Reading at all, or refuse it with 6A82.
     *
     * 🔑 THE PM3 REFUSES NDEF ON PURPOSE AND WE NEVER DID. firmware/hf_namedrop.c:84:
     *
     *     // Refuse the NDEF read (6A82) so a "tag" notification cannot override
     *     // the AirDrop path.
     *     #define ND_ANSWER_NDEF     0
     *
     * The comment above this class ("So actually be a tag") was written 2026-08-05,
     * BEFORE ECP emission flipped the classification -- back then answering NDEF was
     * the only way to stop iOS re-reading the CC ~100x/s for 99 s. Since gap #1, the
     * tag answer is no longer harmless: on the HOME SCREEN, where Background Tag
     * Reading dominates, a satisfying NDEF answer lets iOS finish as a tag read and
     * never escalate to the peer flow. Observed 2026-09-10: 3 activations, all
     * D2760000850101, 0 boop, and the iPhone offering to open our URL in Chrome.
     *
     * ⚠️ Keep the default TRUE. The tag flow is the control arm that tells a
     * classification failure apart from a dead card, and a take that answers nothing
     * at all is indistinguishable on the air from a card that is not there.
     * `--ez answer_ndef false` is the experiment, not the new baseline.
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
        // Apply at once when idle, so the very next activation already reflects
        // the new policy. If a read is in flight, defer: onDeactivated applies it
        // unconditionally, so nothing is lost by waiting one session.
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
     * Set the record the NEXT activation will be served, per the current policy:
     * a fresh nonce when rotating, the pinned one when not. Called from
     * onDeactivated, from onCreate, and from an idle policy change - never while
     * a read is in flight.
     *
     * Both arms go through here on purpose. If the control merely FROZE whatever
     * random record happened to be current, the two arms would differ in their
     * history as well as their policy, and "the control was already novel when it
     * started" is exactly the kind of ambiguity that makes a null unreadable.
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
        // Print it: the take is scored on whether activations keep coming, and a
        // reader of the log has to be able to confirm each activation saw a NEW
        // record rather than take the rotation on trust. Equally, the control
        // phase has to be checkable as genuinely static.
        Probe.line("NDEF next record -> https://" + ndefUri
                + "  (" + Probe.hex(ndefFileBytes) + ")  [" + why + "]");
    }

    /** Serve READ BINARY out of whichever file is currently selected. */
    private byte[] readBinary(byte[] apdu) {
        // Default to the CC rather than erroring when no file is selected. A
        // reader that reads without selecting is out of spec, but answering it
        // can only help us progress, and 6A82 here would end the conversation
        // we are trying to have.
        // Snapshot the reference once: rotateNdefFile() swaps the array wholesale
        // at deactivation, so reading the field twice inside one READ could in
        // principle straddle a swap. One read, one file.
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
                // Refuse the whole Type-4 ladder, not just its front door: iOS asks
                // for the file directly on a re-activation it thinks it already knows.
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
        // A SELECT of the NDEF application always succeeds regardless of the
        // Step-2 ladder: the ladder exists to probe how iOS reacts to OUR AID,
        // and failing the tag read as a side effect would confound both.
        if (isSelect && isNdefAid(apdu)) {
            ndefFile = FILE_NONE;
            if (!answerNdef) {
                say("    SELECT NDEF application -> REFUSED 6A82 (answer_ndef=false)");
                return SW_FILE_NOT_FOUND;
            }
            return SW_OK;
        }

        // ---- gap #2: the com.apple.boop.SNAP transaction --------------------
        //
        // This is the answer we failed to give on 2026-08-15, when iOS selected
        // the boop AID off this device, pushed its 248-byte ServerInfo, got a
        // bare 9000 back and fell through to reading us as a tag.
        // (evidence take pixel-gap1-CLEARED-20260815-030137)
        //
        // SnapApplet returns null for anything that is not its business, so the
        // NDEF path below stays intact -- which matters, because the tag flow is
        // the control arm that tells a classification failure apart from a dead
        // card. Only enabled in mode SNAP so the pre-port behaviour remains
        // reproducible for a control take.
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
