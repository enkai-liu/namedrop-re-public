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
 * Foreground UI for a take.
 *
 * Its real job is not the display - logcat is the record of truth - but winning
 * the NFC service contention. Google Wallet holds the default routing on this
 * device and only loses while another app is foregrounded as the preferred
 * service, which is the same trap that silently ruined Observe Mode captures.
 * So: setPreferredService in onResume, unset in onPause, and print what the
 * stack actually believes so a null result is never ambiguous.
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
     * The AIDs the "am I armed?" check asks the routing layer about.
     *
     * getAidsForService() used to fill that role and could not: it returns
     * DYNAMIC AIDs only, and every AID we have is static (manifest), so it
     * answers null whether the rig is armed or broken. isDefaultServiceForAid()
     * goes through the same resolution the real routing does, so a false here is
     * a genuine "this AID would not reach us".
     */
    private static final String[][] ARM_CHECK = {
            {"F04E414D4544524F50", "test"},           // self-assigned, exact filter
            {"A000000858044F0100", "exact"},          // the 9 bytes Session B captured
            {"A000000858044F0100A1A2A3A4A5", "pfx14"}, // only the prefix filter can match this
            {"D2760000850101", "ndef"}                 // what a bumping iPhone actually asks for
    };

    /**
     * The mechanism under test, declared in apduservice.xml as well.
     */
    private static final String[] POLLING_FILTERS = {"6A0289.*", "6A02.*"};

    /**
     * Whether a matching polling frame should auto-transact.
     *
     * FALSE since 2026-08-05, reversing what shipped. Measured: with these
     * filters registered autoTransact=true, a parallel Observe Mode capture of a
     * live iPhone lost EVERY frame class we had registered - REQA, ECP, HLTA,
     * anticollision, RATS all went to zero - while FeliCa and REQB, which we
     * never claimed, kept arriving at unchanged volume and unchanged signal
     * gain. Before we installed this app the same instrument saw 3-14 ECP frames
     * a take. So a matched frame is consumed by the NFCC and raises no polling
     * frame notification, to the observer app or to us. That is the likeliest
     * cause of pass-3's poll=0 on the air.
     *
     * It buys nothing in the current configuration either way: observe mode is
     * disabled outright, so there is nothing for auto-transact to drop us out
     * of. Flip this back to true only to re-measure the effect deliberately.
     */
    private static final boolean AUTO_TRANSACT = false;

    /**
     * Visibility only. Without these we are delivered nothing but frames whose
     * data starts 6A02, so "the reader polled us with something else" and
     * "nobody polled us at all" would still be the same observation - and we
     * would have no positive control that polling frames get delivered on this
     * device at all, which would make a T3 "no polling frames" unreadable.
     *
     * There is no way to say "everything". The pattern grammar was measured on
     * the Pixel 9 (2026-08-04) by registering candidates and reading which threw
     * IllegalArgumentException, because the exception text is misleading - it
     * claims "hexadecimal numbers, ?s and *s" and yet every pattern containing a
     * '?' is rejected:
     *
     *   accepted:  6A0289.*   6A02.*   00.*   FF.*   6A02*   6A
     *   rejected:  .*   *   0.*   ?.*   ??   ??.*   0?.*   ??????.*
     *
     * So a filter is WHOLE BYTES of hex (an even number of digits, at least one
     * byte) with an optional trailing wildcard - not a general regex. A true
     * catch-all would take 256 filters, one per leading byte; instead this is
     * the alphabet a 14443-A reader actually opens with, taken from the Session
     * B ground truth (evidence take session-b-20260802).
     *
     * They carry the same AUTO_TRANSACT as the two ECP filters above, so no two
     * filters can disagree about a frame matching more than one of them. Set
     * VISIBILITY_FILTERS false to take the rig back to ECP-only.
     *
     * ⚠️ These are not free. Registering a pattern appears to make the NFCC
     * consume matching frames rather than report them - see AUTO_TRANSACT - so
     * this list is also the list of frame classes that go dark in any parallel
     * Observe Mode capture. Registrations persist in NfcService across
     * `install -r` and are only cleared by `adb uninstall`, so an observer take
     * run while this app is merely INSTALLED is affected too.
     *
     * Field ON/OFF frames stay invisible regardless: they carry no data, so no
     * pattern can match them.
     */
    private static final boolean VISIBILITY_FILTERS = true;

    /**
     * Whether to register polling-loop filters AT ALL. False since 2026-08-05.
     *
     * Registering them is not free and not local: a matched frame is claimed by
     * the NFCC and reported to nobody, so with these on, a parallel Observe Mode
     * capture of a live iPhone loses every class we claim (measured: REQA and
     * ECP went 17 and 19 -> 0 and 0, and back again on uninstall). The
     * registrations live in NfcService and apply while the app is merely
     * INSTALLED, so they poison observer takes we are not even running.
     *
     * We do not need them. The card path (processCommandApdu) is independent and
     * proven - 73 activations, 219 APDUs with filters on. And "was the iPhone
     * actually polling us" is answered better by an Observe Mode control at the
     * same geometry, run either side of the take, than by trying to see it from
     * inside the card. So a T3 take is now a PURE CARD: nothing registered,
     * nothing claimed, nothing of ours that could perturb the bump.
     *
     * Turn back on only to re-measure the effect, and uninstall afterwards.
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
        // Before onResume applies the emit arm: a relaunch must come back armed as the
        // take left it, not on defaults (TakeConfig).
        TakeConfig.restore(this);

        serviceComponent = new ComponentName(this, NameDropHceService.class);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter != null) {
            cardEmulation = CardEmulation.getInstance(nfcAdapter);
        }

        // The action bar was sitting on top of the status TextView - "armed:" and
        // the observe/poll counters were behind it, readable only in logcat.
        // Those are exactly what has to be checked at a glance before a take.
        if (getActionBar() != null) {
            getActionBar().hide();
        }
        // The product UI is the home screen; the probe console (buildUi) is a long-press on the
        // wordmark away. Both are built up front so refresh() can keep the console current.
        console = buildUi();
        if (nfcAdapter == null) {
            // No NFC (the emulator): drive the home screen from a script so the animations can
            // be previewed. Never taken on the Pixel.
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
        // A take dies if the screen sleeps: the activity pauses, Wallet takes the
        // routing back, and observe mode reverts. Keep the display up instead of
        // finding out afterwards that the run was void.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Probe.line("ACTIVITY onCreate");
        NameDropService.LISTENERS.add(engineListener);
        // NameDrop was left on (always-on): make sure its service is up, e.g. after an app update.
        if (NameDropService.isWanted(this) && !NameDropService.isRunning()) NameDropService.start(this);
        registerPollingFilters();
    }

    private ViewGroup buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        // Top padding clears the status bar now that the action bar is hidden.
        root.setPadding(24, 120, 24, 24);

        // The product control: one button engages the whole Pixel-only NameDrop stack.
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

        // The observe-mode A/B, as one flip rather than two
        // rebuilds: a rebuild between arms is a second chance to void the rig,
        // and this run already showed how cheaply that happens.
        //
        // Its own full-width row, not squeezed in beside the mode buttons: it is
        // pressed with the phone already on the coil, and a mis-tap there costs
        // a whole arm.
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
    /** Set by ShareActivity on the MainActivity intent: files were queued, show them. */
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
        @Override public boolean iPhoneInSession() { return NameDropHceService.isSnapSession(); }   // SNAP only, never a tag read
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

    /**
     * The manifest already declares these, but register them again at runtime:
     * a filter that failed to parse in XML fails silently, while this throws and
     * tells us. autoTransact=true is the load-bearing part - it is what drops the
     * device out of observe mode when an Apple ECP frame arrives, so the card
     * actually answers instead of listening mutely.
     */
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
        // NB: skip the registrations, but never skip the
        // setShouldDefaultToObserveMode call below it - that one is what keeps
        // the card answering rather than listening mutely, and losing it would
        // turn every take into a silent null.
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
     * Drive observe mode to whatever the toggle currently asks for, and log both
     * halves of the answer: what the call returned, and what the adapter says
     * afterwards.
     *
     * Both are needed. setObserveModeEnabled() returns false when we are not the
     * preferred service - measured on this device, it fails in exactly the cases
     * setPreferredService does - so a bare "false" does not say whether the mode
     * changed. isObserveModeEnabled() is the read-back, and "DID NOT TAKE" is the
     * on-the-spot warning that the arm is not what the button claims.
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

    /**
     * Ask the routing layer, per AID, whether a SELECT for it would reach us.
     * Run after setPreferredService so it reflects the state a take runs in.
     */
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
        // Re-apply the ARM, not a hard false. This used to force observe mode off
        // on every resume, so the first screen blink would silently swap the A/B
        // arm mid-take and the take would read as arm A no matter which button
        // had been pressed. Order matters: setObserveModeEnabled only takes while
        // we are the preferred service, so it has to run after setPreferredService.
        enableForegroundDispatch("onResume");
        applyObserveMode("onResume");
        // Reader mode is bound to the foreground activity and is dropped whenever
        // we lose it, so it must be re-applied here rather than only when the arm
        // changes - otherwise a single screen blink silently ends the emission
        // while the on-screen arm still claims it is running. Same failure the
        // observe-mode arm had.
        applyEmitter("onResume");
        reportArmed();
        handler.post(tick);
    }

    /**
     * Push the requested emit arm into NfcAdapter, and remember what we pushed.
     *
     * The broadcast receiver can only set the request (enableReaderMode needs a
     * foreground Activity), so this is the only place the call actually happens -
     * exactly the split the observe-mode arm already uses.
     */
    /**
     * Swallow tag dispatch so a stray tag can never background us.
     *
     * ⚠️ THIS PROTECTS THE TAKE, it is not cosmetic. During the OFF half of the CYCLE arm reader
     * mode is dropped, so Android's ordinary dispatcher is live again -- and with a Proxmark3 (or
     * any NDEF tag carrying a URI) nearby it fires a "open in Chrome?" prompt. That prompt takes
     * foreground, which fires our onPause, which drops reader mode and unsets the preferred
     * service. The arm then silently ends mid-take and the result reads as a negative.
     *
     * Foreground dispatch routes those intents to us instead, where onNewIntent just logs them.
     * It does not touch the HCE card path, so we remain selectable throughout.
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
        // A tag we swallowed rather than letting Chrome have it. Worth a line: during a CYCLE take
        // it means something readable is in the field that is NOT the phone we are testing against.
        Probe.line("TAG INTENT swallowed: " + intent.getAction()
                + "   << something readable is in the field; move it away for a clean take");
    }

    private long fgDispatchArms = 0;

    /**
     * The emit cycle while this Activity owns reader mode (the probe arms, or NameDrop when the
     * background slot is unavailable). When NameDropService drives the cycle from the background
     * (always-on), this one stays idle and the Activity never touches reader mode: it is one global
     * slot, and our own disable would clear the service's burst. The cycle itself: CycleDriver.
     */
    private CycleDriver actDriver;

    private CycleDriver actDriver() {
        if (actDriver == null && nfcAdapter != null) {
            actDriver = new CycleDriver(new ReaderSlot.ActivitySlot(this, nfcAdapter), new CycleDriver.Hooks() {
                // ⚠️ enableReaderMode SUPERSEDES foreground dispatch, and disableReaderMode does NOT
                // restore it -- so without this the OFF window is the one moment nothing of ours holds
                // tag dispatch, and Android's dispatcher fires an "open in Chrome?" prompt for any URI
                // tag in the field. That prompt takes foreground, fires our onPause, and drops the arm
                // mid-take. Re-arm dispatch every OFF phase.
                @Override public void onReaderModeDropped(String why) {
                    enableForegroundDispatch(why);
                }
            });
        }
        return actDriver;
    }

    /** Start / Stop: NameDrop now lives in NameDropService, which keeps it on in the background. */
    private void toggleNameDrop() {
        if (NameDropService.isWanted(this) || NameDropControl.isEngaged()) {
            NameDropService.stop(this);
        } else {
            // Clear the Activity's own reader mode first (also its NfcActivityManager state, which
            // would otherwise disable the service's reader mode on our next onPause).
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
        // Drop reader mode explicitly. The platform would drop it for us, but an
        // explicit call leaves a line in the log at the moment it happened, which
        // is what tells a later reader whether an on-air gap was our emission
        // stopping or the phone simply not being coupled.
        if (NameDropControl.isRootEmitting() || NameDropService.drivesCycle()) {
            // Leave reader mode alone: it is the root Engine's (one global slot), and the point of
            // the root emitter is that emission does NOT stop when we leave the foreground.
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
     * Hold the arm against anything that flips it out from under us.
     *
     * Two things do. autoTransact, by design, drops the device out of observe
     * mode when a matching frame arrives - which is the very thing arm B is
     * measuring, so the revert is a result and gets logged rather than hidden.
     * And Wallet's contention can take the mode with the routing.
     *
     * Rate-limited to 5 s so a stuck arm is a readable trickle rather than a
     * flood that buries POLL lines, and suppressed for 2 s after any APDU so a
     * re-assert can never mute the card in the middle of a live transaction.
     */
    private void holdObserveArm() {
        if (nfcAdapter == null) {
            return;
        }
        // While an emit arm is running, observe mode is irrelevant and this query is
        // the single loudest thing in the log: it drags three libnfc_nci lines a second
        // behind it, which is what evicted a whole take's APDUs from the ring buffer.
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

    /** Which arm the button is asking for, and what to expect if it holds. */
    private String observeLabel() {
        return Probe.isObserveWanted()
                ? "OBSERVE MODE: ON  (arm B - card should go MUTE)"
                : "OBSERVE MODE: OFF (arm A - card answers 9000)";
    }

    private void refresh() {
        holdObserveArm();
        // The broadcast receiver has no Activity, so a `--es mode emit_u` only
        // records the request. This is where it becomes a real call - within 1 s
        // of the broadcast, which is well inside any take window.
        if (NameDropService.drivesCycle()) {
            if (actDriver != null && actDriver.isRunning()) applyEmitter("handed to the service");
        } else if (nfcAdapter != null && actDriver().stale()) {
            applyEmitter("arm/frame changed");
        }
        observeButton.setText(observeLabel());

        long now = Probe.elapsedMs();
        // Probe.clear() resets the elapsed clock to zero, and take.sh clears in
        // its preamble - so every take started by comparing a fresh `now` against
        // a stale lastHeartbeat and the gate stayed shut for as long as the app
        // had been up. Measured 2026-08-05: a 7.5-hour-old process ran a whole
        // 90 s bump take without emitting a single heartbeat, which is precisely
        // the "no APDUs vs app died" ambiguity the heartbeat exists to remove.
        if (now < lastHeartbeat) {
            lastHeartbeat = 0;
        }
        // A periodic line so that "no APDUs" is distinguishable from "app died".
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
