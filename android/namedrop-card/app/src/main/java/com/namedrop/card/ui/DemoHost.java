package com.namedrop.card.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A scripted stand-in for the NFC + engine stack, for previewing the home screen's animations
 * on a device with no NFC (the emulator). MainActivity uses it only when there is no
 * NfcAdapter, so it never runs on the Pixel.
 *
 * While engaged it loops: STARTING, then READY with an ECP burst every 2.5 s (the real
 * CYCLE 500/2000 cadence), an iPhone session, PEER, then RECEIVED or ERROR. Outcomes cycle
 * success, success, failure so every state shows up.
 */
public final class DemoHost implements HomeScreen.Host {
    private static final long BURST_MS = 2500;
    private static final int BURSTS_BEFORE_TAP = 3;
    private static final long SESSION_MS = 1200;
    private static final long EXCHANGE_MS = 2600;
    private static final long REST_MS = 5000;

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private HomeScreen home;
    private boolean engaged;
    private String state = "OFF";
    private boolean inSession;
    private int run;
    private File card;

    public DemoHost(Context ctx) {
        this.ctx = ctx;
    }

    public void attach(HomeScreen home) {
        this.home = home;
    }

    @Override public boolean isEngaged() { return engaged; }
    @Override public String engineState() { return state; }
    @Override public boolean iPhoneInSession() { return inSession; }
    @Override public long cardActivations() { return 0; }
    @Override public boolean cardActive() { return inSession; }
    @Override public long lastActivationAt() { return 0; }
    @Override public long handshakeCount() { return 0; }
    @Override public long redirectCount() { return 0; }
    @Override public long lastRedirectAt() { return 0; }
    @Override public File lastCardFile() { return card; }
    @Override public void cardChanged() { }
    @Override public void openConsole() { }
    @Override public void pickPhoto() { }
    @Override public void pickFileToSend() { }

    @Override
    public void toggleNameDrop() {
        h.removeCallbacksAndMessages(null);
        inSession = false;
        if (engaged) {
            state = "STOPPING";
            h.postDelayed(() -> { engaged = false; state = "OFF"; }, 400);
            return;
        }
        engaged = true;
        state = "STARTING";
        h.postDelayed(() -> {
            state = "READY";
            event("READY", "");
            bursts(BURSTS_BEFORE_TAP);
        }, 1200);
    }

    private void bursts(int left) {
        if (left > 1) {
            h.postDelayed(() -> bursts(left - 1), BURST_MS);
        } else {
            h.postDelayed(this::tap, BURST_MS);
        }
    }

    private void tap() {
        inSession = true;
        h.postDelayed(() -> {
            inSession = false;
            state = "CONNECTED";
            event("PEER", "fe80::demo");
            boolean ok = run++ % 3 != 2;
            h.postDelayed(() -> {
                if (ok) {
                    writeCard();
                    state = "RECEIVED";
                    event("RECEIVED", "demo");
                } else {
                    state = "ERROR";
                    event("ERROR", "demo failure");
                }
                h.postDelayed(() -> {
                    state = "READY";
                    bursts(BURSTS_BEFORE_TAP);
                }, REST_MS);
            }, EXCHANGE_MS);
        }, SESSION_MS);
    }

    private void event(String tag, String detail) {
        if (home != null) home.onEngineEvent(tag, detail);
    }

    private void writeCard() {
        String vcf = "BEGIN:VCARD\r\nVERSION:3.0\r\nN:Rivera;Alex;;;\r\nFN:Alex Rivera\r\n"
                + "TEL;TYPE=CELL:+1 555 0142\r\nEMAIL:alex@example.com\r\nEND:VCARD\r\n";
        try {
            File f = new File(ctx.getCacheDir(), "demo-received.vcf");
            try (FileOutputStream o = new FileOutputStream(f)) {
                o.write(vcf.getBytes(StandardCharsets.UTF_8));
            }
            card = f;
        } catch (Exception e) {
            card = null;
        }
    }
}
