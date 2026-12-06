package com.namedrop.card;

import android.os.Handler;
import android.os.Looper;

/**
 * The emit duty cycle, moved out of MainActivity (2026-12-06) so it can run from NameDropService in
 * the background as well as from the Activity. The rules are unchanged; they are commented where they
 * live in the code below and in the project notes.
 *
 * CYCLE: emit for cycleOnMs, then an OFF step for cycleOffMs. Hooked, the OFF step is a listen-only
 * gap (or a re-arm with the next frame); unhooked, reader mode drops and the card answers.
 * COEXIST: flags 0x1000 re-armed every period.
 *
 * One driver may own the slot at a time: reader mode is one global slot in NfcService.
 */
final class CycleDriver {
    interface Hooks {
        /** Unhooked OFF step: reader mode is down (the Activity re-arms foreground dispatch here). */
        default void onReaderModeDropped(String why) { }

        /** False = do not emit now (always-on: screen off or locked); the driver clears reader mode. */
        default boolean mayEmit() { return true; }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ReaderSlot slot;
    private final Hooks hooks;
    private boolean cyclePhaseOn = false;
    /** The cycle is parked with reader mode off for a Frida injection (NameDropControl.isInjecting). */
    private boolean injectHold;
    /** Parked by mayEmit() == false, with reader mode cleared. */
    private boolean gateHold;
    private boolean running;
    private EcpEmitter.Arm lastAppliedArm = EcpEmitter.Arm.OFF;
    private String lastAppliedFrame = EcpEmitter.getFrameHex();

    CycleDriver(ReaderSlot slot, Hooks hooks) {
        this.slot = slot;
        this.hooks = hooks;
    }

    ReaderSlot slot() {
        return slot;
    }

    boolean isRunning() {
        return running;
    }

    /** True while parked by the screen gate (reader mode cleared). */
    boolean isGateHeld() {
        return gateHold;
    }

    /** The arm or frame changed since the last apply (a mode broadcast); call from a periodic tick. */
    boolean stale() {
        return EcpEmitter.getArm() != lastAppliedArm || !EcpEmitter.getFrameHex().equals(lastAppliedFrame);
    }

    private final Runnable coexistTick = new Runnable() {
        @Override
        public void run() {
            if (EcpEmitter.getArm() != EcpEmitter.Arm.COEXIST) return;
            int period = EcpEmitter.getCycleOnMs() + EcpEmitter.getCycleOffMs();
            if (NameDropHceService.isInSession()) {
                Probe.line("EMIT coexist re-arm DEFERRED - ISO-DEP session in flight");
                handler.postDelayed(this, EcpEmitter.getCycleOffMs());
                return;
            }
            EcpEmitter.cycleFlipFrame();
            EcpEmitter.apply(slot, "cycle-coexist");
            handler.postDelayed(this, period);
        }
    };

    private final Runnable cycleTick = new Runnable() {
        @Override
        public void run() {
            if (EcpEmitter.getArm() != EcpEmitter.Arm.CYCLE) return;
            // Always-on screen gate (the project notes): NfcService applies reader mode
            // only with the screen on and unlocked, and a reader mode still SET below that turns
            // discovery off entirely: no card, no Wallet. So clear it and wait. Never mid-session.
            if (!hooks.mayEmit() && !NameDropHceService.isInSession()) {
                if (!gateHold) {
                    gateHold = true;
                    EcpEmitter.cycleOff(slot);
                    cyclePhaseOn = false;
                    Probe.line("EMIT cycle PAUSED - screen off or locked, reader mode cleared");
                }
                handler.postDelayed(this, 300);
                return;
            }
            if (gateHold) {
                gateHold = false;
                cyclePhaseOn = false;   // resume with a burst at once
                Probe.line("EMIT cycle RESUMED - screen on and unlocked");
            }
            // Frida is attaching to the NFC service and may freeze it for seconds: hold reader mode
            // OFF (the default polling's "ignore" frame keeps Apple Wallet shut), and make no NFC
            // calls at all until the hook is up, so the main thread never blocks on the frozen service.
            if (NameDropControl.isInjecting() && !NameDropHceService.isInSession()) {
                if (!injectHold) {
                    injectHold = true;
                    Probe.line("EMIT cycle HELD - reader mode off while the hook is injected");
                    EcpEmitter.cycleOff(slot);
                    hooks.onReaderModeDropped("inject-hold");
                    cyclePhaseOn = false;
                }
                handler.postDelayed(this, 100);
                return;
            }
            if (injectHold) {
                injectHold = false;
                Probe.line("EMIT cycle RESUMED after the hook injection");
            }
            if (cyclePhaseOn) {
                // The OFF switch is a discovery reconfiguration too, and it tears down an active
                // link just like the ON switch (measured 2026-11-20: it killed a SNAP resume 3/3).
                // Stay ON a little longer instead.
                if (NameDropHceService.isInSession()) {
                    Probe.line("EMIT cycle-off DEFERRED - ISO-DEP session or SNAP resume in flight");
                    handler.postDelayed(this, 100);
                    return;
                }
                if (EcpEmitter.cycleSkipsDefaultFrame()) {
                    // Hooked: never drop reader mode, because plain discovery airs the Pixel's
                    // default 6A01CF0000, which the iPhone does not treat as NameDrop.
                    // Preferred: a listen-only gap (no field, no frame, card on), so the iPhone's
                    // reader can poll us (EcpEmitter.cycleListenGap). The next ON step is then a
                    // real reconfiguration by itself (tech mask 0 -> A), so it bursts.
                    if (EcpEmitter.cycleListenGap(slot)) {
                        // No burst in a gap, so no frame advance: the ON step advances it.
                        cyclePhaseOn = false;
                        handler.postDelayed(this, EcpEmitter.getCycleOffMs());
                        return;
                    }
                    // No gap-capable hook: re-arm with our next frame (field stays up).
                    EcpEmitter.flipAltTech();
                    EcpEmitter.cycleFlipFrame();
                    EcpEmitter.apply(slot, "cycle-rearm");
                    cyclePhaseOn = false;
                    // Keep the short phase. Tried 500/500 (2026-11-29, run 4): the iPhone's reader then
                    // found no gap in our field to poll in (0 activations in a 5 s reader session, vs
                    // ~72 ms under 500/150). evidence take pixel-post-exchange-silence-20261129 runs 3-4.
                    handler.postDelayed(this, EcpEmitter.getCycleOffMs());
                    return;
                }
                EcpEmitter.cycleOff(slot);
                hooks.onReaderModeDropped("cycle-off");
                cyclePhaseOn = false;
                handler.postDelayed(this, EcpEmitter.getCycleOffMs());
            } else {
                // ⚠️ NEVER RAISE OUR FIELD MID-HANDSHAKE. Our own reader field tears down an
                // in-flight ISO-DEP session, and the teardown is reported as reason=0
                // LINK_LOSS -- byte-identical to the phone having walked away.
                if (NameDropHceService.isInSession()) {
                    Probe.line("EMIT cycle-on DEFERRED - ISO-DEP session in flight");
                    handler.postDelayed(this, EcpEmitter.getCycleOffMs());
                    return;
                }
                // Alternate the single usable annotation slot each burst, so BOTH the NameDrop
                // and the AirDrop frame reach the air (the vendor slot suppresses ours).
                if (EcpEmitter.cycleSkipsDefaultFrame()) EcpEmitter.flipAltTech();
                EcpEmitter.cycleFlipFrame();
                EcpEmitter.apply(slot, "cycle-on");
                cyclePhaseOn = true;
                handler.postDelayed(this, EcpEmitter.getCycleOnMs());
            }
        }
    };

    /**
     * Start: begin the new cycle with a burst NOW. Otherwise Start can land in the old cycle's 2 s
     * OFF phase, where reader mode is down and the default frame is on the air for up to 2 s more
     * (2026-11-29 19:15:56: 1.3 s), exactly when the user brings the iPhone over.
     */
    void restartForStart() {
        if (EcpEmitter.getArm() != EcpEmitter.Arm.CYCLE) return;
        if (NameDropHceService.isInSession()) return;   // never re-arm mid-ISO-DEP
        apply("namedrop-start");
    }

    /** Apply the current arm and (re)start its cycle. */
    void apply(String why) {
        // Always tear the cycle down before re-applying, or an arm change leaves an orphaned
        // runnable toggling reader mode underneath the new arm.
        handler.removeCallbacks(cycleTick);
        handler.removeCallbacks(coexistTick);
        running = true;
        lastAppliedArm = EcpEmitter.getArm();
        lastAppliedFrame = EcpEmitter.getFrameHex();
        if (lastAppliedArm != EcpEmitter.Arm.OFF && !hooks.mayEmit()) {
            // Screen off or locked: start parked; the tick resumes it.
            gateHold = false;
            cyclePhaseOn = false;
            if (lastAppliedArm == EcpEmitter.Arm.CYCLE) handler.post(cycleTick);
            return;
        }
        EcpEmitter.apply(slot, why);
        if (lastAppliedArm == EcpEmitter.Arm.CYCLE) {
            cyclePhaseOn = true;
            gateHold = false;
            handler.postDelayed(cycleTick, EcpEmitter.getCycleOnMs());
            Probe.line("EMIT cycle STARTED (" + slot.name() + ") on=" + EcpEmitter.getCycleOnMs()
                    + "ms off=" + EcpEmitter.getCycleOffMs() + "ms"
                    + "   (OFF window = we are a card and the phone can poll us)");
        }
        if (lastAppliedArm == EcpEmitter.Arm.COEXIST) {
            int period = EcpEmitter.getCycleOnMs() + EcpEmitter.getCycleOffMs();
            handler.postDelayed(coexistTick, period);
            Probe.line("EMIT coexist STARTED flags=0x1000 re-arm every " + period + "ms");
        }
        if (lastAppliedArm != EcpEmitter.Arm.OFF && Probe.isObserveWanted()) {
            Probe.line("EMIT ⚠ observe mode is ARMED ON while emitting - "
                    + "these have never been run together; treat the take as exploratory");
        }
    }

    /** Wake a parked gate at once (screen just unlocked) instead of at the next 300 ms poll. */
    void poke() {
        if (gateHold) {
            handler.removeCallbacks(cycleTick);
            handler.post(cycleTick);
        }
    }

    /** Screen went off: clear reader mode now, before NfcService computes the locked state. */
    void screenOff() {
        if (!running || EcpEmitter.getArm() == EcpEmitter.Arm.OFF) return;
        if (!gateHold) {
            gateHold = true;
            cyclePhaseOn = false;
            EcpEmitter.cycleOff(slot);
            Probe.line("EMIT cycle PAUSED - screen off, reader mode cleared");
        }
        handler.removeCallbacks(cycleTick);
        handler.postDelayed(cycleTick, 300);
    }

    /** Stop cycling; with clear, also drop reader mode. */
    void stop(boolean clear) {
        handler.removeCallbacks(cycleTick);
        handler.removeCallbacks(coexistTick);
        running = false;
        cyclePhaseOn = false;
        gateHold = false;
        lastAppliedArm = EcpEmitter.Arm.OFF;
        if (clear) {
            try {
                slot.disable();
            } catch (Exception e) {
                Probe.line("EMIT stop: clear (" + slot.name() + ") FAILED: " + e);
            }
        }
    }
}
