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
        // `--es frame <hex>` is independent of the mode, and must be set before the arm that emits it.
        String frame = intent.getStringExtra("frame");
        if (frame != null) {
            EcpEmitter.setFrameHex(frame);
        }

        // `--ez ndef_rotate false` pins the NDEF record instead of rotating it.
        if (intent.hasExtra("ndef_rotate")) {
            NameDropHceService.setRotateNdef(intent.getBooleanExtra("ndef_rotate", true));
        }

        // `--ez answer_ndef false` refuses Background Tag Reading with 6A82, like the PM3 firmware.
        if (intent.hasExtra("answer_ndef")) {
            NameDropHceService.setAnswerNdef(intent.getBooleanExtra("answer_ndef", true));
        }

        String mode = intent.getStringExtra("mode");
        if (mode == null) {
            return;
        }
        switch (mode.toLowerCase()) {
            case "connect": {
                // Test the reader-role sender path (the engine's mDNS watch + QUIC client) without a bump.
                // `--es uuid <peer listener>`.
                String uuid = intent.getStringExtra("uuid");
                Probe.line("MODE connect " + uuid + " (as after a reader-side SNAP)");
                NameDropControl.sendConnect(uuid);
                break;
            }
            case "send_text": {
                // Queue a small text file to send on the next bump, without the UI.
                // `--es text "..."` (default "Hello from the Pixel"), `--es name x.txt`.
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
                // Hand out a listener UUID as an NFC handshake would, to watch the engine's announce without an iPhone.
                SnapIdentity.forHandshake();
                Probe.line("MODE mint_uuid -> " + SnapIdentity.current() + " (rotate=" + SnapIdentity.rotate + ")");
                break;
            case "clear":
                Probe.clear();
                Probe.line("LOG CLEARED");
                break;
            // Back to fresh-install defaults (the config persists across restarts, see TakeConfig).
            case "reset_config":
                TakeConfig.reset(context);
                break;
            // Test the always-on overlay without an iPhone (BumpOverlay.demo).
            case "overlay_demo":
                NameDropService.overlayDemo();
                break;
            // The emit arm. This sets the request; the foreground Activity (or the service) calls NfcAdapter.
            case "emit_off":
                EcpEmitter.setArm(EcpEmitter.Arm.OFF);
                break;
            // Burst, then silence so the iPhone can raise its own field and poll us. --ei on_ms / --ei off_ms
            // tune it; --ez rotate false pins the payload.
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
            // The hooked timing (on = burst, off = listen-only gap), persisted. --ei on_ms 0 restores the defaults.
            case "hooked_cycle":
                NameDropControl.setHookedCycle(context, intent.getIntExtra("on_ms", 0), intent.getIntExtra("off_ms", 0));
                break;
            default:
                Probe.line("unknown mode: " + mode);
        }
    }
}
