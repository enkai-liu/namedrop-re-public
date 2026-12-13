package com.namedrop.card;

import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Our SNAP key-2 `bonjourListenerUUID`: the `_asquic._udp` instance an iPhone resolves after a
 * bump. Fixed (SnapBlobs.LISTENER_UUID) unless `rotate` is on; then every handshake gets a new one.
 *
 * With a fixed UUID, an iPhone that had just exchanged with us still had our records cached, so it
 * "resolved" us instantly before its link was back up, and failed. iOS uses a new UUID per bump,
 * and so do we, announcing it only from the handshake that handed it out.
 *
 * No android.* imports, so SnapApplet/SnapReader stay desktop-testable. Rotation is off by default
 * (the replay tests need fixed output); NameDropControl turns it on and sets `onNew`.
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
