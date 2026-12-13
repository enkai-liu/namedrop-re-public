package com.namedrop.card;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Makes the adb-set configuration (ModeReceiver's statics) survive a process restart.
 *
 * ModeReceiver calls save() after every broadcast; the first onCreate in a process calls restore()
 * once, before anything emits or answers, and logs a RESTORED line. `--es mode reset_config` goes
 * back to the defaults. Disk is only touched here, never from processCommandApdu.
 */
final class TakeConfig {
    private static final String PREFS = "take_config";
    private static volatile boolean restored = false;

    private TakeConfig() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void save(Context c) {
        prefs(c).edit()
                .putString("probe_mode", Probe.getMode().name())
                .putString("emit_arm", EcpEmitter.getArm().name())
                .putInt("cycle_on_ms", EcpEmitter.getCycleOnMs())
                .putInt("cycle_off_ms", EcpEmitter.getCycleOffMs())
                .putBoolean("rotate_payload", EcpEmitter.isRotatePayload())
                .putString("frame", EcpEmitter.getFrameHex())
                .putBoolean("answer_ndef", NameDropHceService.isAnswerNdef())
                .putBoolean("ndef_rotate", NameDropHceService.isRotateNdef())
                .apply();
    }

    static synchronized void restore(Context c) {
        NameDropHceService.init(c);   // before any setAnswerNdef: it toggles the NDEF component
        if (restored) {
            return;
        }
        restored = true;
        try {
            restoreKnobs(c);
        } finally {
            // Once, with the restored value (no-op when it already matches): the component's state
            // must follow answer_ndef even when there is no saved config.
            NdefTagService.setRegistered(c, NameDropHceService.isAnswerNdef());
        }
    }

    private static void restoreKnobs(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains("emit_arm")) {
            Probe.line("CONFIG fresh - no saved take config, running on defaults");
            return;
        }
        try {
            Probe.setMode(Probe.Mode.valueOf(p.getString("probe_mode", Probe.getMode().name())));
            EcpEmitter.setFrameHex(p.getString("frame", EcpEmitter.getFrameHex()));
            EcpEmitter.setRotatePayload(p.getBoolean("rotate_payload", EcpEmitter.isRotatePayload()));
            EcpEmitter.setCycle(p.getInt("cycle_on_ms", 0), p.getInt("cycle_off_ms", 0));
            EcpEmitter.setArm(EcpEmitter.Arm.valueOf(p.getString("emit_arm", EcpEmitter.getArm().name())));
            NameDropHceService.setAnswerNdef(p.getBoolean("answer_ndef", NameDropHceService.isAnswerNdef()));
            NameDropHceService.setRotateNdef(p.getBoolean("ndef_rotate", NameDropHceService.isRotateNdef()));
        } catch (IllegalArgumentException e) {
            Probe.line("CONFIG restore FAILED (" + e + ") - wiping, running on defaults");
            p.edit().clear().apply();
            return;
        }
        Probe.line("CONFIG RESTORED after process start: mode=" + Probe.getMode()
                + " arm=" + EcpEmitter.getArm()
                + " cycle=" + EcpEmitter.getCycleOnMs() + "/" + EcpEmitter.getCycleOffMs()
                + " answer_ndef=" + NameDropHceService.isAnswerNdef()
                + " ndef_rotate=" + NameDropHceService.isRotateNdef());
    }

    /** Back to fresh-install defaults, and forget the saved config. */
    static void reset(Context c) {
        prefs(c).edit().clear().commit();
        Probe.setMode(Probe.Mode.SNAP);
        EcpEmitter.setArm(EcpEmitter.Arm.OFF);
        EcpEmitter.setRotatePayload(true);
        NameDropHceService.setAnswerNdef(true);
        NameDropHceService.setRotateNdef(true);
        Probe.line("CONFIG RESET to defaults (saved config wiped)");
    }
}
