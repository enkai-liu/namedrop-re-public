package com.namedrop.card;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Process-wide state shared by the HCE service, the UI and the adb-driven mode
 * receiver. Deliberately tiny and static: the service is started by the NFC
 * stack, not by us, so there is no other place to hang state.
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
        /**
         * Run the real com.apple.boop.SNAP applet (gap #2).
         *
         * A separate mode rather than always-on so the pre-port behaviour stays
         * reproducible: OK answers the ServerInfo push with a bare 9000, which is
         * exactly what iOS met on 2026-08-15 when it fell back to NDEF. Keeping
         * that reachable means the SNAP arm has a control it can be bracketed
         * against on one rig, instead of being compared to a previous session.
         */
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
     * The observe-mode arm, and the last read-back of what the adapter believes.
     *
     * Kept here rather than in the Activity for two reasons. It has to survive
     * onResume - which used to hard-set observe mode off, so a single screen
     * blink would silently disarm a take half way through. And it has to be
     * readable from pollSummary(), which is what every HEARTBEAT line prints, so
     * a logcat-only reading of a take says which arm it was.
     *
     * Requested and actual are separate on purpose: setObserveModeEnabled()
     * returns false when we are not the preferred service (measured - it fails
     * exactly when setPreferredService fails), so "we asked" and "it took" are
     * different facts. Scoring an observe-mode arm turns on that distinction:
     * poll=0 with the card still answering is VOID, not a negative, and act:OFF
     * is how that is caught on the spot.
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
     * How long since the card last answered anything, or -1 if it never has.
     * The observe-mode watchdog uses this to keep its hands off a live ISO-DEP
     * transaction: if autoTransact drops us out of observe mode mid-bump, the
     * re-assert must not mute the card while it is being talked to.
     */
    public static synchronized long msSinceLastApdu() {
        return lastApduMs < 0 ? -1 : elapsedMs() - lastApduMs;
    }

    /**
     * Running totals for the polling loop.
     *
     * These exist so that a null take can be read at a glance. HostApduService
     * sees nothing until SELECT-AID, so without them "the reader polled us and
     * we never transacted" and "no reader ever polled us" are the same silence -
     * which is the one distinction a T3 null has to make.
     */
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

    /**
     * Reset the counters between takes. Deliberately does NOT touch
     * observeWanted: "clr" is pressed between the two arms of the A/B, and
     * silently disarming there would swap the arm without saying so.
     */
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
