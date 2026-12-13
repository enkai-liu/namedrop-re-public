package com.namedrop.card;

import android.app.Activity;
import android.content.ComponentName;
import android.graphics.Color;
import android.nfc.NfcAdapter;
import android.nfc.cardemulation.CardEmulation;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.view.WindowInsetsController;
import android.graphics.drawable.ColorDrawable;
import android.content.Intent;
import android.provider.MediaStore;

import com.namedrop.card.ui.HomeScreen;

/**
 * Foreground UI. Its main job is winning NFC routing: Google Wallet holds default routing and only
 * yields to the foregrounded preferred service, so we set it in onResume and unset it in onPause.
 */
public class MainActivity extends Activity {

    private NfcAdapter nfcAdapter;
    private CardEmulation cardEmulation;
    private ComponentName serviceComponent;

    private final Handler handler = new Handler(Looper.getMainLooper());

    /**
     * AIDs to check with isDefaultServiceForAid(), which uses the same resolution as real routing.
     * (getAidsForService() only returns dynamic AIDs, and ours are all static.)
     */
    private static final String[][] ARM_CHECK = {
            {"F04E414D4544524F50", "test"},           // self-assigned, exact filter
            {"A000000858044F0100", "exact"},  // the 9-byte prefix
            {"A000000858044F0100A1A2A3A4A5", "pfx14"}, // only the prefix filter can match this
            {"D2760000850101", "ndef"}  // what a bumping iPhone asks for
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    private long lastHeartbeat = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Before onResume applies the emit arm, so a relaunch keeps the last settings (TakeConfig).
        TakeConfig.restore(this);

        serviceComponent = new ComponentName(this, NameDropHceService.class);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter != null) {
            cardEmulation = CardEmulation.getInstance(nfcAdapter);
        }

        if (getActionBar() != null) {
            getActionBar().hide();
        }
        if (nfcAdapter == null) {
            // No NFC (the emulator): script the home screen so the animations can be previewed.
            com.namedrop.card.ui.DemoHost demo = new com.namedrop.card.ui.DemoHost(this);
            home = new HomeScreen(this, demo);
            demo.attach(home);
        } else {
            home = new HomeScreen(this, homeHost);
            final HomeScreen h = home;
            NameDropHceService.activationListener = h::onCardActivation;
        }
        setContentView(home);
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        WindowInsetsController wic = getWindow().getInsetsController();
        if (wic != null) {
            wic.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        // If the screen sleeps, the activity pauses and loses routing and reader mode.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Probe.line("ACTIVITY onCreate");
        NameDropService.LISTENERS.add(engineListener);
        // NameDrop was left on: make sure its service is up, e.g. after an app update.
        if (NameDropService.isWanted(this) && !NameDropService.isRunning()) NameDropService.start(this);
        configureCard();
    }

    private static final int REQ_PHOTO = 41;
    private static final int REQ_SEND_FILE = 42;
    /** Set by ShareActivity: files were queued, show them. */
    static final String EXTRA_SHOW_SEND = "com.namedrop.card.SHOW_SEND";
    private HomeScreen home;

    private final NameDropControl.Listener engineListener = (tag, detail) -> {
        if (home != null) home.onEngineEvent(tag, detail);
    };

    private final HomeScreen.Host homeHost = new HomeScreen.Host() {
        @Override public boolean isEngaged() { return NameDropControl.isEngaged(); }
        @Override public String engineState() { return NameDropControl.getState(); }
        @Override public boolean iPhoneInSession() { return NameDropHceService.isSnapSession(); }  // SNAP only, not a tag read
        @Override public long cardActivations() { return NameDropHceService.activationCount(); }
        @Override public boolean cardActive() { return NameDropHceService.isInSession(); }
        @Override public long lastActivationAt() { return NameDropHceService.lastActivationAt(); }
        @Override public long handshakeCount() { return NameDropHceService.handshakeCount(); }
        @Override public long redirectCount() { return NameDropHceService.redirectCount(); }
        @Override public long lastRedirectAt() { return NameDropHceService.lastRedirectAt(); }
        @Override public java.io.File lastCardFile() { return NameDropControl.getLastCardFile(); }
        @Override public void toggleNameDrop() { MainActivity.this.toggleNameDrop(); }
        @Override public void cardChanged() { NameDropControl.cardChanged(); }
        @Override public void consent(boolean share) { NameDropControl.sendLine("consent " + (share ? "share" : "receive")); }
        @Override public void pickFileToSend() {
            try {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_SEND_FILE);
            } catch (Exception e) {
                Probe.line("file picker: " + e);
            }
        }
        @Override public void pickPhoto() {
            try {
                startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), REQ_PHOTO);
            } catch (Exception e) {
                Probe.line("photo picker: " + e);
            }
        }
    };

    @Override
    public void onBackPressed() {
        if (home.onBack()) return;
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PHOTO && res == RESULT_OK && data != null) home.onPhotoPicked(data.getData());
        if (req == REQ_SEND_FILE && res == RESULT_OK && data != null) {
            java.util.List<android.net.Uri> uris = new java.util.ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            queueForSend(uris);
        }
    }

    /** Copy picked files into the outgoing queue (off the main thread), then show them. */
    private void queueForSend(java.util.List<android.net.Uri> uris) {
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            for (android.net.Uri u : uris) {
                try {
                    OutgoingFiles.add(app, u, null);
                } catch (Exception e) {
                    Probe.line("SEND could not queue " + u + ": " + e);
                }
            }
            runOnUiThread(() -> { if (home != null) home.showSend(); });
        }, "send-queue").start();
    }

    /** Keep the card answering: observe mode would make the NFCC listen without replying. */
    private void configureCard() {
        if (cardEmulation == null) {
            Probe.line("NO CardEmulation - NFC unavailable");
            return;
        }
        try {
            boolean ok = cardEmulation.setShouldDefaultToObserveModeForService(serviceComponent, false);
            Probe.line("shouldDefaultToObserveMode=false -> " + ok);
        } catch (Exception e) {
            Probe.line("setShouldDefaultToObserveMode FAILED: " + e);
        }
    }

    /** Ask the routing layer, per AID, whether a SELECT would reach us. Run after setPreferredService. */
    private void reportArmed() {
        if (cardEmulation == null) {
            return;
        }
        for (String[] entry : ARM_CHECK) {
            String aid = entry[0];
            try {
                boolean routed = cardEmulation.isDefaultServiceForAid(serviceComponent, aid);
                Probe.line("routed[" + aid + "] -> " + routed
                        + (routed ? "" : "   << NOT ARMED for this AID"));
            } catch (Exception e) {
                Probe.line("routed[" + aid + "] query FAILED: " + e);
            }
        }
    }

    private static volatile boolean visible;

    /** Our Activity is resumed: the overlay stays out of the way (HomeScreen animates the bump). */
    static boolean isVisible() {
        return visible;
    }

    @Override
    protected void onDestroy() {
        NameDropService.LISTENERS.remove(engineListener);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        if (cardEmulation != null) {
            try {
                boolean ok = cardEmulation.setPreferredService(this, serviceComponent);
                Probe.line("setPreferredService -> " + ok);
            } catch (Exception e) {
                Probe.line("setPreferredService FAILED: " + e);
            }
        }
        enableForegroundDispatch("onResume");
        // Reader mode is dropped whenever we leave the foreground, so re-apply it on every resume.
        applyEmitter("onResume");
        reportArmed();
        handler.post(tick);
    }

    /**
     * Catch tag dispatch so a stray tag can't background us. In CYCLE's OFF half the normal dispatcher
     * is live, and a nearby URI tag would raise an "open in Chrome?" prompt, pause us and stop the
     * emission. Doesn't affect the HCE card path.
     */
    private void enableForegroundDispatch(String why) {
        if (nfcAdapter == null) {
            return;
        }
        try {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    this, 0,
                    new android.content.Intent(this, getClass())
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_MUTABLE);
            nfcAdapter.enableForegroundDispatch(this, pi, null, null);
            if (!why.startsWith("cycle") || ++fgDispatchArms % 20 == 1) {
                Probe.line("foregroundDispatch ENABLED [" + why + "] x" + fgDispatchArms
                        + " - stray tags cannot background us");
            }
        } catch (Exception e) {
            Probe.line("foregroundDispatch FAILED: " + e + "  [" + why + "]");
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_SHOW_SEND, false)) {
            if (home != null) home.showSend();
            return;
        }
        // A swallowed tag: something readable is in the field besides the iPhone.
        Probe.line("TAG INTENT swallowed: " + intent.getAction());
    }

    private long fgDispatchArms = 0;

    /**
     * The emit cycle while this Activity owns reader mode. When NameDropService drives it in the
     * background, this stays idle: reader mode is one global slot, and our disable would clear its burst.
     */
    private CycleDriver actDriver;

    private CycleDriver actDriver() {
        if (actDriver == null && nfcAdapter != null) {
            actDriver = new CycleDriver(new ReaderSlot.ActivitySlot(this, nfcAdapter), new CycleDriver.Hooks() {
                // enableReaderMode overrides foreground dispatch and disableReaderMode doesn't restore it, so
                // re-arm dispatch every OFF phase (see enableForegroundDispatch).
                @Override public void onReaderModeDropped(String why) {
                    enableForegroundDispatch(why);
                }
            });
        }
        return actDriver;
    }

    /** Start / Stop. NameDrop runs in NameDropService, which keeps it on in the background. */
    private void toggleNameDrop() {
        if (NameDropService.isWanted(this) || NameDropControl.isEngaged()) {
            NameDropService.stop(this);
        } else {
            // Clear the Activity's own reader mode first, or our next onPause would disable the service's.
            if (actDriver != null) actDriver.stop(true);
            NameDropService.start(this);
        }
    }

    /**
     * Push the requested emit arm into NfcAdapter. The broadcast receiver can only set the request,
     * because enableReaderMode needs a foreground Activity.
     */
    private void applyEmitter(String why) {
        if (nfcAdapter == null) return;
        if (NameDropService.drivesCycle() || NameDropControl.isRootEmitting()) {
            if (actDriver != null && actDriver.isRunning()) {
                actDriver.stop(false);
                Probe.line("EMIT the background service drives the cycle; the Activity stays hands-off");
            }
            return;
        }
        actDriver().apply(why);
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
        handler.removeCallbacks(tick);
        if (actDriver != null) actDriver.stop(false);
        if (nfcAdapter != null) {
            try {
                nfcAdapter.disableForegroundDispatch(this);
            } catch (Exception e) {
                Probe.line("disableForegroundDispatch FAILED: " + e);
            }
        }
        // Drop reader mode explicitly so the log shows when emission stopped.
        if (NameDropControl.isRootEmitting() || NameDropService.drivesCycle()) {
            // Leave reader mode alone: the background owner keeps emitting while we're not in the foreground.
            Probe.line("EMIT onPause - " + (NameDropService.drivesCycle() ? "the NameDrop service"
                    : "root Engine") + " keeps emitting in the background");
        } else if (nfcAdapter != null && EcpEmitter.getArm() != EcpEmitter.Arm.OFF) {
            try {
                nfcAdapter.disableReaderMode(this);
                Probe.line("EMIT disableReaderMode [onPause] - emission STOPS here");
            } catch (Exception e) {
                Probe.line("EMIT disableReaderMode [onPause] FAILED: " + e);
            }
        }
        if (cardEmulation != null) {
            try {
                cardEmulation.unsetPreferredService(this);
                Probe.line("unsetPreferredService");
            } catch (Exception e) {
                Probe.line("unsetPreferredService FAILED: " + e);
            }
        }
    }

    private void refresh() {
        // The broadcast receiver only records the request; this makes the call within 1 s.
        if (NameDropService.drivesCycle()) {
            if (actDriver != null && actDriver.isRunning()) applyEmitter("handed to the service");
        } else if (nfcAdapter != null && actDriver().stale()) {
            applyEmitter("arm/frame changed");
        }

        long now = Probe.elapsedMs();
        // Probe.clear() resets the clock, which would keep the heartbeat shut for a long-running process.
        if (now < lastHeartbeat) {
            lastHeartbeat = 0;
        }
        // A periodic line, so "no APDUs" can be told apart from "app died".
        if (now - lastHeartbeat >= 10_000) {
            lastHeartbeat = now;
            Probe.line("HEARTBEAT nfc=" + (nfcAdapter != null && nfcAdapter.isEnabled())
                    + " emit=" + EcpEmitter.getArm() + " " + Probe.pollSummary());
        }
    }
}
