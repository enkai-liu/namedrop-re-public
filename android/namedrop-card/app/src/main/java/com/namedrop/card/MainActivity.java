package com.namedrop.card;

import android.app.Activity;
import android.content.ComponentName;
import android.graphics.Color;
import android.graphics.Typeface;
import android.nfc.NfcAdapter;
import android.nfc.cardemulation.CardEmulation;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.view.View;
import android.view.WindowInsetsController;
import android.graphics.drawable.ColorDrawable;
import android.content.Intent;
import android.provider.MediaStore;

import com.namedrop.card.ui.HomeScreen;

import java.util.List;

/**
 * Foreground UI. Its main job is winning NFC routing: Google Wallet holds default routing and only
 * yields to the foregrounded preferred service, so we set it in onResume and unset it in onPause.
 */
public class MainActivity extends Activity {

    private NfcAdapter nfcAdapter;
    private CardEmulation cardEmulation;
    private ComponentName serviceComponent;

    private TextView status;
    private TextView logView;
    private Button observeButton;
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

    /** Also declared in apduservice.xml. */
    private static final String[] POLLING_FILTERS = {"6A0289.*", "6A02.*"};

    /**
     * Whether a matching polling frame auto-transacts. Off: a matched frame is consumed by the NFCC
     * and reported to no one, and observe mode is disabled anyway.
     */
    private static final boolean AUTO_TRANSACT = false;

    /**
     * Extra filters so we can see frames other than ECP. Filters are whole hex bytes with an optional
     * trailing `.*`; patterns with `?` and a bare `.*` are rejected. So this lists the bytes a 14443-A
     * reader opens with. Registered patterns stop those frames reaching other observe-mode apps too,
     * until the app is uninstalled.
     */
    private static final boolean VISIBILITY_FILTERS = true;

    /**
     * Whether to register polling-loop filters at all. Off: matched frames vanish from every observe
     * mode capture while the app is installed, and the card path doesn't need them.
     */
    private static final boolean REGISTER_POLLING_FILTERS = false;
    private static final String[][] VISIBILITY_PATTERNS = {
            {"6A.*", "any ECP frame, ECP1 and ECP2 alike"},
            {"26.*", "REQA"},
            {"52.*", "WUPA"},
            {"50.*", "HLTA"},
            {"93.*", "anticollision / SELECT cascade 1"},
            {"95.*", "anticollision / SELECT cascade 2"},
            {"E0.*", "RATS"},
    };

    private String armedSummary = "armed: (not yet checked)";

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

        // Hide the action bar; it covered the status line.
        if (getActionBar() != null) {
            getActionBar().hide();
        }
        // The home screen is the product UI; long-press the wordmark for the probe console (buildUi).
        console = buildUi();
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
        rootFrame = new FrameLayout(this);
        rootFrame.addView(home);
        setContentView(rootFrame);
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
        registerPollingFilters();
    }

    private ViewGroup buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        // Clear the status bar now that the action bar is hidden.
        root.setPadding(24, 120, 24, 24);

        // One button engages the whole Pixel-only NameDrop stack.
        nameDropButton = new Button(this);
        nameDropButton.setTextSize(18);
        nameDropButton.setAllCaps(false);
        nameDropButton.setOnClickListener(v -> {
            toggleNameDrop();
            refreshNameDrop();
        });
        nameDropButton.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(nameDropButton);
        nameDropStatus = new TextView(this);
        nameDropStatus.setTextColor(Color.CYAN);
        nameDropStatus.setTextSize(14);
        nameDropStatus.setPadding(0, 8, 0, 16);
        root.addView(nameDropStatus);
        refreshNameDrop();

        status = new TextView(this);
        status.setTextColor(Color.GREEN);
        status.setTypeface(Typeface.MONOSPACE);
        status.setTextSize(12);
        root.addView(status);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(modeButton("9000", Probe.Mode.OK));
        buttons.addView(modeButton("6A82", Probe.Mode.SELECT_FAIL));
        buttons.addView(modeButton("c1.1", Probe.Mode.C11));

        Button clear = new Button(this);
        clear.setText("clr");
        clear.setOnClickListener(v -> {
            Probe.clear();
            Probe.line("LOG CLEARED");
        });
        buttons.addView(clear);
        root.addView(buttons);

        // The observe-mode A/B toggle, on its own full-width row so it's easy to hit with the phone on the coil.
        observeButton = new Button(this);
        observeButton.setText(observeLabel());
        observeButton.setOnClickListener(v -> {
            Probe.setObserveWanted(!Probe.isObserveWanted());
            applyObserveMode("toggle");
        });
        observeButton.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(observeButton);

        logView = new TextView(this);
        logView.setTextColor(Color.WHITE);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(9);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);
        root.addView(scroll);

        return root;
    }

    private Button nameDropButton;
    private TextView nameDropStatus;

    private static final int REQ_PHOTO = 41;
    private static final int REQ_SEND_FILE = 42;
    /** Set by ShareActivity: files were queued, show them. */
    static final String EXTRA_SHOW_SEND = "com.namedrop.card.SHOW_SEND";
    private HomeScreen home;
    private ViewGroup console;
    private FrameLayout rootFrame;

    private final NameDropControl.Listener engineListener = (tag, detail) -> {
        refreshNameDrop();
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
        @Override public void toggleNameDrop() {
            MainActivity.this.toggleNameDrop();
            refreshNameDrop();
        }
        @Override public void cardChanged() { NameDropControl.cardChanged(); }
        @Override public void consent(boolean share) { NameDropControl.sendLine("consent " + (share ? "share" : "receive")); }
        @Override public void openConsole() { showConsole(true); }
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

    private void showConsole(boolean show) {
        rootFrame.removeAllViews();
        rootFrame.addView(show ? console : home);
    }

    @Override
    public void onBackPressed() {
        if (console.getParent() != null) {
            showConsole(false);
            return;
        }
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

    private void refreshNameDrop() {
        if (nameDropButton == null) return;
        boolean on = NameDropControl.isEngaged();
        String st = NameDropControl.getState();
        nameDropButton.setText(on ? "NameDrop: ON  (tap to stop)" : "NameDrop: OFF  (tap to engage)");
        String hint;
        switch (st) {
            case "STARTING": hint = "Raising the AWDL link..."; break;
            case "READY": hint = "Ready - hold an iPhone to the middle of the back"; break;
            case "CONNECTED": hint = "iPhone connected - exchanging cards..."; break;
            case "RECEIVED": hint = "Card exchanged with " + NameDropControl.getLastCard(); break;
            case "LINK_DOWN": hint = "AWDL link dropped - tap twice to restart"; break;
            case "ERROR": hint = "Error - see the log below"; break;
            case "STOPPING": hint = "Stopping..."; break;
            default: hint = on ? st : "Off";
        }
        nameDropStatus.setText(hint);
    }

    private Button modeButton(String label, Probe.Mode mode) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> Probe.setMode(mode));
        return b;
    }

    /** Also register the manifest's filters at runtime: a bad XML filter fails silently, this one throws. */
    private void registerPollingFilters() {
        if (cardEmulation == null) {
            Probe.line("NO CardEmulation - NFC unavailable");
            return;
        }
        try {
            Probe.line("supportsAidPrefixRegistration="
                    + cardEmulation.supportsAidPrefixRegistration());
        } catch (Exception e) {
            Probe.line("AID query FAILED: " + e);
        }
        // Skip the registrations, but still make the setShouldDefaultToObserveMode call below.
        if (!REGISTER_POLLING_FILTERS) {
            Probe.line("polling filters NOT registered - pure card,"
                    + " zero polling-loop footprint (see REGISTER_POLLING_FILTERS)");
        }
        for (String pattern : REGISTER_POLLING_FILTERS ? POLLING_FILTERS : new String[0]) {
            try {
                boolean ok = cardEmulation.registerPollingLoopPatternFilterForService(
                        serviceComponent, pattern, AUTO_TRANSACT);
                Probe.line("pollingFilter " + pattern
                        + " autoTransact=" + AUTO_TRANSACT + " -> " + ok);
            } catch (Exception e) {
                Probe.line("pollingFilter " + pattern + " FAILED: " + e);
            }
        }
        if (REGISTER_POLLING_FILTERS && VISIBILITY_FILTERS) {
            int ok = 0;
            StringBuilder bad = new StringBuilder();
            for (String[] entry : VISIBILITY_PATTERNS) {
                String pattern = entry[0];
                try {
                    if (cardEmulation.registerPollingLoopPatternFilterForService(
                            serviceComponent, pattern, AUTO_TRANSACT)) {
                        ok++;
                    } else {
                        bad.append(' ').append(pattern).append("(false)");
                    }
                } catch (Exception e) {
                    bad.append(' ').append(pattern).append('(').append(e).append(')');
                }
            }
            Probe.line("visibilityFilters -> " + ok + "/" + VISIBILITY_PATTERNS.length
                    + (bad.length() == 0 ? "" : "  FAILED:" + bad));
        }
        try {
            boolean ok = cardEmulation.setShouldDefaultToObserveModeForService(
                    serviceComponent, false);
            Probe.line("shouldDefaultToObserveMode=false -> " + ok);
        } catch (Exception e) {
            Probe.line("setShouldDefaultToObserveMode FAILED: " + e);
        }
    }

    /**
     * Drive observe mode to the toggle's setting and log both the call's result and the read-back.
     * setObserveModeEnabled() returns false when we aren't the preferred service.
     */
    private void applyObserveMode(String why) {
        if (nfcAdapter == null) {
            return;
        }
        boolean want = Probe.isObserveWanted();
        try {
            boolean ok = nfcAdapter.setObserveModeEnabled(want);
            boolean now = nfcAdapter.isObserveModeEnabled();
            Probe.setObserveActual(now);
            Probe.line("setObserveModeEnabled(" + want + ") -> " + ok
                    + "  isObserveModeEnabled=" + now
                    + "  [" + why + "]"
                    + (now == want ? "" : "   << DID NOT TAKE"));
        } catch (Exception e) {
            Probe.line("setObserveModeEnabled(" + want + ") FAILED: " + e
                    + "  [" + why + "]");
        }
    }

    /** Ask the routing layer, per AID, whether a SELECT would reach us. Run after setPreferredService. */
    private void reportArmed() {
        if (cardEmulation == null) {
            armedSummary = "armed: NO CardEmulation";
            return;
        }
        StringBuilder sb = new StringBuilder("armed:");
        for (String[] entry : ARM_CHECK) {
            String aid = entry[0];
            String label = entry[1];
            String verdict;
            try {
                boolean routed = cardEmulation.isDefaultServiceForAid(serviceComponent, aid);
                verdict = routed ? "Y" : "N";
                Probe.line("routed[" + aid + "] -> " + routed
                        + (routed ? "" : "   << NOT ARMED for this AID"));
            } catch (Exception e) {
                verdict = "?";
                Probe.line("routed[" + aid + "] query FAILED: " + e);
            }
            sb.append(' ').append(label).append('=').append(verdict);
        }
        armedSummary = sb.toString();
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
        // Re-apply the chosen arm. Must run after setPreferredService, or setObserveModeEnabled won't take.
        enableForegroundDispatch("onResume");
        applyObserveMode("onResume");
        // Reader mode is dropped whenever we leave the foreground, so re-apply it on every resume.
        applyEmitter("onResume");
        reportArmed();
        handler.post(tick);
    }

    /**
     * Push the requested emit arm into NfcAdapter. The broadcast receiver can only set the request,
     * because enableReaderMode needs a foreground Activity.
     */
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
        // A swallowed tag: something readable is in the field besides the phone under test.
        Probe.line("TAG INTENT swallowed: " + intent.getAction()
                + "   << something readable is in the field; move it away for a clean take");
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
        refreshNameDrop();
    }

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

    /**
     * Re-assert the observe-mode arm if something flips it (auto-transact, Wallet). Rate-limited to
     * 5 s, and suppressed for 2 s after any APDU so it can't mute the card mid-transaction.
     */
    private void holdObserveArm() {
        if (nfcAdapter == null) {
            return;
        }
        // While an emit arm runs, observe mode is irrelevant and this query floods the log.
        if (EcpEmitter.getArm() != EcpEmitter.Arm.OFF) {
            return;
        }
        boolean now = nfcAdapter.isObserveModeEnabled();
        Probe.setObserveActual(now);
        if (now == Probe.isObserveWanted()) {
            return;
        }
        long sinceApdu = Probe.msSinceLastApdu();
        if (sinceApdu >= 0 && sinceApdu < 2000) {
            return;
        }
        long elapsed = Probe.elapsedMs();
        if (elapsed - lastObserveAssert < 5000) {
            return;
        }
        lastObserveAssert = elapsed;
        applyObserveMode("re-assert, drifted to " + now);
    }

    private long lastObserveAssert = 0;

    /** Which arm the button asks for, and what to expect if it holds. */
    private String observeLabel() {
        return Probe.isObserveWanted()
                ? "OBSERVE MODE: ON  (arm B - card should go MUTE)"
                : "OBSERVE MODE: OFF (arm A - card answers 9000)";
    }

    private void refresh() {
        holdObserveArm();
        // The broadcast receiver only records the request; this makes the call within 1 s.
        if (NameDropService.drivesCycle()) {
            if (actDriver != null && actDriver.isRunning()) applyEmitter("handed to the service");
        } else if (nfcAdapter != null && actDriver().stale()) {
            applyEmitter("arm/frame changed");
        }
        observeButton.setText(observeLabel());

        long now = Probe.elapsedMs();
        // Probe.clear() resets the clock, which would keep the heartbeat shut for a long-running process.
        if (now < lastHeartbeat) {
            lastHeartbeat = 0;
        }
        // A periodic line, so "no APDUs" can be told apart from "app died".
        if (now - lastHeartbeat >= 10_000) {
            lastHeartbeat = now;
            Probe.line("HEARTBEAT mode=" + Probe.getMode()
                    + " nfc=" + (nfcAdapter != null && nfcAdapter.isEnabled())
                    + " observeSupported="
                    + (nfcAdapter != null && nfcAdapter.isObserveModeSupported())
                    + " " + Probe.pollSummary());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("mode=").append(Probe.getMode()).append('\n');
        sb.append("nfc enabled=")
                .append(nfcAdapter != null && nfcAdapter.isEnabled()).append('\n');
        if (nfcAdapter != null) {
            sb.append("observeModeSupported=")
                    .append(nfcAdapter.isObserveModeSupported()).append('\n');
        }
        sb.append("aid prefix=A000000858*  category=other\n");
        sb.append("emit=").append(EcpEmitter.getArm())
                .append(' ').append(EcpEmitter.getFrameHex())
                .append(" (").append(EcpEmitter.getFrameHex().length() / 2).append("B)\n");
        sb.append(armedSummary).append('\n');
        sb.append(Probe.pollSummary());
        status.setText(sb.toString());

        List<String> lines = Probe.snapshot();
        StringBuilder log = new StringBuilder();
        int from = Math.max(0, lines.size() - 60);
        for (int i = from; i < lines.size(); i++) {
            log.append(lines.get(i)).append('\n');
        }
        logView.setText(log.toString());
    }
}
