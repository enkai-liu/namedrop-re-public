package com.namedrop.card.root;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

/**
 * Raise / drop the Pixel's AWDL link (mosey0) through Google's IMoseyService, as root.
 *
 * The in-app copy of android/mosey-start/MoseyStart.java (the CLI that proved it, 2026-11-15); the
 * wire layout and the replayed config are documented there and in
 * evidence take mosey-start-capture. The link lives exactly as long as this process holds the
 * Binder token passed to start(), so the engine holds one MoseyLink for its whole life.
 */
final class MoseyLink {
    static final String DESC = "com.google.android.moseyservice.IMoseyService";
    /** Captured from Google's app with Frida and replayed verbatim (a radio-tuning proto, nothing per-peer). */
    static final String CONFIG_HEX =
            "080110d028300142060000000000004802500a580a600a6802700480010a9001804098018040a00110a80120b00120b80140c00180808008c80101";
    static final int[] CHANNELS = {149};
    static final String COUNTRY = "CA";

    private final Binder token = new Binder();
    private IBinder svc;

    interface Body { void write(Parcel p); }

    private static IBinder service() throws Exception {
        // mosey_server is a `disabled oneshot` init service that exits once idle; getService() finds
        // nothing between sessions, waitForDeclaredService() starts it and blocks until it registers.
        Class<?> sm = Class.forName("android.os.ServiceManager");
        String name = DESC + "/default";
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, name);
        if (b == null) b = (IBinder) sm.getMethod("waitForDeclaredService", String.class).invoke(null, name);
        if (b == null) throw new IllegalStateException(name + " not declared / did not start");
        return b;
    }

    private void call(int code, Body body) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            if (body != null) {
                d.writeInt(1);                       // non-null typed object
                int start = d.dataPosition();
                d.writeInt(0);                       // size placeholder
                body.write(d);
                int end = d.dataPosition();
                d.setDataPosition(start);
                d.writeInt(end - start);
                d.setDataPosition(end);
            }
            svc.transact(code, d, r, 0);
            r.readException();
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    void start() throws Exception {
        svc = service();
        byte[] cfg = new byte[CONFIG_HEX.length() / 2];
        for (int i = 0; i < cfg.length; i++) cfg[i] = (byte) Integer.parseInt(CONFIG_HEX.substring(2 * i, 2 * i + 2), 16);
        // Google sends update(country, empty) immediately before start; do the same.
        call(3, p -> { p.writeString(COUNTRY); p.writeByteArray(new byte[0]); });
        try {
            call(1, p -> {
                p.writeIntArray(CHANNELS);
                p.writeStrongBinder(token);
                p.writeInt(Integer.MAX_VALUE);
                p.writeByteArray(cfg);
            });
        } catch (NullPointerException e) {
            // mosey_server answers a failed radio bring-up ("Start mosey returned null", e.g.
            // init_driver / if_up: No such device for wonder0) with a bare remote NPE. Seen
            // 2026-11-25 with the Wi-Fi hotspot on: the SoftAP holds the radio.
            throw new IllegalStateException("mosey could not raise the AWDL radio (is the Wi-Fi hotspot on?"
                    + " logcat -s mosey_daemon says why)", e);
        }
    }

    void stop() {
        if (svc == null) return;
        try {
            call(2, p -> { });
        } catch (Exception e) {
            Engine.emit("WARN", "mosey stop failed: " + e);
        }
    }
}
