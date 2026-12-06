package com.namedrop.card.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;

import java.io.File;
import java.nio.file.Files;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The iOS-look bump animation's state machine, shared by the app's HomeScreen and the always-on
 * overlay that plays it over any other app (BumpOverlay). Moved out of HomeScreen 2026-12-06,
 * behaviour unchanged. It owns a NameDropView and drives it from what the card and the engine report:
 *   SNAP starts (boop SELECT / our reader)   -> onBumpStarted (the charge); tag reads: nothing
 *   redirect (6A88), either role             -> expectHandshakeAt (aim the climb)
 *   handshake (resume), either role          -> onHandshakeComplete (finish the climb, pop)
 *   SNAP over with no handshake              -> onBumpFizzled (partial glow, sinks back)
 *   a new SNAP while it is sinking           -> onBumpContinued
 *   PEER (iPhone tapped Share, QUIC is up)    -> onHandshakeComplete if not yet
 *   RECEIVED / failed()                      -> onCardReceived / onFailed
 */
public final class IosBump {
    /** What the card and engine report; HomeScreen.Host extends it. */
    public interface Source {
        boolean isEngaged();
        /** A NameDrop bump (SNAP) is in flight. Never true for a plain tag read. */
        boolean iPhoneInSession();
        /** A card activation (any kind) is live right now. */
        boolean cardActive();
        /** SystemClock.uptimeMillis() of the latest activation's first APDU; 0 = none. */
        long lastActivationAt();
        long handshakeCount();
        long redirectCount();
        long lastRedirectAt();
        File lastCardFile();
    }

    /** Where the still behind the glow comes from. */
    public interface Stills {
        /** A still that is ready now (taken while idle), or null. The animation takes ownership. */
        Bitmap ready();

        /** Take one now, asynchronously; deliver on the main thread. */
        void capture(Consumer<Bitmap> done);

        /** Called while idle and engaged (HomeScreen keeps one ready; the overlay does not). */
        default void keepFresh(long now) { }
    }

    public interface Events {
        /** The view just started a bump (the overlay attaches its window here). */
        default void onStarted() { }

        /** The view finished dismissing (the overlay removes its window here). */
        default void onDismissed() { }

        /** The user tapped Save on their card. */
        void save(ContactCard theirs);

        /** Share (true) or Receive Only (false): tell the Engine, which holds our /Exchange for it. */
        default void onChoice(boolean share) { }

        /** An iPhone connected but no card came back within PEER_TIMEOUT_MS. */
        default void onPeerTimeout(IosBump b) {
            b.failed();
        }
    }

    /**
     * The iPhone glows on hearing our NameDrop frame, then activates us ~165–195 ms later (run 3,
     * 2026-11-29); our first sign of it is that activation. Start our charge this far back to match.
     */
    private static final long IOS_LEAD_MS = 180;
    /** A SNAP attempt counts as broken off once no SNAP state has been live for this long. */
    private static final long IOS_FIZZLE_GRACE_MS = 300;
    /**
     * The resume lands this long after the redirect, in both roles: card 0.93 / 1.10 s, reader
     * 1.17 / 1.11 s (2026-11-29 18:50). The glow is aimed to arrive just under the top then.
     */
    private static final long REDIRECT_TO_HANDSHAKE_MS = 1050;
    /** No QUIC within this long after the bump: the iPhone never tapped Share (or gave up). */
    private static final long IOS_GIVE_UP_MS = 20_000;
    /** Backstop for sendWaitingSince: NameDropSender's 60 s /Exchange timeout plus connect time. */
    private static final long SEND_WAIT_CAP_MS = 75_000;
    /** An iPhone connected but no card arrived within this long: the exchange failed. */
    static final long PEER_TIMEOUT_MS = 60_000;   // both users may take their time to tap (Consent waits 55 s)

    private final Source src;
    private final Stills stills;
    private final Supplier<ContactCard> me;
    private final Events events;
    private final com.namedrop.ui.NameDropView view;

    private boolean wasInSession, handshake, userChose, fizzled;
    /** This bump: what we chose, and whether the iPhone's /Exchange came without a card (its Receive Only). */
    private boolean shared, peerNoCard;
    private long bumpAt, lastSnapAt;
    private long lastHandshakes = -1, lastRedirects = -1;
    /** Their card, held until the user has tapped Receive Only / Share. */
    private com.namedrop.ui.ContactCard theirsShown;
    private ContactCard theirs;
    private long receivedAt, peerAt;
    private boolean awaitingCard;
    /**
     * We are the sender (our reader caught the iPhone) and our /Ask or /Exchange is waiting on the
     * iPhone, which holds the reply until its user taps Share. That can take far longer than
     * IOS_GIVE_UP_MS (24.4 s on 2026-12-02: we showed "Sharing Cancelled", then the card landed).
     * While it is set we wait for the engine's own outcome (NameDropSender times out at 60 s).
     */
    private long sendWaitingSince;

    public IosBump(Context c, Source src, Stills stills, Supplier<ContactCard> me, Events events) {
        this.src = src;
        this.stills = stills;
        this.me = me;
        this.events = events;
        view = new com.namedrop.ui.NameDropView(c);
        // The charge clock starts at the boop SELECT minus IOS_LEAD_MS, and the SNAP resume lands
        // ~1.0 s after that SELECT (1.01 / 1.04 s, 2026-11-28), i.e. ~1.2 s into the charge. The glow
        // never tops out before the handshake (NameDropView.approach): it slows near the top, and the
        // handshake (pushed from the HCE service the moment the resume arrives) finishes the climb
        // and pops on arrival. 0.9 s left it waiting at the top ~0.5 s (user, 2026-11-29).
        view.setChargeSeconds(1.15f);
        view.setListener(new com.namedrop.ui.NameDropUi.Listener() {
            // As on an iPhone: the poster asks Receive Only / Share and keeps asking until tapped.
            // Their card is shown (with Done) only once both the tap and the card have happened.
            // The engine has already answered /Exchange with our card either way: the choice is
            // cosmetic for now.
            @Override public void onShare() { chose(true); }
            @Override public void onReceiveOnly() { chose(false); }
            @Override public void onCancel() { view.dismiss(); }
            @Override public void onDone() { view.dismiss(); }
            @Override public void onSave() {
                if (theirs != null) events.save(theirs);
                view.dismiss();
            }
            @Override public void onDismissed() {
                bumpAt = 0;
                fizzled = false;
                handshake = false;
                userChose = false;
                theirsShown = null;
                peerNoCard = false;
                events.onDismissed();
            }
        });
    }

    public com.namedrop.ui.NameDropView view() {
        return view;
    }

    public boolean isActive() {
        return view.isActive() || bumpAt > 0;
    }

    /** Waiting for their card after the iPhone connected (HomeScreen shows "Exchanging cards…"). */
    public boolean awaitingCard() {
        return awaitingCard;
    }

    public long peerAt() {
        return peerAt;
    }

    public void clearAwaiting() {
        awaitingCard = false;
    }

    private void chose(boolean share) {
        userChose = true;
        shared = share;
        events.onChoice(share);   // releases our held /Exchange, with or without our card
        if (theirsShown != null) view.onCardReceived(theirsShown);
        else if (peerNoCard) finishNoCard();
        else view.onWaiting();
    }

    /** The iPhone chose Receive Only: nothing to show but how it ended. */
    private void finishNoCard() {
        view.onFinished(shared ? "Contact Shared" : "Nothing Shared");
    }

    static com.namedrop.ui.ContactCard iosCard(ContactCard c) {
        String line = !c.phone.isEmpty() ? c.phone : !c.email.isEmpty() ? c.email : null;
        return new com.namedrop.ui.ContactCard(c.fullName(), line, c.photo());
    }

    public ContactCard readLastCard() {
        try {
            File f = src.lastCardFile();
            return f == null ? null : ContactCard.parse(Files.readAllBytes(f.toPath()));
        } catch (Exception e) {
            return null;
        }
    }

    /** The exchange failed (HomeScreen's fail(), or the overlay's own timeout). */
    public void failed() {
        awaitingCard = false;
        if (view.isActive()) view.onFailed("Sharing Failed");
    }

    /** Engine events that move the animation. Contacts mode only: Files shows no poster. */
    public void onEngineEvent(String tag, String detail, boolean contacts) {
        long now = SystemClock.uptimeMillis();
        switch (tag) {
            case "PEER":
                if (!contacts) break;
                peerAt = now;
                awaitingCard = true;
                if (bumpAt > 0 && !handshake) {
                    handshake = true;   // the iPhone connected: the handshake is certainly over
                    view.onHandshakeComplete();
                }
                break;
            case "RECEIVED":
                awaitingCard = false;
                sendWaitingSince = 0;
                receivedAt = now;
                theirs = readLastCard();
                if (bumpAt > 0 && theirs != null) {
                    theirsShown = iosCard(theirs);
                    if (userChose) view.onCardReceived(theirsShown);
                }
                break;
            case "NOCARD":
                // The iPhone's /Exchange carried only a TransferID: its user chose Receive Only.
                // The exchange is over: stop waiting (and keep the give-up timer off it).
                peerNoCard = true;
                awaitingCard = false;
                sendWaitingSince = 0;
                receivedAt = now;
                if (bumpAt > 0 && userChose) finishNoCard();
                break;
            case "SEND":
                if (detail.startsWith("connecting")) sendWaitingSince = now;
                // "done … exchange=200" comes ~40 ms BEFORE its RECEIVED: keep waiting until RECEIVED,
                // or the give-up fires in that gap (2026-12-02 22:32:57, "Sharing Cancelled" with the
                // card already in). Any other outcome ends the wait.
                else if (detail.startsWith("failed")
                        || (detail.startsWith("done") && !detail.contains("exchange=200"))) sendWaitingSince = 0;
                break;
            default:
                break;
        }
    }

    /** The last card received, if any (HomeScreen's "Card exchanged" line). */
    public ContactCard theirs() {
        return theirs;
    }

    public long receivedAt() {
        return receivedAt;
    }

    /** One step; call every ~150 ms and on every card activation. */
    public void tick(boolean contacts) {
        long now = SystemClock.uptimeMillis();
        boolean sess = src.isEngaged() && src.iPhoneInSession();
        long rd = src.redirectCount();
        boolean newRedirect = lastRedirects >= 0 && rd != lastRedirects;
        lastRedirects = rd;
        long hs = src.handshakeCount();
        boolean newHandshake = lastHandshakes >= 0 && hs != lastHandshakes;
        lastHandshakes = hs;
        if (awaitingCard && now - peerAt > PEER_TIMEOUT_MS) {
            awaitingCard = false;
            events.onPeerTimeout(this);
        }
        if (!contacts) {   // Files: no contact poster, so nobody can choose: share, as before
            if (newHandshake) events.onChoice(true);
            wasInSession = sess;
            return;
        }
        if (sess) lastSnapAt = now;
        // Glow only when NameDrop itself starts: the iPhone's boop SELECT, or our reader catching an
        // iPhone. NOT on a plain tag read: there the iPhone does not glow at all (user, 2026-11-29).
        if (sess && !view.isActive() && bumpAt == 0) {
            bumpAt = now;
            handshake = false;
            fizzled = false;
            peerNoCard = false;
            userChose = false;
            events.onStarted();
            long at = src.lastActivationAt();
            long startAt = (src.cardActive() && at > 0 && now - at < 1000 ? at : now) - IOS_LEAD_MS;
            Bitmap ready = stills.ready();
            if (ready != null) {
                // The fast path: a still is ready, so the glow starts this frame.
                view.onBumpStarted(ready, iosCard(me.get()), startAt);
            } else {
                // No still yet (the overlay over another app): start LIVE now, light and dim over the
                // screen behind, and fade the still in when it lands (~0.45 s, well before the pop),
                // so the charge runs its full length from the moment of contact (user, 2026-12-06).
                view.onBumpStarted(null, iosCard(me.get()), startAt);
                stills.capture(still -> {
                    if (bumpAt != 0 && still != null) view.updateStill(still);
                });
            }
        } else if (sess && bumpAt > 0 && fizzled && !handshake) {
            // A new SNAP attempt while the last one's glow is sinking: carry on from where it is.
            fizzled = false;
            view.onBumpContinued();
        }
        if (newHandshake && bumpAt > 0 && !handshake) {
            // The resume itself (or our reader's RESUMED), pushed from the HCE service at once.
            handshake = true;
            fizzled = false;
            view.onBumpContinued();   // no-op unless it was sinking
            view.onHandshakeComplete();
        }
        if (newRedirect && bumpAt > 0 && !handshake)
            view.expectHandshakeAt(src.lastRedirectAt() + REDIRECT_TO_HANDSHAKE_MS);
        // NameDrop started but broke off before the handshake (the session and its resume hold are
        // over): the partial glow, as on the iPhone.
        if (bumpAt > 0 && !handshake && !fizzled && !sess && now - lastSnapAt > IOS_FIZZLE_GRACE_MS) {
            fizzled = true;
            view.onBumpFizzled();
        }
        if (src.isEngaged() && bumpAt == 0) stills.keepFresh(now);
        boolean senderWaiting = sendWaitingSince > 0 && now - sendWaitingSince < SEND_WAIT_CAP_MS;
        if (view.isActive() && bumpAt > 0 && !awaitingCard && !senderWaiting && receivedAt < bumpAt
                && now - bumpAt > IOS_GIVE_UP_MS) {
            android.util.Log.i("NameDropUi", "gave up: " + (now - bumpAt) + " ms after the bump, no card"
                    + " (sendWaitingSince=" + (sendWaitingSince > 0 ? (now - sendWaitingSince) + " ms ago" : "none")
                    + ", userChose=" + userChose + ")");
            bumpAt = 0;
            view.onFailed("Sharing Cancelled");
        }
        wasInSession = sess;
    }

    /** Tear down at once (screen off): no animation left half-way in a window nobody sees. */
    public void reset() {
        if (view.isActive()) view.dismiss();
        bumpAt = 0;
        fizzled = false;
        handshake = false;
        userChose = false;
        theirsShown = null;
    }
}
