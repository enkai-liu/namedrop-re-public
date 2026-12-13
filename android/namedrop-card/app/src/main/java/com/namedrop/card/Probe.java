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

    private static final List<String> LINES = new ArrayList<>();
    private static long t0 = 0;
    private static int apduCount = 0;

    private static int pollFrames = 0;
    private static int ecpFrames = 0;
    private static int autoTransactFrames = 0;

    private Probe() {}

    public static synchronized int nextApduIndex() {
        return ++apduCount;
    }

    /** Running totals for the polling loop, so a take with no transaction shows whether we were polled at all. */
    public static synchronized void countPollingFrames(int n, int ecp, int autoTransact) {
        pollFrames += n;
        ecpFrames += ecp;
        autoTransactFrames += autoTransact;
    }

    public static synchronized String pollSummary() {
        return "poll=" + pollFrames + " ecp=" + ecpFrames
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

    /** Reset the log and counters. */
    public static synchronized void clear() {
        LINES.clear();
        apduCount = 0;
        pollFrames = 0;
        ecpFrames = 0;
        autoTransactFrames = 0;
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
