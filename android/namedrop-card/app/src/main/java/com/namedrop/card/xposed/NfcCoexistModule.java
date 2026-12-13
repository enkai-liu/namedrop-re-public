package com.namedrop.card.xposed;

import android.util.Log;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed module: the NFC coexist hook. With it the Pixel emits our ECP annotation and stays an HCE
 * card at the same time. Runs inside com.google.android.nfc (scope: res/values/xposed.xml).
 *
 *  1. Java: wrap NativeNfcManager.enableDiscovery(params, restart). If the params carry a tech-A
 *     annotation (only our app sets one), call native doEnableDiscovery with reader mode on, host
 *     routing on and low-power off.
 *  2. Native (cpp/nd_nfc_hook.cpp): swallow the NFA_DisableListening() that reader mode makes
 *     inside that call, so the card keeps listening.
 *  3. Listen-only gap: a tech-A reader mode carrying the {@link #GAP} marker becomes discovery with
 *     polling off (no field, no frame) and host routing on, so an iPhone's reader can poll us.
 *  4. Observe mode off while armed: Google Wallet keeps re-enabling observe mode as the default
 *     service, and then the NFCC answers nothing. Every setObserveModeInternal(true, ...) becomes
 *     (false, ...), and arming turns it off once.
 *
 * Inactive unless our engine runs: root/Engine sets debug.namedrop.hook=1 on start and 0 on stop.
 * If the native half didn't load, it never rewrites (move 1 alone would leave no card).
 *
 * Logs to tag NDHOOK, which root/Engine reads: "armed", "disarmed", "rewrite ok", "rewrite
 * NO-SUPPRESS" (native half didn't fire: treat as failed), "gap n=". "loaded" and "armed" carry
 * {@link #CAPS}, since after an APK update the NFC service runs the old module until a reboot.
 */
public final class NfcCoexistModule implements IXposedHookLoadPackage {
    static final String NFC_PKG = "com.google.android.nfc";
    static final String TAG = "NDHOOK";
    /** Capabilities, logged on load and on arm. Keep "caps: gap" in step with root/Engine. */
    static final String CAPS = "caps: gap, observe-off";
    /** The app's listen-only gap marker, "NDGAP\0" (EcpEmitter.GAP_ANNOTATION_HEX). */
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

    /** At arm: observe mode may already be on. Done off the NFC thread. */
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
     * Callers that ART compiled with enableDiscovery inlined bypass the hook, so send each call site
     * back to the interpreter. The call sites come from dexdump of NfcNciApexGoogle; re-check after an
     * NFC module update. The Engine's gap watch still catches a bypass (HOOK_BYPASSED).
     * XposedBridge.deoptimizeMethod is an LSPosed addition, so it's reached by reflection.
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
            // Reset per run: the Engine waits for this run's first "rewrite ok".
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
            // Polling off (tech 0, no annotation), low-power off, reader mode off, host routing on. With
            // reader mode off there's no NFA_DisableListening to suppress, and NfcService never sees a
            // polling-off request it could latch.
            doEnable.invoke(p.thisObject, 0, false, false, true, null, null, restart);
            p.setResult(null);
            if (++gaps == 1 || gaps % 50 == 0) log("gap n=" + gaps + " (polling off, listening on)");
            return;
        }
        byte[] extra = (byte[]) XposedHelpers.callMethod(prm, "extraAnnotation");

        // Listening is already off (an unhooked reader-mode call got there first), and our rewrite keeps
        // reader mode on, so native would never turn it back on. Do a listen-only call first, so the
        // rewrite below is a reader-mode transition again and we swallow its NFA_DisableListening.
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
