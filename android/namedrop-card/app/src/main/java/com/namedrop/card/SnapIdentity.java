package com.namedrop.card;

import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Our SNAP key-2 `bonjourListenerUUID`: the `_asquic._udp` instance an iPhone resolves after a bump.
 * Fixed (SnapBlobs.LISTENER_UUID) unless `rotate` is on; then EVERY handshake gets a fresh one
 * (2026-11-29).
 *
 * Why. With one UUID forever, an iPhone that had just exchanged with us still held our SRV/AAAA in its
 * mDNS cache. On the next bump it "resolved" us in 0.010 s, before its AWDL path to us was back up,
 * got `No network route`, gave up after 2 s and sat on "Waiting…" (evidence take pixel-post-exchange-
 * silence-20261129/, run 8). A live resolve takes ~0.6 s and lands on awdl0. iOS never meets this
 * because its own instance UUID and SRV host are new per bump. So we do the same, and the engine
 * announces a UUID only from the handshake that handed it out: an iPhone that had already left our
 * link cannot have cached it, so its lookup must go live.
 *
 * Kept free of android.* so SnapApplet/SnapReader stay desktop-testable. Rotation is off by default,
 * which keeps scripts/test-snap-applet.py byte-identical; NameDropControl turns it on while the engine
 * runs and sets `onNew` to tell the engine what to announce.
 */
public final class SnapIdentity {

    public static volatile boolean rotate = false;
    /** Called (from the NFC thread: must only enqueue) with each new UUID as it is handed out. */
    public static volatile Consumer<String> onNew;

    private static final byte[] FIXED = bytes(UUID.fromString(SnapBlobs.LISTENER_UUID));
    private static byte[] current = FIXED;
    private static UUID next = UUID.randomUUID();   // pre-drawn: the first draw seeds SecureRandom

    private SnapIdentity() {
    }

    /** The UUID for a handshake that is handing out our ServerInfo now. */
    public static byte[] forHandshake() {
        byte[] u;
        String s = null;
        synchronized (SnapIdentity.class) {
            if (!rotate) return current = FIXED;
            UUID use = next;
            next = UUID.randomUUID();
            current = u = bytes(use);
            s = use.toString();
        }
        Consumer<String> cb = onNew;
        if (cb != null) cb.accept(s);
        return u;
    }

    public static synchronized String current() {
        ByteBuffer b = ByteBuffer.wrap(current);
        return new UUID(b.getLong(), b.getLong()).toString();
    }

    /** Back to the fixed identity (rotation off). */
    public static synchronized void reset() {
        rotate = false;
        current = FIXED;
    }

    static byte[] bytes(UUID u) {
        return ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    /** Index of the fixed UUID's 16 bytes inside a blob (ServerInfo key 3, key 2), or -1. */
    static int offsetIn(byte[] blob) {
        outer:
        for (int i = 0; i + 16 <= blob.length; i++) {
            for (int j = 0; j < 16; j++) if (blob[i + j] != FIXED[j]) continue outer;
            return i;
        }
        return -1;
    }
}
