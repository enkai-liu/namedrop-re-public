package com.namedrop.card.h3;

import java.util.function.Consumer;

/**
 * Share or Receive Only: the user's choice on the NameDrop poster, for this bump.
 *
 * A real iPhone holds its /Exchange until its user taps. Receive Only is an /Exchange carrying only
 * the TransferID (no FullName, Handle or VCardData). Both the receiver and NameDropSender wait here
 * for the choice the app sends to the Engine (`consent share|receive`), up to WAIT_MS; no choice by
 * then means Receive Only.
 *
 * Off unless the Engine turns it on (the desktop harnesses always share). No android.* imports.
 */
public final class Consent {
    /** Under NameDropSender's 60 s /Exchange timeout, which is also roughly what the iPhone waits. */
    public static final long WAIT_MS = 55_000;

    public static volatile boolean enabled = false;
    private static Boolean choice;   // null = not chosen for this bump

    private Consent() {
    }

    /** A new bump: forget the last choice. */
    public static synchronized void reset() {
        choice = null;
    }

    public static synchronized void set(boolean share) {
        choice = share;
        Consent.class.notifyAll();
    }

    /** True = send our card. Blocks until the user chooses (or WAIT_MS passes, = Receive Only). */
    public static boolean awaitShare(Consumer<String> log) {
        if (!enabled) return true;
        long end = System.currentTimeMillis() + WAIT_MS;
        synchronized (Consent.class) {
            if (choice == null && log != null) log.accept("waiting for the user's Share / Receive Only");
            while (choice == null) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    if (log != null) log.accept("no choice in " + WAIT_MS / 1000 + " s: Receive Only (our card stays here)");
                    return false;
                }
                try {
                    Consent.class.wait(left);
                } catch (InterruptedException e) {
                    return false;
                }
            }
            return choice;
        }
    }
}
