package com.namedrop.card.root;

import android.os.IBinder;

/** Is the screen on and unlocked? Read as root through the hidden power and window services. */
final class ScreenGate {
    private Object power, window;
    private java.lang.reflect.Method isInteractive, isKeyguardLocked;
    private boolean broken = false;

    private static Object iface(String svc, String stub) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, svc);
        if (b == null) throw new IllegalStateException("no '" + svc + "' service");
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    /** True when the screen is on and the keyguard is not showing. Fails closed. */
    boolean screenOk() {
        if (broken) return false;
        try {
            if (power == null) {
                power = iface("power", "android.os.IPowerManager$Stub");
                isInteractive = power.getClass().getMethod("isInteractive");
                window = iface("window", "android.view.IWindowManager$Stub");
                isKeyguardLocked = window.getClass().getMethod("isKeyguardLocked");
            }
            return (Boolean) isInteractive.invoke(power) && !(Boolean) isKeyguardLocked.invoke(window);
        } catch (Exception e) {
            broken = true;
            return false;
        }
    }
}
