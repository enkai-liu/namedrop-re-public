package com.namedrop.ui;

import android.graphics.Bitmap;

/**
 * The whole integration surface. The host (hce-probe) calls these as the real exchange progresses;
 * the demo app calls the same methods from buttons and adb broadcasts.
 *
 * Call every method on the main thread. None of them block.
 *
 * Expected order:
 *   onBumpStarted -> onHandshakeComplete -> [user taps Share / Receive Only] -> onWaiting
 *   -> onCardReceived | onFailed -> dismiss
 *   or: onBumpStarted -> onBumpFizzled (-> onBumpContinued, back on the main path)
 */
public interface NameDropUi {

    /**
     * The iPhone has started talking to us (first boop SELECT). Starts the "charge": the screen
     * blurs and a glow grows from the top edge.
     *
     * @param backdrop a still image of what is on screen right now; the animation distorts it.
     *                 The view scales it to its own size.
     * @param mine     our own card, shown once the pop has played.
     */
    void onBumpStarted(Bitmap backdrop, ContactCard mine);

    /**
     * The bump will not become NameDrop (a plain tag read, or the iPhone moved away before the
     * handshake): the glow rises partway, then sinks back, as on the iPhone. Then onDismissed.
     */
    void onBumpFizzled();

    /** A fizzling bump became NameDrop after all: stop sinking and keep charging. */
    void onBumpContinued();

    /** SNAP handshake finished. Plays the pop (ripple, sound, haptic) and brings in our card. */
    void onHandshakeComplete();

    /** We are waiting on the other phone. Card shows "Waiting..." and a single Cancel button. */
    void onWaiting();

    /** The other side's card arrived. Swaps the poster to theirs. */
    void onCardReceived(ContactCard theirs);

    /** Anything that ends the exchange without a card. {@code message} is the card title. */
    void onFailed(String message);

    /** Fades everything out and reports {@link Listener#onDismissed()} when the screen is clear. */
    void dismiss();

    void setListener(Listener listener);

    /** Taps on the card. The UI changes nothing by itself on a tap: the host decides what follows. */
    interface Listener {
        void onShare();

        void onReceiveOnly();

        void onCancel();

        void onDone();

        /** "Save" on the received card: add their card to the phone's contacts. */
        default void onSave() {
        }

        /** The overlay is fully gone; safe to remove the view or the overlay window. */
        void onDismissed();
    }
}
