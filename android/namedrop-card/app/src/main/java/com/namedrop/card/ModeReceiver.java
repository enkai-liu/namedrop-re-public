package com.namedrop.card;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Drive the card's settings from adb. The -p is required: without it the broadcast is implicit,
 * manifest receivers don't get it, and it still reports success.
 *
 *   adb shell am broadcast -p com.namedrop.card \
 *       -a com.namedrop.card.SET_MODE --es mode emit_cycle
 */
public class ModeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        // A broadcast can be what starts our process; restore first so the saved values don't overwrite it.
        TakeConfig.restore(context);
        apply(context, intent);
        // Persist the change, so a process restart comes back the same way (TakeConfig).
        TakeConfig.save(context);
    }

    private void apply(Context context, Intent intent) {
        // `--ez answer_ndef false` refuses Background Tag Reading with 6A82, like the PM3 firmware.
        if (intent.hasExtra("answer_ndef")) {
            NameDropHceService.setAnswerNdef(intent.getBooleanExtra("answer_ndef", true));
        }

        String mode = intent.getStringExtra("mode");
        if (mode == null) {
            return;
        }
        switch (mode.toLowerCase()) {
            // Back to fresh-install defaults (the config persists across restarts, see TakeConfig).
            case "reset_config":
                TakeConfig.reset(context);
                break;
            // The emit arm. This sets the request; the foreground Activity (or the service) calls NfcAdapter.
            case "emit_off":
                EcpEmitter.setArm(EcpEmitter.Arm.OFF);
                break;
            // Burst, then silence so the iPhone can raise its own field and poll us. --ei on_ms / --ei off_ms
            // tune it.
            case "emit_cycle":
                EcpEmitter.setCycle(intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                if (intent.hasExtra("nd_per_ad")) {
                    EcpEmitter.setNamedropPerAirdrop(intent.getIntExtra("nd_per_ad", 1));
                }
                EcpEmitter.setArm(EcpEmitter.Arm.CYCLE);
                break;
            // The hooked timing (on = burst, off = listen-only gap), persisted. --ei on_ms 0 restores the defaults.
            case "hooked_cycle":
                NameDropControl.setHookedCycle(context, intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                break;
            default:
                Probe.line("unknown mode: " + mode);
        }
    }
}
