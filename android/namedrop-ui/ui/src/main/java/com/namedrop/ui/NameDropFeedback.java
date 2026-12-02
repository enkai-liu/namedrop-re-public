package com.namedrop.ui;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;

/**
 * Sound and haptics for the two beats of the animation: the charge (a quiet rising swell) and the
 * pop (a short bright hit over a low thump).
 *
 * Both sounds are synthesised here at start-up. Nothing is loaded from a file and nothing is copied
 * from Apple's audio: only the shape (about 1.3 s of rise, then a ~0.4 s hit) follows the reference.
 */
public final class NameDropFeedback {
    private static final String TAG = "NameDropUi";
    private static final int SR = 44100;

    public boolean soundEnabled = true;
    public boolean hapticsEnabled = true;

    private final Vibrator vibrator;
    private final VibrationAttributes vibAttrs;
    private AudioTrack swell;
    private AudioTrack hit;

    public NameDropFeedback(Context context) {
        Vibrator v = null;
        try {
            VibratorManager vm = context.getSystemService(VibratorManager.class);
            if (vm != null) v = vm.getDefaultVibrator();
        } catch (RuntimeException e) {
            Log.w(TAG, "no vibrator: " + e);
        }
        vibrator = v;
        // HARDWARE_FEEDBACK, not NOTIFICATION: Android drops NOTIFICATION-usage vibrations while the
        // ringer is on silent (the Pixel's usual state, 2026-11-29: no haptic at all on a bump), and
        // HARDWARE_FEEDBACK is also on the allow-list for apps that are not in the foreground, which
        // is the case once this runs from an overlay. Like an iPhone, the haptic now plays on silent;
        // the sound still follows the ringer (USAGE_ASSISTANCE_SONIFICATION is muted on silent).
        vibAttrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK);
        try {
            swell = track(synthSwell());
            hit = track(synthHit());
        } catch (RuntimeException e) {
            Log.w(TAG, "audio unavailable: " + e);
        }
    }

    /** Start of the bump: quiet rise, gentle ramping buzz. */
    public void charge() {
        play(swell);
        if (!canVibrate()) return;
        try {
            if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE)) {
                vibrator.vibrate(VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, 0.35f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, 0.6f, 150)
                        .compose(), vibAttrs);
            } else {
                long[] t = {0, 300, 300, 300, 300};
                int[] a = {0, 30, 60, 100, 150};
                vibrator.vibrate(VibrationEffect.createWaveform(t, a, -1), vibAttrs);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "charge haptic failed: " + e);
        }
    }

    /** The pop: cut the swell, play the hit, one sharp click and a thud. */
    public void pop() {
        stop(swell);
        play(hit);
        if (!canVibrate()) return;
        try {
            vibrator.cancel();
            if (vibrator.areAllPrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    VibrationEffect.Composition.PRIMITIVE_THUD)) {
                vibrator.vibrate(VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.8f, 40)
                        .compose(), vibAttrs);
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(45, 255), vibAttrs);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "pop haptic failed: " + e);
        }
    }

    /** Stops anything still playing. Call when the exchange is abandoned mid-charge. */
    public void cancel() {
        stop(swell);
        if (vibrator != null) {
            try {
                vibrator.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void release() {
        cancel();
        if (swell != null) swell.release();
        if (hit != null) hit.release();
        swell = null;
        hit = null;
    }

    private boolean canVibrate() {
        return hapticsEnabled && vibrator != null && vibrator.hasVibrator();
    }

    private void play(AudioTrack t) {
        if (!soundEnabled || t == null) return;
        try {
            if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.stop();
            t.reloadStaticData();
            t.play();
        } catch (RuntimeException e) {
            Log.w(TAG, "play failed: " + e);
        }
    }

    private void stop(AudioTrack t) {
        if (t == null) return;
        try {
            if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.stop();
        } catch (RuntimeException ignored) {
        }
    }

    private static AudioTrack track(short[] pcm) {
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.length * 2)
                .build();
        t.write(pcm, 0, pcm.length);
        return t;
    }

    /** 1.3 s: a tone gliding upward with a soft octave above it, getting louder. */
    static short[] synthSwell() {
        double len = 1.3;
        int n = (int) (SR * len);
        short[] out = new short[n];
        double phase = 0;
        for (int i = 0; i < n; i++) {
            double p = i / (double) n;
            double f = 196 + 330 * p * p;
            phase += 2 * Math.PI * f / SR;
            double amp = 0.05 * p * p * p;
            double tail = Math.min(1.0, (n - i) / (SR * 0.03));
            double s = Math.sin(phase) * 0.7 + Math.sin(2 * phase) * 0.3 * p;
            out[i] = (short) (s * amp * tail * 32767);
        }
        return out;
    }

    /** 0.45 s: a low thump under a two-note chime, fast attack, exponential decay. */
    static short[] synthHit() {
        double len = 0.45;
        int n = (int) (SR * len);
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            double t = i / (double) SR;
            double attack = Math.min(1.0, t / 0.004);
            double thump = Math.sin(2 * Math.PI * (110 - 40 * t) * t) * Math.exp(-t * 16) * 0.85;
            double chime = Math.sin(2 * Math.PI * 740 * t) * Math.exp(-t * 8) * 0.34
                    + Math.sin(2 * Math.PI * 1110 * t) * Math.exp(-t * 11) * 0.20;
            double tail = Math.min(1.0, (n - i) / (SR * 0.03));
            double s = (thump + chime) * attack * tail * 0.75;
            out[i] = (short) (Math.max(-1, Math.min(1, s)) * 32767);
        }
        return out;
    }
}
