package com.namedrop.card;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Every Probe line, also in a rolling file: files/logs/namedrop.log (+ .1), 2 MB each (2026-12-06).
 *
 * Why: logcat's main buffer on the Pixel is 256 KB, about a minute with the NFC stack's chatter, and
 * Probe keeps 400 lines. An always-on failure the user reports minutes later was gone from both.
 * Pull with: adb shell run-as com.namedrop.card cat files/logs/namedrop.log
 *
 * Writes go through a single-thread queue: Probe.line runs inside processCommandApdu, which must not
 * touch disk (the project notes card timing budget).
 */
final class DiskLog {
    private static final long MAX = 2_000_000;
    private static final ExecutorService Q = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "disk-log");
        t.setDaemon(true);
        return t;
    });
    private static volatile File file;
    private static final SimpleDateFormat TS = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private DiskLog() {
    }

    static void init(Context c) {
        if (file != null) return;
        File dir = new File(c.getApplicationContext().getFilesDir(), "logs");
        dir.mkdirs();
        file = new File(dir, "namedrop.log");
    }

    static void append(String line) {
        File f = file;
        if (f == null) return;
        long now = System.currentTimeMillis();
        Q.execute(() -> {
            try {
                if (f.length() > MAX) {
                    File old = new File(f.getPath() + ".1");
                    old.delete();
                    f.renameTo(old);
                }
                try (FileOutputStream o = new FileOutputStream(f, true)) {
                    String ts;
                    synchronized (TS) {
                        ts = TS.format(new Date(now));
                    }
                    o.write((ts + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
                // diagnostics only
            }
        });
    }
}
