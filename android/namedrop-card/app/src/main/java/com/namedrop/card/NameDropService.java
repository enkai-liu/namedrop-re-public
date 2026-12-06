package com.namedrop.card;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * ALWAYS-ON NAMEDROP (plan item 7, 2026-12-06): NameDrop runs with the app in the background, like an
 * iPhone, while the screen is on and unlocked.
 *
 * This foreground service (type connectedDevice) owns what used to need the Activity:
 *  - the root Engine (NameDropControl): mosey0, the receiver, the `_asquic` announcer, the NFC hook;
 *  - the emit cycle (CycleDriver) through a {@link ReaderSlot.BinderSlot}: reader mode from the
 *    background, accepted because we hold WRITE_SECURE_SETTINGS;
 *  - the screen gate: reader mode is cleared whenever the screen is off or locked, or the Pixel would
 *    be no card at all and Wallet could not pay (the project notes);
 *  - the bump animation over whatever app is on screen (BumpOverlay), when our Activity is not.
 *
 * Being a foreground service also keeps the process out of the cached-app freezer, which would
 * otherwise stall the Engine's stdout and the card's re-arm holds (always-on-namedrop.md, "Open").
 *
 * On/off persists ("always_on" in prefs). The service comes back after a reboot (BootReceiver) and
 * after its process is killed (START_STICKY). Stop: the app's button or the notification's Stop.
 */
public class NameDropService extends Service {
    static final String ACTION_START = "com.namedrop.card.NAMEDROP_START";
    static final String ACTION_STOP = "com.namedrop.card.NAMEDROP_STOP";
    private static final String CHANNEL = "namedrop";
    private static final String CHANNEL_EVENTS = "namedrop_events";
    private static final int NOTIF_ID = 7;
    private static final String PREFS = "always_on";

    /** UI listeners for engine events (MainActivity); the service and the overlay always get them. */
    static final CopyOnWriteArrayList<NameDropControl.Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile NameDropService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CycleDriver driver;
    private BumpOverlay overlay;
    private boolean stopping;
    private int lastStartId;
    private long retryMs = 2000;

    // ---- control, from anywhere -------------------------------------------------------------

    static boolean isWanted(Context c) {
        return prefs(c).getBoolean("on", false);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Turn NameDrop on and keep it on (across app closes, process deaths and reboots). */
    static void start(Context c) {
        prefs(c).edit().putBoolean("on", true).apply();
        Intent i = new Intent(c, NameDropService.class).setAction(ACTION_START);
        try {
            c.startForegroundService(i);
        } catch (Exception e) {
            Probe.line("NAMEDROP service start REFUSED: " + e);
        }
    }

    static void stop(Context c) {
        prefs(c).edit().putBoolean("on", false).apply();
        NameDropService s = instance;
        if (s != null) s.shutdown("stop requested");
        else NameDropControl.disengage(c);
    }

    /** The service drives the emit cycle from the background (MainActivity must not touch reader mode). */
    static boolean drivesCycle() {
        NameDropService s = instance;
        return s != null && s.driver != null && s.driver.isRunning();
    }

    /** The cycle is parked by the screen gate. */
    static boolean isGateHeld() {
        NameDropService s = instance;
        return s != null && s.driver != null && s.driver.isGateHeld();
    }

    /** ModeReceiver `overlay_demo`: play a fake bump in the overlay. */
    static void overlayDemo() {
        NameDropService s = instance;
        if (s == null || s.overlay == null) {
            Probe.line("OVERLAY demo: NameDrop service not running");
            return;
        }
        s.main.post(s.overlay::demo);
    }

    static boolean isRunning() {
        return instance != null;
    }

    // ---- lifecycle ------------------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NameDropHceService.init(this);
        TakeConfig.restore(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "NameDrop is on",
                NotificationManager.IMPORTANCE_MIN));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_EVENTS, "Received cards and files",
                NotificationManager.IMPORTANCE_HIGH));
        try {
            driver = new CycleDriver(new ReaderSlot.BinderSlot(this), new CycleDriver.Hooks() {
                @Override public boolean mayEmit() {
                    return screenOnAndUnlocked();
                }
            });
            Probe.line("NAMEDROP service: background reader mode ready (WRITE_SECURE_SETTINGS)");
        } catch (Exception e) {
            driver = null;
            Probe.line("NAMEDROP service: NO background reader mode (" + e + ") - the app drives the "
                    + "cycle, so NameDrop works only while it is on screen");
        }
        overlay = new BumpOverlay(this);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screen, f);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            prefs(this).edit().putBoolean("on", false).apply();
            shutdown("notification Stop");
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIF_ID, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (Exception e) {
            // A start from the background can be refused (no exemption at that moment).
            Probe.line("NAMEDROP service: startForeground REFUSED: " + e);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isWanted(this)) {
            // A sticky restart after the user had turned it off.
            shutdown("not wanted");
            return START_NOT_STICKY;
        }
        stopping = false;
        engage();
        return START_STICKY;
    }

    private void engage() {
        if (!NameDropControl.isEngaged()) {
            NameDropControl.engage(this, this::onEngineEvent);
        }
        if (driver != null) {
            driver.restartForStart();
            if (!driver.isRunning()) driver.apply("namedrop-start");
        }
        main.removeCallbacks(tick);
        main.post(tick);
    }

    /** Re-apply when the arm or frame changes (hook state, a mode broadcast, the engine exiting). */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (driver != null && driver.stale() && !NameDropHceService.isInSession()) {
                driver.apply("arm/frame changed");
            }
            if (overlay != null) overlay.tick();
            watchObserve();
            main.postDelayed(this, overlay != null && overlay.isShowing() ? 150 : 1000);
        }
    };

    // ---- diagnostic: observe mode while armed (2026-12-06) -------------------------------------
    // One failed bump: the iPhone glowed, the Pixel saw no activation at all, "Hold closer to share",
    // and a Stop/Start fixed it. Observe mode back ON by a path the module's guard does not catch
    // would do exactly that (the card goes mute; arming forces it off). Unconfirmed: logcat had
    // rolled over. So log every change of the real state, every 10 s, to the durable log.
    private long lastObserveCheck;
    private Boolean lastObserve;

    private void watchObserve() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastObserveCheck < 10_000 || !NameDropControl.isEngaged()) return;
        lastObserveCheck = now;
        try {
            android.nfc.NfcAdapter a = android.nfc.NfcAdapter.getDefaultAdapter(this);
            if (a == null) return;
            boolean on = a.isObserveModeEnabled();
            if (lastObserve == null || on != lastObserve) {
                Probe.line("OBSERVE mode is " + (on ? "ON  << the card is MUTE (Hold closer to share)" : "off")
                        + " while NameDrop is on" + (NameDropControl.isHooked() ? " (hook live)" : ""));
                lastObserve = on;
            }
        } catch (Exception ignored) {
        }
    }

    void shutdown(String why) {
        if (stopping) return;
        stopping = true;
        Probe.line("NAMEDROP service stopping: " + why);
        main.removeCallbacks(retry);
        NameDropControl.disengage(this);
        // disengage set the arm OFF; drop reader mode now rather than at the next tick.
        if (driver != null) driver.stop(true);
        if (overlay != null) overlay.hide();
        main.removeCallbacks(tick);
        stopForeground(STOP_FOREGROUND_REMOVE);
        // By id: a Start that raced in after this Stop keeps the service (its onStartCommand re-engages).
        stopSelf(lastStartId);
    }

    @Override
    public void onDestroy() {
        try {
            unregisterReceiver(screen);
        } catch (Exception ignored) {
        }
        main.removeCallbacks(tick);
        main.removeCallbacks(retry);
        if (driver != null) driver.stop(true);
        if (overlay != null) overlay.hide();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- engine events -----------------------------------------------------------------------

    private final Runnable retry = () -> {
        if (isWanted(this) && !NameDropControl.isEngaged() && !stopping) {
            Probe.line("NAMEDROP service: restarting the engine");
            engage();
        }
    };

    private void onEngineEvent(String tag, String detail) {
        switch (tag) {
            case "READY":
                retryMs = 2000;
                updateNotification("Ready. Bring an iPhone to the back of your phone.");
                break;
            case "RECEIVED":
                if (!MainActivity.isVisible() && !overlay.isShowing())
                    notifyEvent("Card received", NameDropControl.getLastCard(), null);
                break;
            case "FILE": {
                String[] f = detail.split("\t", 4);
                if (f.length == 4 && !MainActivity.isVisible())
                    notifyEvent("AirDrop: " + f[2], "Saved to Download/AirDrop. Tap to open.",
                            new Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.parse(f[0]), f[1])
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
                break;
            }
            case "SU_DENIED":
                updateNotification("Needs root: grant this app in Magisk > Superuser.");
                prefs(this).edit().putBoolean("on", false).apply();
                break;
            case "EXITED":
            case "ERROR":
                if (isWanted(this) && !stopping) {
                    // The engine died under us: come back, with a backoff (cap 60 s).
                    updateNotification("Restarting…");
                    main.removeCallbacks(retry);
                    main.postDelayed(retry, retryMs);
                    retryMs = Math.min(retryMs * 2, 60_000);
                }
                break;
            default:
                break;
        }
        if (overlay != null) overlay.onEngineEvent(tag, detail);
        for (NameDropControl.Listener l : LISTENERS) l.onEngineEvent(tag, detail);
    }

    // ---- screen gate ---------------------------------------------------------------------------

    private boolean screenOnAndUnlocked() {
        PowerManager pm = getSystemService(PowerManager.class);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        // Fails closed: no answer means no emission, so Wallet stays safe.
        return pm != null && km != null && pm.isInteractive() && !km.isKeyguardLocked();
    }

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (driver == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                driver.screenOff();
                if (overlay != null) overlay.hide();
            } else {
                driver.poke();
            }
        }
    };

    // ---- notifications ---------------------------------------------------------------------------

    private Notification ongoing() {
        return ongoingBuilder("Starting…").build();
    }

    private Notification.Builder ongoingBuilder(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, NameDropService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("NameDrop is on")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, ongoingBuilder(text).build());
    }

    private int eventId = 100;

    private void notifyEvent(String title, String text, Intent tap) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent i = tap != null ? tap : new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, eventId, i, PendingIntent.FLAG_IMMUTABLE);
        nm.notify(eventId++, new Notification.Builder(this, CHANNEL_EVENTS)
                .setContentTitle(title)
                .setContentText(text == null ? "" : text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build());
    }

    /** Starts NameDrop after a reboot if it was on. */
    public static final class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())
                    && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) return;
            if (!isWanted(c)) return;
            Probe.line("NAMEDROP " + i.getAction() + ": was on, starting the service");
            try {
                c.startForegroundService(new Intent(c, NameDropService.class).setAction(ACTION_START));
            } catch (Exception e) {
                Probe.line("NAMEDROP boot start REFUSED: " + e);
            }
        }
    }
}
