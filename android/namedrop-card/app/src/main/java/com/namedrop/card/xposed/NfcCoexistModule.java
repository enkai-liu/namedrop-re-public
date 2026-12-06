package com.namedrop.card.xposed;

import android.util.Log;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed module: the durable port of scripts/frida/nfc-coexist-hook.js, variant rm-listen.
 * With it, the Pixel emits our ECP annotation AND stays an HCE card at once (PM3, Frida version:
 * 0/39 -> 37/37 SELECTs answered). Runs inside com.google.android.nfc (scope: res/values/xposed.xml).
 *
 * Same two moves as the Frida hook:
 *  1. Java: wrap NativeNfcManager.enableDiscovery(params, restart). If the params carry a tech-A
 *     annotation (only our app sets one), call native doEnableDiscovery with reader mode ON, host
 *     routing forced ON and low-power OFF, instead of the framework's choice.
 *  2. Native (cpp/nd_nfc_hook.cpp): swallow the one NFA_DisableListening() that reader mode makes
 *     inside that call, so listening (the card) stays on.
 *
 * OFF unless our engine is running: root/Engine sets debug.namedrop.hook=1 on start and 0 on stop,
 * and every call passes straight through otherwise. If the native half did not load, it never
 * rewrites: Java move 1 alone is the "rm" variant, which is not a card and would be worse than
 * unhooked.
 *
 *  3. The listen-only GAP (2026-11-29 in Frida, ported 2026-11-30): a tech-A reader mode whose
 *     annotation is the marker {@link #GAP} becomes native discovery with polling OFF (no field, no
 *     frame of any kind, the default 6A01CF0000 included) and host routing ON, so an iPhone's reader can
 *     poll us. Without it the app must keep our field up, and "Hold closer to share" comes back.
 *
 *  4. OBSERVE MODE OFF while armed (2026-12-06, always-on). Google Wallet (TapAndPay) keeps the NFCC
 *     in observe mode whenever it is the default service, re-setting it on an alarm every few seconds
 *     (setShouldDefaultToObserveModeForService -> setObserveMode). In observe mode the NFCC answers
 *     nothing, so in the background our card was mute and the iPhone's reader showed "Hold closer to
 *     share"; in the app we are the preferred service and switch it off ourselves. While armed, every
 *     NfcService.setObserveModeInternal(true, ...) becomes (false, ...), and arming turns it off once.
 *     Wallet then answers a terminal without observe mode, as phones did before Android 15.
 *
 * Status goes to logcat tag NDHOOK (root/Engine reads it): "armed", "disarmed", "rewrite ok"
 * (listening kept), "rewrite NO-SUPPRESS" (native half did not fire: treat the hook as failed),
 * "gap n=". The "loaded" and "armed" lines carry {@link #CAPS}: the Engine tells the app the gap is
 * safe only when the module RUNNING in the NFC service says so (after an APK update the service keeps
 * the old module code until it restarts, i.e. until a reboot).
 */
public final class NfcCoexistModule implements IXposedHookLoadPackage {
    static final String NFC_PKG = "com.google.android.nfc";
    static final String TAG = "NDHOOK";
    /** Capabilities, logged on load and on arm. Keep "caps: gap" in step with root/Engine. */
    static final String CAPS = "caps: gap, observe-off";
    /** The app's listen-only gap marker, "NDGAP\0" (EcpEmitter.GAP_ANNOTATION_HEX, the Frida hook's GAP_HEX). */
    static final byte[] GAP = {0x4e, 0x44, 0x47, 0x41, 0x50, 0x00};

    static native boolean nativeInstalled();
    static native void nativeSetInOurs(boolean on);
    static native long nativeSuppressed();
    static native boolean nativeEnabled();
    static native boolean nativeListenOff();
    static native boolean nativeListenTracked();

    private static boolean libLoaded;
    private static volatile boolean armed;
    private static long rewrites, noSuppress, gaps, relistens, observeRefused;
    private static Class<?> nfcServiceClass;

    /** At arm: observe mode may already be on (Wallet's last alarm). Off NFC's thread: no lock games. */
    private static void observeOffOnce() {
        Class<?> svc = nfcServiceClass;
        if (svc == null) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(200);
                Object s = XposedHelpers.getStaticObjectField(svc, "sService");
                Object r = XposedHelpers.callMethod(s, "setObserveModeInternal", false, 1027, NFC_PKG, 0);
                log("observe mode forced OFF at arm -> " + r);
            } catch (Throwable e) {
                log("observe off at arm FAILED: " + e);
            }
        }, "nd-observe-off");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!NFC_PKG.equals(lp.packageName) || !NFC_PKG.equals(lp.processName)) return;
        try {
            // LSPosed calls native_init() for this library (assets/native_init) as it loads.
            System.loadLibrary("namedrop_nfchook");
            libLoaded = true;
        } catch (Throwable t) {
            log("native library failed to load: " + t + " -- module stays pass-through");
        }
        try {
            ClassLoader cl = lp.classLoader;
            Class<?> mgr = XposedHelpers.findClass("com.android.nfc.dhimpl.NativeNfcManager", cl);
            Class<?> params = XposedHelpers.findClass("com.android.nfc.NfcDiscoveryParameters", cl);
            Method doEnable = XposedHelpers.findMethodExact(mgr, "doEnableDiscovery",
                    int.class, boolean.class, boolean.class, boolean.class, byte[].class, byte[].class, boolean.class);
            XposedHelpers.findAndHookMethod(mgr, "enableDiscovery", params, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    rewrite(p, doEnable);
                }
            });
            Class<?> svc = XposedHelpers.findClass("com.android.nfc.NfcService", cl);
            nfcServiceClass = svc;
            XposedHelpers.findAndHookMethod(svc, "setObserveModeInternal",
                    boolean.class, int.class, String.class, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!libLoaded || !(Boolean) p.args[0] || !nativeEnabled()) return;
                    p.args[0] = false;
                    if (++observeRefused == 1 || observeRefused % 20 == 0)
                        log("observe ON refused n=" + observeRefused + " (uid " + p.args[1] + " " + p.args[2] + ")");
                }
            });
            log("loaded: enableDiscovery hooked, native lib " + (libLoaded ? "loaded" : "MISSING")
                    + ", NFA_DisableListening " + (libLoaded && nativeInstalled() ? "hooked" : "NOT hooked")
                    + ", " + CAPS);
            deoptCallers(cl);
        } catch (Throwable t) {
            log("hook install failed: " + t);
        }
    }

    /**
     * Callers that ART compiled with enableDiscovery INLINED never reach the hook: a hook replaces
     * the method, not the copies already built into its callers. On 2026-12-02 (Frida) this aired
     * every gap marker as a plain type-A frame, and the iPhone opened Apple Wallet, while the hook
     * said it was installed. LSPlant has the same limit, so send each call site back to the
     * interpreter. Call sites from dexdump of NfcNciApexGoogle@372038780 (all invoke-interface
     * DeviceHost.enableDiscovery); re-check after an NFC module update. The Engine's gap watch
     * still catches a bypass (HOOK_BYPASSED) if a site is missed.
     *
     * XposedBridge.deoptimizeMethod is LSPosed's addition to the legacy API (api:82 lacks it), so
     * it is reached by reflection.
     */
    private static void deoptCallers(ClassLoader cl) {
        Method deopt;
        try {
            deopt = XposedBridge.class.getMethod("deoptimizeMethod", java.lang.reflect.Member.class);
        } catch (Throwable t) {
            log("deopt unavailable (" + t + ") -- inlined callers may bypass the hook");
            return;
        }
        Object[][] sites = {
                {"com.android.nfc.NfcService", "applyRouting", new Class<?>[] {boolean.class}},
                {"com.android.nfc.NfcService", "clearT3tIdentifiersCache", new Class<?>[] {}},
                {"com.android.nfc.NfcService$NfcServiceHandler", "handleMessage", new Class<?>[] {android.os.Message.class}},
        };
        int ok = 0;
        for (Object[] st : sites) {
            String name = st[0] + "." + st[1];
            try {
                Class<?> c = XposedHelpers.findClass((String) st[0], cl);
                Method m = c.getDeclaredMethod((String) st[1], (Class<?>[]) st[2]);
                deopt.invoke(null, m);
                ok++;
            } catch (Throwable t) {
                log("deopt " + name + " FAILED: " + t);   // never fatal: the gap watch still guards
            }
        }
        log("deopt " + ok + "/" + sites.length + " call sites");
    }

    private static void rewrite(XC_MethodHook.MethodHookParam p, Method doEnable) throws Throwable {
        if (!libLoaded) return;
        boolean on = nativeEnabled();
        if (on != armed) {
            armed = on;
            // Counts per run: the Engine waits for THIS run's first "rewrite ok". Static counters
            // kept from the last run meant a Stop -> Start logged nothing until n=250, and the
            // Engine gave up (2026-12-02 22:32).
            rewrites = noSuppress = gaps = relistens = observeRefused = 0;
            if (on) observeOffOnce();
            log(on ? "armed (debug.namedrop.hook=1), native " + (nativeInstalled() ? "ok" : "NOT hooked") + ", " + CAPS
                   : "disarmed (debug.namedrop.hook!=1)");
        }
        if (!on || !nativeInstalled()) return;

        Object prm = p.args[0];
        boolean restart = (Boolean) p.args[1];
        int tech = (Integer) XposedHelpers.callMethod(prm, "getTechMask");
        byte[] ann = (byte[]) XposedHelpers.callMethod(prm, "techAPollingLoopAnnotation");
        if (ann == null || (tech & 1) == 0) return;   // not ours: the framework's own call
        if (java.util.Arrays.equals(ann, GAP)) {
            // Polling OFF (tech 0, no annotation), low-power OFF, reader mode OFF, host routing ON.
            // Reader mode is off, so native makes no NFA_DisableListening: nothing to suppress.
            // NfcService never sees a polling-off request this way, so nothing latches it off
            // (a flags 0x1000 reader mode would, until a flags-0 call airs the default frame).
            doEnable.invoke(p.thisObject, 0, false, false, true, null, null, restart);
            p.setResult(null);
            if (++gaps == 1 || gaps % 50 == 0) log("gap n=" + gaps + " (polling off, listening on)");
            return;
        }
        byte[] extra = (byte[]) XposedHelpers.callMethod(prm, "extraAnnotation");

        // Listening already off (an unhooked reader-mode call got there first, e.g. the app's first
        // re-arm before the Engine armed us): our rewrite keeps reader mode on, so native would
        // never turn it back on. A listen-only call first (reader mode OFF re-enables listening),
        // so the rewrite below sees a reader-mode transition again and its NFA_DisableListening
        // is the one we swallow.
        if (nativeListenTracked() && nativeListenOff()) {
            doEnable.invoke(p.thisObject, 0, false, false, true, null, null, restart);
            if (++relistens == 1 || relistens % 50 == 0)
                log("relisten n=" + relistens + " (listening was off; listen-only call first) -> "
                        + (nativeListenOff() ? "STILL OFF" : "on"));
        }

        long before = nativeSuppressed();
        nativeSetInOurs(true);
        try {
            // tech, low-power OFF, reader mode ON, host routing ON, our annotation(s), restart
            doEnable.invoke(p.thisObject, tech, false, true, true, ann, extra, restart);
        } finally {
            nativeSetInOurs(false);
        }
        p.setResult(null);   // enableDiscovery is void: skip the original

        // Kept = we swallowed this call's NFA_DisableListening, or (reader mode already on, so native
        // made none) the tracked state says listening is on.
        boolean kept = nativeSuppressed() > before || (nativeListenTracked() && !nativeListenOff());
        if (kept) {
            if (++rewrites == 1 || rewrites % 50 == 0) log("rewrite ok n=" + rewrites + " (listening kept, tech " + tech + ")");
        } else if (++noSuppress == 1 || noSuppress % 50 == 0) {
            log("rewrite NO-SUPPRESS n=" + noSuppress + ": NFA_DisableListening not called, listening state unknown");
        }
    }

    private static void log(String s) {
        Log.i(TAG, s);
        try { XposedBridge.log(TAG + ": " + s); } catch (Throwable ignored) { }
    }
}
