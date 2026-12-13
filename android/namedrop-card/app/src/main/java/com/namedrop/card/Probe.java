package com.namedrop.card;

import android.util.Log;

import java.util.Locale;

/** The app's log: logcat tag NDHCE plus the rolling log file, timestamped from the first line. */
public final class Probe {

    public static final String TAG = "NDHCE";

    private static long t0 = 0;
    private static int apduCount = 0;

    private Probe() {}

    public static synchronized int nextApduIndex() {
        return ++apduCount;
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

    /** Log to logcat and to the rolling log file (DiskLog). */
    public static synchronized void line(String s) {
        String stamped = String.format(Locale.US, "[%7d] %s", elapsedMs(), s);
        Log.i(TAG, stamped);
        DiskLog.append(stamped);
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
