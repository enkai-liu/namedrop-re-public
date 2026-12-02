package com.namedrop.card;

import java.util.ArrayList;
import java.util.List;

/**
 * Desktop check for {@link SnapReader}: run the reader against our own {@link SnapApplet}
 * (the card the iPhone has completed SNAP with dozens of times), plus the exact reader APDUs
 * a real iPhone sent us. Lives in tools/ so it never ships. Driven by scripts/test-snap-reader.sh.
 */
public final class SnapReaderCheck {

    static int pass = 0, fail = 0;

    static void check(boolean ok, String what) {
        if (ok) pass++; else fail++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    static byte[] h(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    /** Key 2 (the 16 bytes after `02 50` in key 3's map) of a ServerInfo starting at `off`, as a UUID string. */
    static String keyTwo(byte[] b, int off) {
        for (int i = off; i + 3 < b.length; i++) {
            if ((b[i] & 0xFF) == 0xA6 && b[i + 1] == 0 && (b[i + 2] & 0xFF) == 0x44) {
                String hx = SnapReader.hex(java.util.Arrays.copyOfRange(b, i + 103, i + 119)).toLowerCase();
                return hx.substring(0, 8) + "-" + hx.substring(8, 12) + "-" + hx.substring(12, 16) + "-"
                        + hx.substring(16, 20) + "-" + hx.substring(20);
            }
        }
        return "?";
    }

    /** The card, with a record of every APDU it was sent. */
    static final class Card implements SnapReader.Link {
        final SnapApplet applet = new SnapApplet();
        final List<byte[]> sent = new ArrayList<>();
        final List<byte[]> answered = new ArrayList<>();
        int throwAt = -1;

        public byte[] transceive(byte[] apdu) throws Exception {
            if (sent.size() == throwAt) throw new java.io.IOException("Tag was lost.");
            sent.add(apdu);
            SnapApplet.Result r = applet.dispatch(apdu);
            byte[] out = r == null ? h("6A82") : r.response;
            answered.add(out);
            return out;
        }
    }

    public static void main(String[] a) {
        long t0 = 1795977000_000L;  // 2026-11-29 ~13:30 EST

        System.out.println("APDUs byte-identical to a real iPhone reader (2026-11-29 13:30:21 trace):");
        check(SnapReader.hex(SnapReader.SELECT_BOOP).equals("00A404000EA000000858044F53452E43482E0100"),
                "SELECT == iPhone APDU #3");
        check(SnapReader.hex(SnapReader.resumeBody(0x5aa5)).equals("A20063312E3104195AA5"),
                "resume body == iPhone APDU #7 body");
        byte[] si = SnapReader.ourServerInfo(t0);
        check(si.length == 238, "ServerInfo push is 238 B (com.apple.boop.SNAP label)");
        long cf = (si[SnapBlobs.SI_TS_OFFSET] & 0xFFL) | (si[SnapBlobs.SI_TS_OFFSET + 1] & 0xFFL) << 8
                | (si[SnapBlobs.SI_TS_OFFSET + 2] & 0xFFL) << 16 | (si[SnapBlobs.SI_TS_OFFSET + 3] & 0xFFL) << 24;
        check(cf == 817669800L, "key 0 = CFAbsoluteTime LE (" + cf + ")");

        System.out.println("Session-id parsing:");
        check(SnapReader.sessionFrom(h("A2011902CF02195AA56A88")) == 0x5aa5, "uint16 session");
        check(SnapReader.sessionFrom(h("A2011902CF02076A88")) == 7, "inline session");
        check(SnapReader.sessionFrom(h("A2011902CF021A000100006A88")) == 0x10000, "uint32 session");
        check(SnapReader.sessionFrom(h("A1011902CF6A88")) == -1, "no key 2 -> -1");

        System.out.println("Full handshake against SnapApplet:");
        SnapReader.reset();
        Card c1 = new Card();
        SnapReader.Result r1 = SnapReader.run(c1, t0);
        r1.log.forEach(s -> System.out.println("      " + s));
        check(r1.outcome == SnapReader.Outcome.REDIRECTED, "activation 1 -> REDIRECTED");
        check(c1.sent.size() == 3, "activation 1 = 3 APDUs");
        check(SnapReader.hex(c1.sent.get(2)).equals("00CA010355" + SnapReader.hex(SnapBlobs.CAPS) + "00"),
                "caps APDU == iPhone APDU #5");
        check(SnapBlobs.LISTENER_UUID.equals(SnapReader.getPeerUuid()), "scraped the card's listener UUID");
        byte[] echo = c1.answered.get(1);
        check(echo[SnapBlobs.SI_TS_OFFSET] == si[SnapBlobs.SI_TS_OFFSET]
                && echo[SnapBlobs.SI_TS_OFFSET + 3] == si[SnapBlobs.SI_TS_OFFSET + 3], "card echoed our CFAbsoluteTime");
        check(SnapReader.resumePending(t0 + 1200), "resume pending at +1.2 s");

        Card c2 = new Card();   // activation 2: a fresh activation of the same card
        c2.applet.dispatch(c1.sent.get(2));   // carry its captured caps across, as the service object does
        SnapReader.Result r2 = SnapReader.run(c2, t0 + 1200);
        r2.log.forEach(s -> System.out.println("      " + s));
        check(r2.outcome == SnapReader.Outcome.RESUMED, "activation 2 -> RESUMED");
        check(SnapReader.hex(c2.sent.get(1)).equals("00CA01040AA20063312E3104195AA500"),
                "resume APDU == iPhone APDU #7");
        check(SnapReader.hex(c2.answered.get(1)).equals(SnapReader.hex(SnapBlobs.CAPS) + "9000"),
                "card returned our caps verbatim");
        check(!SnapReader.resumePending(t0 + 1300), "nothing pending after resume");

        System.out.println("Edges:");
        SnapReader.reset();
        SnapReader.run(new Card(), t0);
        check(!SnapReader.resumePending(t0 + SnapReader.RESUME_WINDOW_MS + 1), "redirect expires after the window");
        Card c3 = new Card();
        SnapReader.Result r3 = SnapReader.run(c3, t0 + SnapReader.RESUME_WINDOW_MS + 1);
        check(r3.outcome == SnapReader.Outcome.REDIRECTED && c3.sent.size() == 3, "expired -> starts over at activation 1");

        SnapReader.reset();
        SnapReader.Result r4 = SnapReader.run(apdu -> h("6A82"), t0);
        check(r4.outcome == SnapReader.Outcome.NOT_SNAP, "6A82 to SELECT -> NOT_SNAP");

        SnapReader.reset();
        Card c5 = new Card();
        c5.throwAt = 1;
        SnapReader.Result r5 = SnapReader.run(c5, t0);
        check(r5.outcome == SnapReader.Outcome.FAILED && !SnapReader.resumePending(t0 + 10), "link lost mid-ServerInfo -> FAILED, nothing pending");

        System.out.println("Fresh listener UUID per handshake (SnapIdentity.rotate):");
        SnapReader.reset();
        List<String> handed = new ArrayList<>();
        SnapIdentity.onNew = handed::add;
        SnapIdentity.rotate = true;
        Card r1c = new Card();
        SnapReader.run(r1c, t0);
        String readerUuid = keyTwo(r1c.sent.get(1), 5);        // our push, after the 5-byte APDU header
        String cardUuid = keyTwo(r1c.answered.get(1), 0);      // the card's ServerInfo reply
        check(handed.size() == 2 && handed.get(0).equals(readerUuid) && handed.get(1).equals(cardUuid),
                "one notification per handout, in order (reader push, then card reply)");
        check(!readerUuid.equals(cardUuid) && !readerUuid.equals(SnapBlobs.LISTENER_UUID)
                && !cardUuid.equals(SnapBlobs.LISTENER_UUID), "both fresh, both distinct from the fixed UUID");
        check(readerUuid.charAt(14) == '4' && cardUuid.charAt(14) == '4', "RFC 4122 v4, like iOS");
        check(cardUuid.equals(SnapReader.getPeerUuid()), "the scrape reads the card's fresh UUID back");
        check(cardUuid.equals(SnapIdentity.current()), "SnapIdentity.current() = the last one handed out");
        SnapReader.reset();
        Card r2c = new Card();
        SnapReader.run(r2c, t0);
        check(!keyTwo(r2c.answered.get(1), 0).equals(cardUuid), "the next handshake gets another");
        SnapIdentity.reset();
        SnapIdentity.onNew = null;
        Card r3c = new Card();
        SnapReader.reset();
        SnapReader.run(r3c, t0);
        check(keyTwo(r3c.answered.get(1), 0).equals(SnapBlobs.LISTENER_UUID), "reset() -> the fixed UUID again");


        System.out.println("Share-sheet flavour (we SEND a file; SnapReader.offerFiles):");
        // A real iPhone's share-sheet push to our card, 2026-11-29 19:50
        // (evidence take pixel-airdrop-file-receive-20261129pixel-1950-upload-400.log): the first 52 B
        // (label + the fixed part of key 2, up to key 3's map) and its whole 95 B capabilities push.
        byte[] realSiHead = h("A40063312E3101781C636F6D2E6170706C652E61697264726F702E736861726573686565740281A20067426F6E6A6F7572010003");
        byte[] realCaps = h("A40063312E3101781C636F6D2E6170706C652E61697264726F702E73686172657368656574028003A305027252504B6E6F776E4964656E746974794B657900781D5250537570706F7274734170706C69636174696F6E4C6162656C4B657901");
        byte[] nd = SnapReader.ourServerInfo(t0, SnapReader.LABEL_NAMEDROP);
        byte[] fixed = SnapBlobs.SERVERINFO.clone();
        System.arraycopy(nd, SnapBlobs.SI_TS_OFFSET, fixed, SnapBlobs.SI_TS_OFFSET, 4);
        check(java.util.Arrays.equals(nd, fixed), "NameDrop splice == SnapBlobs.SERVERINFO (bar key 0)");
        check(java.util.Arrays.equals(SnapReader.caps(SnapReader.LABEL_NAMEDROP), SnapBlobs.CAPS), "NameDrop caps == SnapBlobs.CAPS");
        byte[] ss = SnapReader.ourServerInfo(t0, SnapReader.LABEL_SHARESHEET);
        check(ss.length == 248, "share-sheet ServerInfo is 248 B (" + ss.length + ")");
        check(java.util.Arrays.equals(java.util.Arrays.copyOf(ss, realSiHead.length), realSiHead),
                "its first " + realSiHead.length + " B match a real iPhone's share-sheet push");
        check(java.util.Arrays.equals(SnapReader.caps(SnapReader.LABEL_SHARESHEET), realCaps),
                "share-sheet caps (95 B) byte-identical to the real iPhone's");
        long cfSs = (ss[SnapBlobs.SI_TS_OFFSET + 10] & 0xFFL) | (ss[SnapBlobs.SI_TS_OFFSET + 11] & 0xFFL) << 8
                | (ss[SnapBlobs.SI_TS_OFFSET + 12] & 0xFFL) << 16 | (ss[SnapBlobs.SI_TS_OFFSET + 13] & 0xFFL) << 24;
        check(cfSs == 817669800L, "key 0 timestamp moved with the longer label (" + cfSs + ")");
        check(keyTwo(ss, 0).equals(SnapBlobs.LISTENER_UUID), "key 2 = our listener UUID at its shifted offset");

        SnapReader.reset();
        SnapReader.offerFiles = true;
        Card sc = new Card();
        SnapReader.Result s1 = SnapReader.run(sc, t0);
        check(s1.outcome == SnapReader.Outcome.REDIRECTED, "share-sheet activation 1 -> REDIRECTED");
        check(sc.sent.get(1).length == 5 + 248 + 1 && (sc.sent.get(1)[4] & 0xFF) == 248, "pushed 00CA0103 F8 <248 B> 00");
        check(sc.answered.get(1).length == 248 + 2, "our card (echoing) answers 248 B");
        check("com.apple.airdrop.sharesheet".equals(SnapReader.getPeerLabel()), "card echoed the share-sheet label");
        check(SnapReader.hex(sc.sent.get(2)).equals("00CA01035F" + SnapReader.hex(realCaps) + "00"),
                "caps push = the real iPhone's APDU, byte for byte");
        Card sc2 = new Card();
        sc2.applet.dispatch(sc.sent.get(0));
        sc2.applet.dispatch(sc.sent.get(2));   // the card remembers the reader's caps across activations
        SnapReader.Result s2 = SnapReader.run(sc2, t0 + 1000);
        check(s2.outcome == SnapReader.Outcome.RESUMED, "share-sheet activation 2 -> RESUMED");
        SnapReader.offerFiles = false;
        SnapReader.reset();

        System.out.println("Card forced to the share-sheet label (SnapApplet.offerLabel):");
        Card fc = new Card();
        SnapReader.run(fc, t0);   // a NameDrop reader
        check(fc.answered.get(1).length == 238 + 2, "offerLabel null: a NameDrop push gets 238 B (echo)");
        SnapReader.reset();
        SnapApplet.offerLabel = SnapReader.LABEL_SHARESHEET;
        Card fc2 = new Card();
        SnapReader.run(fc2, t0);
        byte[] fa = fc2.answered.get(1);
        check(fa.length == 248 + 2 && new String(fa, 9, 28, java.nio.charset.StandardCharsets.US_ASCII)
                .equals("com.apple.airdrop.sharesheet"), "offerLabel set: the same push gets 248 B, share-sheet label");
        check("com.apple.airdrop.sharesheet".equals(SnapReader.getPeerLabel()), "the reader scrapes that label");
        SnapApplet.offerLabel = null;
        SnapReader.reset();


        System.out.println("Card refuses a NameDrop push while a file is queued (SnapApplet.refuseNameDrop):");
        SnapApplet.refuseNameDrop = true;
        Card rc = new Card();
        SnapReader.Result rr = SnapReader.run(rc, t0);   // a NameDrop reader (an iPhone on its home screen)
        check(rr.outcome == SnapReader.Outcome.FAILED && SnapReader.hex(rc.answered.get(1)).equals("6A82"),
                "NameDrop ServerInfo push -> 6A82, handshake stops (no contact exchange)");
        check(SnapReader.hex(rc.answered.get(0)).equals("A503CE01019000"), "the boop SELECT itself is still answered");
        SnapReader.reset();
        SnapReader.offerFiles = true;
        Card rc2 = new Card();
        SnapReader.Result rr2 = SnapReader.run(rc2, t0);   // a share-sheet reader (the 21:10 send)
        check(rr2.outcome == SnapReader.Outcome.REDIRECTED && rc2.answered.get(1).length == 250,
                "share-sheet push still answered (248 B) -> redirect");
        SnapReader.offerFiles = false;
        SnapApplet.refuseNameDrop = false;
        SnapReader.reset();

        System.out.println(pass + "/" + (pass + fail) + " checks passed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
