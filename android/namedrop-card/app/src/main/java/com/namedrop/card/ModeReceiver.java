package com.namedrop.card;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Lets the Step 2 ladder be driven from adb without a rebuild. The -p is
 * required: without it the broadcast is implicit, and Android has not delivered
 * implicit broadcasts to manifest-declared receivers since Oreo. It still
 * reports "Broadcast completed: result=0", so the failure is silent and the
 * card answers in whatever mode it was already in. Measured 2026-08-04.
 *
 *   adb shell am broadcast -p com.namedrop.card \
 *       -a com.namedrop.card.SET_MODE --es mode ok
 *   ... --es mode select_fail
 *   ... --es mode c11
 *   ... --es mode clear
 *   ... --es mode observe_on   / observe_off
 */
public class ModeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        // A broadcast can be the first thing to start our process, and a restore that ran
        // AFTER it would overwrite the new values with the old saved ones.
        TakeConfig.restore(context);
        apply(context, intent);
        // Persist whatever the broadcast changed, so a process restart (split screen,
        // swiping the task) comes back armed the same way. See TakeConfig.
        TakeConfig.save(context);
    }

    private void apply(Context context, Intent intent) {
        // Read the frame BEFORE the mode null-check, and before the switch: it is
        // an independent knob, so `--es frame <hex>` alone must work (to re-arm the
        // CRC A/B without disturbing the arm), and when both are present the frame
        // must be in place before the arm that will emit it.
        String frame = intent.getStringExtra("frame");
        if (frame != null) {
            EcpEmitter.setFrameHex(frame);
        }

        // Independent of the arm, and read here for the same reason as `frame`:
        // the NDEF record is what the CARD says, while the arm is what the
        // EMITTER sends, and the activation-decay question needs to vary one
        // without disturbing the other. `--ez ndef_rotate false` pins the record
        // and is the control arm for the tag-content debounce hypothesis.
        if (intent.hasExtra("ndef_rotate")) {
            NameDropHceService.setRotateNdef(intent.getBooleanExtra("ndef_rotate", true));
        }

        // `--ez answer_ndef false` refuses Background Tag Reading with 6A82, which is
        // what the PM3 firmware has always done (hf_namedrop.c:84) and what this card
        // never did. Separate from the arm and from ndef_rotate for the usual reason:
        // one variable per knob, so a null stays attributable.
        if (intent.hasExtra("answer_ndef")) {
            NameDropHceService.setAnswerNdef(intent.getBooleanExtra("answer_ndef", true));
        }

        String mode = intent.getStringExtra("mode");
        if (mode == null) {
            return;
        }
        switch (mode.toLowerCase()) {
            case "ok":
                Probe.setMode(Probe.Mode.OK);
                break;
            case "select_fail":
                Probe.setMode(Probe.Mode.SELECT_FAIL);
                break;
            case "c11":
                Probe.setMode(Probe.Mode.C11);
                break;
            // The boop/SNAP applet (gap #2). `ok` is its control arm -- it answers
            // the ServerInfo push with a bare 9000, reproducing the behaviour iOS
            // met when it fell back to NDEF on 2026-08-15.
            case "snap":
                Probe.setMode(Probe.Mode.SNAP);
                break;
            // Via a FOREGROUND SERVICE, not directly: a cached process gets frozen, and
            // the probe by construction runs while the operator is in the Quick Share
            // UI. The 2026-09-12 take lost everything after 12 s to exactly that.
            case "connect": {
                // Bench check of the reader-role sender path (2026-11-29): the engine's mDNS watch +
                // QUIC client, as after a SnapReader RESUMED. `--es uuid <peer listener>`.
                String uuid = intent.getStringExtra("uuid");
                Probe.line("MODE connect " + uuid + " (as after a reader-side SNAP)");
                NameDropControl.sendConnect(uuid);
                break;
            }
            case "send_text": {
                // Bench / first-take helper (2026-11-29): queue a small text file to SEND on the next bump,
                // without the UI. `--es text "..."` (default "Hello from the Pixel"), `--es name x.txt`.
                String text = intent.getStringExtra("text");
                String name = intent.getStringExtra("name");
                final String body = text == null ? "Hello from the Pixel" : text;
                final String fn = name == null ? "pixel-note.txt" : name;
                final Context app = context.getApplicationContext();
                final PendingResult pr = goAsync();
                new Thread(() -> {
                    try {
                        java.io.File f = new java.io.File(app.getCacheDir(), fn);
                        try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                            o.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                        OutgoingFiles.add(app, android.net.Uri.fromFile(f), "text/plain");
                        f.delete();
                    } catch (Exception e) {
                        Probe.line("MODE send_text FAILED: " + e);
                    } finally {
                        pr.finish();
                    }
                }, "send-text").start();
                break;
            }
            case "send_clear":
                OutgoingFiles.clear(true);
                Probe.line("MODE send_clear: outgoing queue emptied");
                break;
            case "card_offers_files":
                OutgoingFiles.setCardOffers(intent.getBooleanExtra("on", true));
                break;
            case "mint_uuid":
                // Bench check (2026-11-29): hand out a listener UUID exactly as an NFC handshake does,
                // so the engine's announce switch + goodbye can be watched without an iPhone.
                SnapIdentity.forHandshake();
                Probe.line("MODE mint_uuid -> " + SnapIdentity.current() + " (rotate=" + SnapIdentity.rotate + ")");
                break;
            case "clear":
                Probe.clear();
                Probe.line("LOG CLEARED");
                break;
            // The take config persists across process restarts (TakeConfig); this is
            // the way back to fresh-install defaults.
            case "reset_config":
                TakeConfig.reset(context);
                break;
            // Always-on overlay check without an iPhone (BumpOverlay.demo).
            case "overlay_demo":
                NameDropService.overlayDemo();
                break;
            // Secondary path to the observe-mode arm. The button on the Pixel is
            // the primary one, because the A/B runs at the PN532 on the Linux box
            // and there is no adb there. This only sets the request; the
            // Activity's 1 s watchdog is what actually calls into NfcAdapter,
            // since the call only takes while we hold the preferred service.
            case "observe_on":
                Probe.setObserveWanted(true);
                Probe.line("OBSERVE ARM = ON (via broadcast)");
                break;
            case "observe_off":
                Probe.setObserveWanted(false);
                Probe.line("OBSERVE ARM = OFF (via broadcast)");
                break;
            // The ECP-emit arms. Same split as observe mode and for the same
            // reason: enableReaderMode is bound to a foreground Activity, so the
            // broadcast can only set the REQUEST and the Activity's watchdog is
            // what calls into NfcAdapter. Setting it from adb matters because the
            // emit take is scored on the Linux box against a PM3 sniff, and
            // reaching across to tap a button on the phone mid-take is exactly
            // how geometry gets disturbed.
            //
            //   --es mode emit_u    tech mask != 0, predicted ACCEPTED
            //   --es mode emit_p    tech mask == 0, predicted REJECTED unprivileged
            //   --es mode emit_off  reader mode off, HCE host routing returns
            //   --es mode emit_u --es frame 6a02890500010001c0ffeebeef696e5c
            case "emit_u":
                EcpEmitter.setArm(EcpEmitter.Arm.UNPRIV);
                break;
            case "emit_p":
                EcpEmitter.setArm(EcpEmitter.Arm.PRIV);
                break;
            case "emit_off":
                EcpEmitter.setArm(EcpEmitter.Arm.OFF);
                break;
            // Both frames in one call: NameDrop in the main annotation slot, AirDrop in the
            // _VENDOR_EXTENSION slot. ⚠️ The vendor slot's semantics are UNKNOWN -- settle it on
            // the PM3 sniff (free, no iPhone) by counting distinct frames on the air before
            // spending taps.
            case "emit_both":
                EcpEmitter.setArm(EcpEmitter.Arm.BOTH);
                break;
            // The arm an iPhone test needs: burst, then go silent so the phone can raise its own
            // field and poll us. --ei on_ms / --ei off_ms tune it without a rebuild.
            // --ez rotate false pins the payload, which is the CONTROL arm for the
            // debounce hypothesis: it should produce one glow and then nothing.
            case "emit_cycle":
                if (intent.hasExtra("rotate")) {
                    EcpEmitter.setRotatePayload(intent.getBooleanExtra("rotate", true));
                }
                EcpEmitter.setCycle(intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                if (intent.hasExtra("nd_per_ad")) {
                    EcpEmitter.setNamedropPerAirdrop(intent.getIntExtra("nd_per_ad", 1));
                }
                EcpEmitter.setArm(EcpEmitter.Arm.CYCLE);
                break;
            // The HOOKED NameDrop timing (on = burst, off = listen-only gap), persisted across Start.
            // For the gap-length A/B; --ei on_ms 0 restores the default (HOOKED_ON_MS/OFF_MS, 500/300).
            case "hooked_cycle":
                NameDropControl.setHookedCycle(context, intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                break;
            // Emit + card together, no toggle (flags 0x1000). Needs
            // `adb shell pm grant com.namedrop.card android.permission.WRITE_SECURE_SETTINGS`.
            // Re-arms every on_ms+off_ms, so the same --ei values as emit_cycle give the same
            // frame cadence -- the A/B then differs only in card availability.
            case "emit_coexist":
                if (intent.hasExtra("rotate")) {
                    EcpEmitter.setRotatePayload(intent.getBooleanExtra("rotate", true));
                }
                EcpEmitter.setCycle(intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                EcpEmitter.setArm(EcpEmitter.Arm.COEXIST);
                break;
            default:
                Probe.line("unknown mode: " + mode);
        }
    }
}
