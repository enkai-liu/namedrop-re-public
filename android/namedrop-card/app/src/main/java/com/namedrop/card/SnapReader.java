package com.namedrop.card;

import java.util.ArrayList;
import java.util.List;

/**
 * com.apple.boop.SNAP as the READER: what the Pixel does when its own poll catches an iPhone
 * that has taken the card role (2026-11-29).
 *
 * Why. After an exchange the iPhone's rapportd queues its card (HCE) session first. When our
 * frame arrives it starts that session, waiting for a reader to run SNAP at it, and our
 * always-polling reader catches it there. Until now we probed and dropped it, and the iPhone
 * looped in "Hold closer to share" for ~25 s (evidence take pixel-post-exchange-silence-20261129,
 * run 4). A caught iPhone answers the boop SELECT exactly like our own card. So we play the
 * part a real iPhone reader plays (the project notes, wire appendix):
 *
 * <pre>
 * ACTIVATION 1
 *   Rdr 00A404000E <boop AID> 00            Tag A503CE0101 9000
 *   Rdr 00CA0103 EE <our ServerInfo 238> 00  Tag <its ServerInfo> 9000
 *   Rdr 00CA0103 55 <capabilities 85> 00     Tag {1:719, 2:session} 6A88   (redirect)
 * ACTIVATION 2 (a fresh one: we close, our next cycle re-arm drops the link, the poll re-finds it)
 *   Rdr 00A404000E <boop AID> 00            Tag A503CE0101 9000
 *   Rdr 00CA0104 Lc {0:"1.1", 4:session} 00  Tag <capabilities> 9000
 * </pre>
 *
 * Our ServerInfo push is SnapBlobs.SERVERINFO (the same identity as our card: SNAP key 1 is the
 * key our _asquic cert carries, key 2 our listener UUID) with key 0 set to the current
 * CFAbsoluteTime, little-endian uint32 seconds since 2001 (checked against two iPhone pushes).
 *
 * Open, and what this exists to answer: after a READER-side handshake, which side opens QUIC?
 * We keep announcing and listening as before. The iPhone's listener UUID and SNAP key 1 are
 * logged, so a client can be built if the iPhone waits for us instead.
 *
 * Like SnapApplet this imports nothing from android.*, so tools/SnapReaderCheck.java can run it
 * on the desktop against SnapApplet (scripts/test-snap-reader.sh).
 */
public final class SnapReader {

    /** One ISO-DEP exchange. Throws on link loss. */
    public interface Link {
        byte[] transceive(byte[] apdu) throws Exception;
    }

    static final byte[] SELECT_BOOP = {
            0x00, (byte) 0xA4, 0x04, 0x00, 0x0E,
            (byte) 0xA0, 0x00, 0x00, 0x08, 0x58, 0x04, 0x4F, 0x53, 0x45, 0x2E, 0x43, 0x48, 0x2E, 0x01,
            0x00};
    private static final byte[] SELECT_RESP = {(byte) 0xA5, 0x03, (byte) 0xCE, 0x01, 0x01};
    /**
     * How long a redirect stays resumable. The iPhone (card) keeps emulation up ~1.0 s after its 6A88
     * (rapportd: "delay=0.70s, adjustedDelay=1.00s", then "Assertion timer expired" -> the resume gets
     * 6900). A real iPhone reader is back in 0.92-0.97 s. 1.5 s covers a slow re-find without
     * pretending a late one can work.
     */
    static final long RESUME_WINDOW_MS = 1500;
    private static final long CF_EPOCH_UNIX_S = 978307200L;
    private static final int TAIL_UUID_OFF = SnapIdentity.offsetIn(SnapBlobs.SI_TAIL);

    /** CBOR text items for SNAP key 1, the service label (the only difference between the two flows). */
    static final byte[] LABEL_NAMEDROP = cborText("com.apple.boop.SNAP");          // 20 B -> 238 B ServerInfo
    static final byte[] LABEL_SHARESHEET = cborText("com.apple.airdrop.sharesheet"); // 30 B -> 248 B ServerInfo

    /**
     * Offer the share-sheet flow (we SEND files) instead of NameDrop (2026-11-29). On iOS the sender is
     * the side with the share sheet up, and its label `com.apple.airdrop.sharesheet` is what told our
     * card it was about to RECEIVE (pixel-airdrop-file-receive-20261129: the iPhone, as reader, pushed
     * the 248 B ServerInfo, then connected to us and sent /Ask + /Upload). Set by OutgoingFiles while a
     * file is queued. Whether an iPhone with no share sheet up accepts this from a reader is the open
     * question this exists to answer.
     */
    public static volatile boolean offerFiles = false;

    // Pending redirect (activation 1 done, activation 2 not yet). Static: one caught iPhone at a time.
    private static int pendingSession = -1;
    private static long pendingUntil = 0;
    private static byte[] pendingCaps = null;

    // What we learned about the peer in the last activation 1.
    private static String peerUuid;
    private static String peerLabel;
    private static String peerSpkiHex;

    public enum Outcome { NOT_SNAP, REDIRECTED, RESUMED, FAILED }

    public static final class Result {
        public final Outcome outcome;
        public final List<String> log;

        Result(Outcome o, List<String> log) {
            this.outcome = o;
            this.log = log;
        }
    }

    private SnapReader() {
    }

    public static synchronized boolean resumePending(long nowMs) {
        return pendingSession >= 0 && nowMs < pendingUntil;
    }

    public static synchronized String getPeerUuid() {
        return peerUuid;
    }

    /** Test hook: forget any pending redirect. */
    static synchronized void reset() {
        pendingSession = -1;
        pendingUntil = 0;
        pendingCaps = null;
        peerUuid = peerLabel = peerSpkiHex = null;
    }

    /** Run whichever half of the handshake is due. Never throws. */
    public static synchronized Result run(Link link, long nowMs) {
        List<String> log = new ArrayList<>();
        boolean resume = pendingSession >= 0 && nowMs < pendingUntil;
        String phase = resume ? "activation 2" : "activation 1";
        String step = "SELECT";
        try {
            byte[] r = link.transceive(SELECT_BOOP);
            log.add("READER " + phase + " SELECT boop -> " + hex(r));
            if (!startsWith(r, SELECT_RESP) || !sw(r, 0x90, 0x00)) {
                log.add("READER not a SNAP card here; left alone");
                return new Result(Outcome.NOT_SNAP, log);
            }

            if (resume) {
                step = "resume";
                byte[] body = resumeBody(pendingSession);
                byte[] rr = link.transceive(apdu(0x04, body));
                log.add("READER resume session " + pendingSession + " -> " + rr.length + " B, SW "
                        + hex(tail(rr)));
                boolean ok = sw(rr, 0x90, 0x00);
                if (ok && pendingCaps != null && rr.length - 2 != pendingCaps.length) {
                    log.add("READER note: caps came back " + (rr.length - 2) + " B, we pushed "
                            + pendingCaps.length + " B");
                }
                pendingSession = -1;
                pendingCaps = null;
                log.add(ok ? "READER SNAP COMPLETE as reader, peer listener " + peerUuid
                        : "READER resume refused");
                return new Result(ok ? Outcome.RESUMED : Outcome.FAILED, log);
            }

            step = "ServerInfo";
            byte[] label = offerFiles ? LABEL_SHARESHEET : LABEL_NAMEDROP;
            byte[] si = ourServerInfo(nowMs, label);
            byte[] r2 = link.transceive(apdu(0x03, si));
            log.add("READER pushed ServerInfo (" + si.length + " B) -> " + (r2.length - 2) + " B, SW "
                    + hex(tail(r2)));
            if (!sw(r2, 0x90, 0x00) || r2.length < 150) {
                log.add("READER ServerInfo refused");
                return new Result(Outcome.FAILED, log);
            }
            scrape(r2);
            log.add("READER peer ServerInfo: label=" + peerLabel + " listener=" + peerUuid
                    + " spki=" + (peerSpkiHex == null ? "?" : peerSpkiHex.substring(0, Math.min(32, peerSpkiHex.length())) + "..."));

            step = "capabilities";
            byte[] caps = caps(label);
            byte[] r3 = link.transceive(apdu(0x03, caps));
            log.add("READER pushed capabilities (" + caps.length + " B) -> " + hex(r3));
            if (!sw(r3, 0x6A, 0x88)) {
                log.add("READER no redirect (expected 6A88)");
                return new Result(Outcome.FAILED, log);
            }
            int session = sessionFrom(r3);
            if (session < 0) {
                log.add("READER redirect without a parseable session id");
                return new Result(Outcome.FAILED, log);
            }
            pendingSession = session;
            pendingCaps = caps;
            pendingUntil = nowMs + RESUME_WINDOW_MS;
            log.add("READER redirect, session " + session + "; waiting for the next activation (<= "
                    + RESUME_WINDOW_MS + " ms)");
            return new Result(Outcome.REDIRECTED, log);
        } catch (Exception e) {
            log.add("READER " + phase + " " + step + " THREW: " + e);
            return new Result(Outcome.FAILED, log);
        }
    }

    // ---- encoding ----------------------------------------------------------------------

    static byte[] ourServerInfo(long nowMs) {
        return ourServerInfo(nowMs, LABEL_NAMEDROP);
    }

    /**
     * SI_HEAD + label + SI_TAIL (the same splice our card makes when it echoes a reader). With the
     * NameDrop label this is byte-identical to SnapBlobs.SERVERINFO (scripts/test-snap-reader.sh).
     */
    static byte[] ourServerInfo(long nowMs, byte[] label) {
        int hl = SnapBlobs.SI_HEAD.length, base = hl + label.length;
        byte[] si = new byte[base + SnapBlobs.SI_TAIL.length];
        System.arraycopy(SnapBlobs.SI_HEAD, 0, si, 0, hl);
        System.arraycopy(label, 0, si, hl, label.length);
        System.arraycopy(SnapBlobs.SI_TAIL, 0, si, base, SnapBlobs.SI_TAIL.length);
        // Key 2: fresh per handshake when SnapIdentity.rotate is on (see SnapIdentity).
        System.arraycopy(SnapIdentity.forHandshake(), 0, si, base + TAIL_UUID_OFF, 16);
        long cf = nowMs / 1000 - CF_EPOCH_UNIX_S;
        for (int i = 0; i < 4; i++) {
            si[base + SnapBlobs.SI_TAIL_TS_OFF + i] = (byte) (cf >>> (8 * i));
        }
        return si;
    }

    /** The capabilities push for a label: CAPS with its key-1 label swapped (85 B NameDrop, 95 B share sheet). */
    static byte[] caps(byte[] label) {
        int hl = SnapBlobs.SI_HEAD.length;
        int rest = hl + LABEL_NAMEDROP.length;
        byte[] out = new byte[hl + label.length + SnapBlobs.CAPS.length - rest];
        System.arraycopy(SnapBlobs.CAPS, 0, out, 0, hl);
        System.arraycopy(label, 0, out, hl, label.length);
        System.arraycopy(SnapBlobs.CAPS, rest, out, hl + label.length, SnapBlobs.CAPS.length - rest);
        return out;
    }

    static byte[] cborText(String s) {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int h = b.length < 24 ? 1 : 2;
        byte[] out = new byte[h + b.length];
        if (h == 1) {
            out[0] = (byte) (0x60 | b.length);
        } else {
            out[0] = 0x78;
            out[1] = (byte) b.length;
        }
        System.arraycopy(b, 0, out, h, b.length);
        return out;
    }

    public static synchronized String getPeerLabel() {
        return peerLabel;
    }

    /** 00 CA 01 p2 Lc body 00 */
    private static byte[] apdu(int p2, byte[] body) {
        byte[] a = new byte[5 + body.length + 1];
        a[0] = 0x00;
        a[1] = (byte) 0xCA;
        a[2] = 0x01;
        a[3] = (byte) p2;
        a[4] = (byte) body.length;
        System.arraycopy(body, 0, a, 5, body.length);
        a[a.length - 1] = 0x00;
        return a;
    }

    /** {0:"1.1", 4:session} = A2 00 63 312E31 04 <uint> */
    static byte[] resumeBody(int session) {
        byte[] head = {(byte) 0xA2, 0x00, 0x63, 0x31, 0x2E, 0x31, 0x04};
        byte[] n = cborUint(session);
        byte[] out = new byte[head.length + n.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(n, 0, out, head.length, n.length);
        return out;
    }

    private static byte[] cborUint(int v) {
        if (v < 24) return new byte[]{(byte) v};
        if (v < 0x100) return new byte[]{0x18, (byte) v};
        if (v < 0x10000) return new byte[]{0x19, (byte) (v >> 8), (byte) v};
        return new byte[]{0x1A, (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    /** The redirect body is a CBOR map; key 2 is the session id. Returns -1 if absent. */
    static int sessionFrom(byte[] r) {
        int n = r.length - 2;
        if (n < 1 || (r[0] & 0xE0) != 0xA0) return -1;
        int pairs = r[0] & 0x1F;
        int[] pos = {1};
        for (int p = 0; p < pairs && pos[0] < n; p++) {
            long k = readUint(r, pos, n);
            long v = readUint(r, pos, n);
            if (k < 0 || v < 0) return -1;
            if (k == 2) return (int) v;
        }
        return -1;
    }

    private static long readUint(byte[] b, int[] pos, int n) {
        if (pos[0] >= n) return -1;
        int ib = b[pos[0]++] & 0xFF;
        if ((ib >> 5) != 0) return -1;
        int ai = ib & 0x1F;
        int len = ai < 24 ? 0 : ai == 24 ? 1 : ai == 25 ? 2 : ai == 26 ? 4 : -1;
        if (len < 0 || pos[0] + len > n) return -1;
        if (len == 0) return ai;
        long v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | (b[pos[0]++] & 0xFF);
        return v;
    }

    /** Pull label, listener UUID and SNAP key 1 out of the card's ServerInfo (best effort). */
    private static void scrape(byte[] r) {
        peerUuid = peerLabel = peerSpkiHex = null;
        int n = r.length - 2;
        // label: A4 00 63 312E31 01 <text>
        if (n > 8 && (r[7] & 0xE0) == 0x60) {
            int len = r[7] & 0x1F;
            int off = 8;
            if (len == 24) {
                len = r[8] & 0xFF;
                off = 9;
            }
            if (off + len <= n) peerLabel = new String(r, off, len, java.nio.charset.StandardCharsets.US_ASCII);
        }
        // key 3 map: A6 00 44 <ts4> 01 58 5B <spki91> 02 50 <uuid16>
        for (int a = 0; a + 3 < n; a++) {
            if ((r[a] & 0xFF) == 0xA6 && r[a + 1] == 0x00 && (r[a + 2] & 0xFF) == 0x44) {
                if (a + 103 + 16 <= n && r[a + 7] == 0x01 && (r[a + 8] & 0xFF) == 0x58
                        && (r[a + 9] & 0xFF) == 0x5B) {
                    peerSpkiHex = hex(slice(r, a + 10, 91));
                    if (r[a + 101] == 0x02 && (r[a + 102] & 0xFF) == 0x50) {
                        peerUuid = uuid(slice(r, a + 103, 16));
                    }
                }
                break;
            }
        }
    }

    // ---- helpers -----------------------------------------------------------------------

    private static boolean sw(byte[] r, int a, int b) {
        return r != null && r.length >= 2 && (r[r.length - 2] & 0xFF) == a && (r[r.length - 1] & 0xFF) == b;
    }

    private static byte[] tail(byte[] r) {
        return r.length < 2 ? r : slice(r, r.length - 2, 2);
    }

    private static boolean startsWith(byte[] r, byte[] p) {
        if (r == null || r.length < p.length) return false;
        for (int i = 0; i < p.length; i++) if (r[i] != p[i]) return false;
        return true;
    }

    private static byte[] slice(byte[] s, int off, int len) {
        byte[] o = new byte[len];
        System.arraycopy(s, off, o, 0, len);
        return o;
    }

    private static String uuid(byte[] u) {
        String h = hex(u).toLowerCase();
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-"
                + h.substring(16, 20) + "-" + h.substring(20);
    }

    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.toString();
    }
}
