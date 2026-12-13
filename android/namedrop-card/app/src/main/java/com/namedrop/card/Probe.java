package com.namedrop.card;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Process-wide state shared by the HCE service, the UI and the adb mode receiver. Static, because
 * the NFC stack starts the service, so there's nowhere else to keep it.
 */
public final class Probe {

    public static final String TAG = "NDHCE";

    /** How the card answers. Ladder these; see the Step 2 plan in the handoff. */
    public enum Mode {
        /** Answer everything 9000. Does iOS proceed from SELECT-AID to GET DATA? */
        OK,
        /** SELECT-AID gets 6A82 (file not found). Does it retry, give up, change UI? */
        SELECT_FAIL,
        /** GET DATA gets the "c1.1" shaped blob a real card returned. */
        C11,
        /** Run the real com.apple.boop.SNAP applet. OK stays available as the control (a bare 9000). */
        SNAP
    }

    private static volatile Mode mode = Mode.SNAP;
    private static final List<String> LINES = new ArrayList<>();
    private static long t0 = 0;
    private static int apduCount = 0;

    private static int pollFrames = 0;
    private static int ecpFrames = 0;
    private static int autoTransactFrames = 0;
    private static long lastApduMs = -1;

    /**
     * The observe-mode arm, and the last read-back of what the adapter reports. Kept here so it
     * survives onResume and shows up in every HEARTBEAT line. Requested and actual are separate:
     * setObserveModeEnabled() fails when we aren't the preferred service.
     */
    private static volatile boolean observeWanted = false;
    private static volatile Boolean observeActual = null;

    private Probe() {}

    public static boolean isObserveWanted() {
        return observeWanted;
    }

    public static void setObserveWanted(boolean want) {
        observeWanted = want;
    }

    public static void setObserveActual(Boolean actual) {
        observeActual = actual;
    }

    public static synchronized Mode getMode() {
        return mode;
    }

    public static synchronized void setMode(Mode m) {
        mode = m;
        line("MODE = " + m);
    }

    public static synchronized int nextApduIndex() {
        lastApduMs = elapsedMs();
        return ++apduCount;
    }

    /**
     * How long since the card last answered anything, or -1 if never. The observe-mode watchdog uses
     * it to avoid muting the card mid-transaction.
     */
    public static synchronized long msSinceLastApdu() {
        return lastApduMs < 0 ? -1 : elapsedMs() - lastApduMs;
    }

    /** Running totals for the polling loop, so a take with no transaction shows whether we were polled at all. */
    public static synchronized void countPollingFrames(int n, int ecp, int autoTransact) {
        pollFrames += n;
        ecpFrames += ecp;
        autoTransactFrames += autoTransact;
    }

    public static synchronized String pollSummary() {
        return "observe=req:" + (observeWanted ? "ON" : "OFF")
                + " act:" + (observeActual == null ? "?" : (observeActual ? "ON" : "OFF"))
                + "  poll=" + pollFrames + " ecp=" + ecpFrames
                + " autoTransact=" + autoTransactFrames;
    }

    /**
     * Milliseconds since the first logged event. Absolute wall time is useless
     * for correlating with a bump; elapsed-since-arm is what we actually read.
     */
    public static synchronized long elapsedMs() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (t0 == 0) {
            t0 = now;
        }
        return now - t0;
    }

    /** Log to logcat (the record of truth) and to the on-screen ring buffer. */
    public static synchronized void line(String s) {
        String stamped = String.format(Locale.US, "[%7d] %s", elapsedMs(), s);
        Log.i(TAG, stamped);
        LINES.add(stamped);
        DiskLog.append(stamped);
        while (LINES.size() > 400) {
            LINES.remove(0);
        }
    }

    public static synchronized List<String> snapshot() {
        return new ArrayList<>(LINES);
    }

    /** Reset the counters between takes. Leaves observeWanted alone, so the arm doesn't change silently. */
    public static synchronized void clear() {
        LINES.clear();
        apduCount = 0;
        pollFrames = 0;
        ecpFrames = 0;
        autoTransactFrames = 0;
        lastApduMs = -1;
        t0 = 0;
    }

    public static String hex(byte[] b) {
        if (b == null) {
            return "<null>";
        }
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(String.format(Locale.US, "%02X", x));
        }
        return sb.toString();
    }
}
