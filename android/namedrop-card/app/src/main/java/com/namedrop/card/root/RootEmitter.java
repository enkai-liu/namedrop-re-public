package com.namedrop.card.root;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;

import java.util.Random;

/**
 * The ECP emit cycle, driven from the root Engine instead of the app's Activity (always-on step 1,
 * the project notes).
 *
 * Why root: NfcService.setReaderMode lets a caller in the background through only if
 * `NfcInjector.isPrivileged(uid)` (uid 0, 1000 or 1027), WRITE_SECURE_SETTINGS, or systemui. A
 * privileged caller is never registered for the background callback, so its reader mode is not
 * reset when our app leaves the foreground. Everything else is what EcpEmitter's CYCLE arm does:
 * flags NFC_A | POLLING_DISABLE | SKIP_NDEF_CHECK | NO_PLATFORM_SOUNDS, one annotation (the vendor
 * slot suppresses it), a fresh `c0ff`-sentinel NameDrop payload per burst, N NameDrop bursts per
 * AirDrop burst, reader mode cleared between bursts.
 *
 * The call is a raw INfcAdapter transaction, the way MoseyLink drives IMoseyService: the AIDL
 * classes are hidden, but their parcel layout and transaction code are readable at runtime.
 * Checked against NFC APEX 372038780 (dexdump):
 *   setReaderMode(IBinder token, IAppCallback cb, int flags, Bundle extras, String pkg)
 *
 * The package name must pass AppOpsManager.checkPackage(callingUid, pkg). For uid 0 that is "root".
 *
 * Re-arm rule (project notes): never re-arm between a 6A88 and its resume, nor during a live ISO-DEP
 * session. The card runs in the app process, so the app tells us with `hold <ms>` on stdin;
 * {@link #holdFor} is what that calls. A hold also covers a screen-gate clear: that is a
 * reconfiguration too, but a hold is at most 2 s, and the screen going off ends the bump anyway.
 */
public final class RootEmitter {
    static final String DESC = "android.nfc.INfcAdapter";

    static final int FLAG_READER_NFC_A = 0x1;
    static final int FLAG_READER_SKIP_NDEF_CHECK = 0x80;
    static final int FLAG_READER_NO_PLATFORM_SOUNDS = 0x100;
    static final int FLAG_POLLING_DISABLE = 0x1000;
    static final int FLAGS = FLAG_READER_NFC_A | FLAG_POLLING_DISABLE
            | FLAG_READER_SKIP_NDEF_CHECK | FLAG_READER_NO_PLATFORM_SOUNDS;

    static final String EXTRA_ANNOTATION = "android.nfc.extra.READER_TECH_A_POLLING_LOOP_ANNOTATION";
    static final String NAMEDROP_HEADER = "6a02890500010001";
    static final String SENTINEL = "c0ff";
    static final String FRAME_AIRDROP = "6a02890500010000000000000000";

    /** uid 0's package for AppOps. Overridable for the probe: `-Dnamedrop.pkg=com.android.shell`. */
    static final String PKG = System.getProperty("namedrop.pkg", "root");

    public interface Log { void line(String tag, String detail); }

    private final Log log;
    private final IBinder token = new Binder();
    /**
     * Stands in for IAppCallback. A tag discovered under our reader mode is delivered here
     * (onTagDiscovered is oneway); we ignore it. A real Binder rather than null, so the service never
     * has a null callback to dereference.
     */
    private final Binder callback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            tagsSeen++;
            return true;
        }
    };
    private IBinder nfc;
    private int code = -1;

    private final Random rng = new Random();
    private volatile int onMs = 500, offMs = 2000, ndPerAd = 3;
    private volatile long holdUntil = 0;
    private volatile boolean running = false;
    private Thread thread;
    volatile long bursts = 0, deferrals = 0, tagsSeen = 0;

    public RootEmitter(Log log) {
        this.log = log;
    }

    /** Resolve the NFC binder and the transaction code. Throws with a readable reason. */
    void connect() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        nfc = (IBinder) sm.getMethod("getService", String.class).invoke(null, "nfc");
        if (nfc == null) throw new IllegalStateException("no 'nfc' service");
        java.lang.reflect.Field f = Class.forName(DESC + "$Stub").getDeclaredField("TRANSACTION_setReaderMode");
        f.setAccessible(true);
        code = f.getInt(null);
    }

    private void setReaderMode(int flags, byte[] annotation) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeStrongBinder(token);
            d.writeStrongBinder(flags == 0 ? null : callback);   // disableReaderMode passes null
            d.writeInt(flags);
            if (annotation == null) {
                d.writeInt(0);                                   // null Bundle
            } else {
                Bundle b = new Bundle();
                b.putByteArray(EXTRA_ANNOTATION, annotation);
                d.writeInt(1);
                b.writeToParcel(d, 0);
            }
            d.writeString(PKG);
            nfc.transact(code, d, r, 0);
            r.readException();
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    public synchronized void setCycle(int on, int off) {
        onMs = on;
        offMs = off;
        log.line("EMITTER", "cycle on=" + on + "ms off=" + off + "ms");
    }

    /** Defer re-arms until now + ms (0 clears). Called from the Engine's stdin reader. */
    public void holdFor(long ms) {
        holdUntil = ms <= 0 ? 0 : System.currentTimeMillis() + ms;
    }

    private boolean held() {
        return System.currentTimeMillis() < holdUntil;
    }

    // ---- screen gate (the project notes) ---------------------------------------------
    // NfcService applies reader mode only at screen state 8 (on + unlocked). Below 8, a reader mode
    // that is still SET makes the tech mask 0 and host routing false: discovery is off, so the Pixel
    // is no card at all and Wallet cannot pay. So: emit only while interactive and not keyguard-locked,
    // and clear reader mode the moment that stops being true.
    private Object power, window;
    private java.lang.reflect.Method isInteractive, isKeyguardLocked;
    private boolean gateBroken = false;
    private volatile String lastGate = "";

    private static Object iface(String svc, String stub) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, svc);
        if (b == null) throw new IllegalStateException("no '" + svc + "' service");
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    /** True when emitting is safe: screen on and keyguard not showing. Fails closed. */
    boolean screenOk() {
        if (gateBroken) return false;
        try {
            if (power == null) {
                power = iface("power", "android.os.IPowerManager$Stub");
                isInteractive = power.getClass().getMethod("isInteractive");
                window = iface("window", "android.view.IWindowManager$Stub");
                isKeyguardLocked = window.getClass().getMethod("isKeyguardLocked");
            }
            boolean on = (Boolean) isInteractive.invoke(power);
            boolean locked = (Boolean) isKeyguardLocked.invoke(window);
            String g = on && !locked ? "on+unlocked" : (on ? "on+locked" : "off");
            if (!g.equals(lastGate)) {
                log.line("EMITTER", "screen " + g + (g.equals("on+unlocked") ? " -> emitting" : " -> paused, reader mode cleared"));
                lastGate = g;
            }
            return on && !locked;
        } catch (Exception e) {
            gateBroken = true;
            log.line("EMITTER_ERROR", "screen gate unavailable (" + e + ") -- not emitting, so Wallet stays safe");
            return false;
        }
    }

    static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private String nextNamedrop() {
        StringBuilder sb = new StringBuilder(NAMEDROP_HEADER).append(SENTINEL);
        for (int i = 0; i < 4; i++) sb.append(String.format("%02x", rng.nextInt(256)));
        return sb.toString();
    }

    public synchronized void start() throws Exception {
        if (running) return;
        if (nfc == null) connect();
        running = true;
        thread = new Thread(this::loop, "root-emitter");
        thread.setDaemon(true);
        thread.start();
        log.line("EMITTER", "started as uid " + android.os.Process.myUid() + " pkg=" + PKG
                + " code=" + code + " flags=0x" + Integer.toHexString(FLAGS)
                + " on=" + onMs + "ms off=" + offMs + "ms nd:ad=" + ndPerAd + ":1");
    }

    /** Stop the cycle and clear our reader mode (the token dying would clear it too). */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        if (thread != null) thread.interrupt();
        try {
            setReaderMode(0, null);
        } catch (Exception e) {
            log.line("EMITTER", "clear failed: " + e);
        }
        log.line("EMITTER", "stopped after " + bursts + " bursts, " + deferrals + " deferrals, "
                + tagsSeen + " tag callbacks");
    }

    private void loop() {
        int ndRun = 0;
        boolean armed = false;
        try {
            while (running) {
                if (held()) {
                    deferrals++;
                    Thread.sleep(50);
                    continue;
                }
                if (!screenOk()) {
                    if (armed) {
                        setReaderMode(0, null);
                        armed = false;
                    }
                    Thread.sleep(300);
                    continue;
                }
                if (!armed) {
                    boolean airdrop = ndRun >= ndPerAd;
                    String frame = airdrop ? FRAME_AIRDROP : nextNamedrop();
                    ndRun = airdrop ? 0 : ndRun + 1;
                    setReaderMode(FLAGS, hex(frame));
                    armed = true;
                    if (bursts++ % 20 == 0) log.line("EMITTER", "burst " + bursts + " " + frame);
                    Thread.sleep(onMs);
                } else {
                    setReaderMode(0, null);
                    armed = false;
                    Thread.sleep(offMs);
                }
            }
        } catch (InterruptedException e) {
            // stop()
        } catch (Exception e) {
            running = false;
            log.line("EMITTER_ERROR", e.toString());
        }
    }

    /**
     * Standalone probe:
     *   su -c 'CLASSPATH=<apk> app_process /system/bin com.namedrop.card.root.RootEmitter [seconds] [on] [off]'
     */
    public static void main(String[] args) throws Exception {
        int secs = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        RootEmitter e = new RootEmitter((t, d) -> {
            System.out.println("ENGINE " + t + " " + d);
            System.out.flush();
        });
        if (args.length > 2) e.setCycle(Integer.parseInt(args[1]), Integer.parseInt(args[2]));
        e.start();
        Thread.sleep(secs * 1000L);
        e.stop();
        System.exit(0);
    }
}
