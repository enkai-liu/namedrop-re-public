package com.namedrop.card.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.ContactsContract;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;

/**
 * The product face of the app: one screen to run NameDrop, edit your card, and see the card you got.
 *
 * One look, iOS's: the home screen stays still, and the only glow is the NameDrop animation
 * ({@code com.namedrop.ui.NameDropView}), which starts on a real SNAP bump. (The Glow and Courier looks
 * were removed 2026-11-30, user.)
 *
 * It owns no NFC or engine lifecycle: MainActivity still does all of that (preferred service, the
 * emitter cycle) and forwards {@link #onEngineEvent}. The probe console is one
 * long-press on the wordmark away.
 */
public final class HomeScreen extends FrameLayout {
    public interface Host {
        boolean isEngaged();
        String engineState();
        /** A NameDrop bump (SNAP) is in flight. Never true for a plain tag read. */
        boolean iPhoneInSession();
        /** Card activations so far, any reader, tag reads included (a counter: never misses a short one). */
        long cardActivations();
        /** A card activation (any kind) is live right now. */
        boolean cardActive();
        /** SystemClock.uptimeMillis() of the latest activation's first APDU; 0 = none. */
        long lastActivationAt();
        /** SNAP handshakes completed so far, either role (a counter: the pop fires on a change). */
        long handshakeCount();
        /** SNAP redirects (6A88) so far, either role, and when the latest one was (uptimeMillis). */
        long redirectCount();
        long lastRedirectAt();
        File lastCardFile();
        void toggleNameDrop();
        void cardChanged();
        void openConsole();
        void pickPhoto();
        /** Open a document picker; the chosen files are queued to SEND on the next bump. */
        void pickFileToSend();
    }

    /**
     * CONTACTS = NameDrop (the iPhone on its home screen, mutual card exchange). FILES = NFC-initiated
     * AirDrop: the iPhone has a share sheet up and SENDS (SNAP label com.apple.airdrop.sharesheet, no
     * prompt on the iPhone; our receiver auto-accepts). The Pixel side runs identically in both, since the
     * card echoes whichever label the iPhone offers. The mode only sets what the screen expects and shows.
     */
    private enum Mode { CONTACTS, FILES }

    private static final int FG = Color.WHITE;
    private static final int FG2 = 0x99FFFFFF;
    private static final int FG3 = 0x66FFFFFF;
    private static final long PEER_TIMEOUT_MS = 12_000;
    private static final long SUCCESS_SHOW_MS = 6_000;
    private static final long FAIL_SHOW_MS = 4_500;

    private final Activity act;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float dp;
    private final SharedPreferences prefs;

    private ContactCard me;
    private ContactCard theirs;
    private Mode kind;

    private LinearLayout header;
    private final AvatarView centerAvatar;
    private final FrameLayout stage;
    private final TextView title, sub, primary, segContacts, segFiles;
    private final LinearLayout cardRow, fileRow, sendRow;
    private final TextView fileRowName, fileRowSub, sendRowName, sendRowSub;
    /** When the latest send finished (SENT); 0 = none. */
    private long sentAt;
    private String sentName = "";
    private final AvatarView rowAvatar;
    private final TextView rowName, rowSub;

    private long peerAt, receivedAt, failAt;
    /** The NFC hook is blocked by a leftover Frida agent until the phone reboots (Engine HOOK_STUCK). */
    private boolean hookStuck;

    // ---- Files mode ----
    /** The latest file saved to Download/AirDrop: {uri, mime, name, bytes}; null = none yet. */
    private String[] lastFile;
    private int filesThisAsk;
    private long fileAt, askAt;
    private String askSummary = "";
    /** An /Ask with no file after this long: the transfer stalled or was cancelled. */
    private static final long FILE_TIMEOUT_MS = 45_000;

    // ---- the iOS look (namedrop-ui's NameDropView) ----
    private com.namedrop.ui.NameDropView iosView;
    private boolean iosWasInSession, iosHandshake, iosUserChose;
    /** The glow for this attempt is sinking (NameDrop broke off before the handshake). */
    private boolean iosFizzled;
    /**
     * A ready still of the home screen, refreshed about once a second while waiting, so a bump
     * starts the glow at once instead of after a PixelCopy. Handed to the overlay on a bump.
     */
    private android.graphics.Bitmap iosStill;
    private long iosStillAt;
    private boolean iosStillPending;
    private static final long IOS_STILL_EVERY_MS = 1000;
    /**
     * The iPhone glows on hearing our NameDrop frame, then activates us ~165–195 ms later (run 3,
     * 2026-11-29); our first sign of it is that activation. Start our charge this far back to match.
     */
    private static final long IOS_LEAD_MS = 180;
    /** A SNAP attempt counts as broken off once no SNAP state has been live for this long. */
    private static final long IOS_FIZZLE_GRACE_MS = 300;
    private long iosLastSnapAt;
    private long iosLastHandshakes = -1, iosLastRedirects = -1;
    /**
     * The resume lands this long after the redirect, in both roles: card 0.93 / 1.10 s, reader
     * 1.17 / 1.11 s (2026-11-29 18:50). The glow is aimed to arrive just under the top then.
     */
    private static final long REDIRECT_TO_HANDSHAKE_MS = 1050;
    /** Their card, held until the user has tapped Receive Only / Share. */
    private com.namedrop.ui.ContactCard iosTheirs;

    private void iosChose() {
        iosUserChose = true;
        if (iosTheirs != null) iosView.onCardReceived(iosTheirs);
        else iosView.onWaiting();
    }
    /** When the overlay started on a bump; 0 = not running. */
    private long iosBumpAt;
    /**
     * We are the sender (our reader caught the iPhone) and our /Ask or /Exchange is waiting on the
     * iPhone, which holds the reply until its user taps Share. That can take far longer than
     * IOS_GIVE_UP_MS (24.4 s on 2026-12-02: we showed "Sharing Cancelled", then the card landed).
     * While it is set we wait for the engine's own outcome (NameDropSender times out at 60 s).
     */
    private long sendWaitingSince;
    /** No QUIC within this long after the bump: the iPhone never tapped Share (or gave up). */
    private static final long IOS_GIVE_UP_MS = 20_000;
    /** Backstop for sendWaitingSince: NameDropSender's 60 s /Exchange timeout plus connect time. */
    private static final long SEND_WAIT_CAP_MS = 75_000;
    private boolean awaitingCard;
    private String failWhy = "";
    private String shownTitle = "", shownSub = "";

    // overlays
    private FrameLayout editor, sheet;
    private LinearLayout editorCol;
    private ContactCard draft;
    private AvatarView editorAvatar;
    private TextView photoAction, photoRemove;
    private EditText fFirst, fLast, fPhone, fEmail, fOrg, fTitle;
    private TextView nameHint, contactHint;

    public HomeScreen(Activity a, Host h) {
        super(a);
        act = a;
        host = h;
        dp = a.getResources().getDisplayMetrics().density;
        prefs = a.getSharedPreferences("ui", Context.MODE_PRIVATE);
        me = ContactCard.load(a);
        kind = "files".equals(prefs.getString("mode", "contacts")) ? Mode.FILES : Mode.CONTACTS;
        setBackgroundColor(0xFF04040A);

        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        int side = px(24);
        col.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets b = ins.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(side, b.top + px(10), side, b.bottom + px(18));
            return ins;
        });
        addView(col, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // header: wordmark
        header = new LinearLayout(a);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = text("NameDrop", 22, FG, 650);
        mark.setLetterSpacing(-0.01f);
        mark.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            host.openConsole();
            return true;
        });
        header.addView(mark, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(48)));

        // mode switch: Contacts (NameDrop) | Files (NFC-initiated AirDrop)
        LinearLayout modeSeg = new LinearLayout(a);
        modeSeg.setBackground(round(0x1AFFFFFF, px(18), 0));
        modeSeg.setPadding(px(3), px(3), px(3), px(3));
        segContacts = segment("Contacts");
        segFiles = segment("Files");
        segContacts.setOnClickListener(v -> setMode(Mode.CONTACTS));
        segFiles.setOnClickListener(v -> setMode(Mode.FILES));
        modeSeg.addView(segContacts);
        modeSeg.addView(segFiles);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.gravity = Gravity.CENTER_HORIZONTAL;
        mlp.topMargin = px(6);
        col.addView(modeSeg, mlp);

        // stage
        stage = new FrameLayout(a);
        centerAvatar = new AvatarView(a);
        int av = px(124);
        stage.addView(centerAvatar, new LayoutParams(av, av, Gravity.CENTER));
        col.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // status
        title = text("", 26, FG, 620);
        title.setGravity(Gravity.CENTER);
        col.addView(title, wrap());
        sub = text("", 15, FG2, 400);
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(0, 1.15f);
        sub.setPadding(px(12), px(8), px(12), 0);
        sub.setMinLines(2);
        col.addView(sub, wrap());
        col.addView(new View(a), new LinearLayout.LayoutParams(1, px(26)));

        // my card row
        LinearLayout row = new LinearLayout(a);
        cardRow = row;
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(14), px(12), px(16), px(12));
        row.setBackground(round(0x14FFFFFF, px(22), 0x1FFFFFFF));
        rowAvatar = new AvatarView(a);
        row.addView(rowAvatar, new LinearLayout.LayoutParams(px(44), px(44)));
        LinearLayout rc = new LinearLayout(a);
        rc.setOrientation(LinearLayout.VERTICAL);
        rc.setPadding(px(12), 0, px(8), 0);
        rowName = text("", 16, FG, 600);
        rowName.setSingleLine(true);
        rowName.setEllipsize(TextUtils.TruncateAt.END);
        rowSub = text("", 13, FG2, 400);
        rowSub.setSingleLine(true);
        rowSub.setEllipsize(TextUtils.TruncateAt.END);
        rc.addView(rowName);
        rc.addView(rowSub);
        row.addView(rc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(text("Edit", 14, FG2, 500));
        row.setOnClickListener(v -> openEditor());
        pressable(row);
        col.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Files mode: the latest received file in the same slot (tap to open it).
        fileRow = new LinearLayout(a);
        fileRow.setOrientation(LinearLayout.VERTICAL);
        fileRow.setPadding(px(18), px(12), px(16), px(12));
        fileRow.setBackground(round(0x14FFFFFF, px(22), 0x1FFFFFFF));
        fileRowName = text("", 16, FG, 600);
        fileRowName.setSingleLine(true);
        fileRowName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileRowSub = text("", 13, FG2, 400);
        fileRowSub.setSingleLine(true);
        fileRowSub.setEllipsize(TextUtils.TruncateAt.END);
        fileRow.addView(fileRowName);
        fileRow.addView(fileRowSub);
        fileRow.setOnClickListener(v -> { if (lastFile != null) openFile(lastFile); });
        pressable(fileRow);
        col.addView(fileRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Files mode: send a file to an iPhone by bumping (NFC-initiated AirDrop, Pixel -> iPhone).
        // Empty: tap to pick a file. Queued: tap to cancel.
        col.addView(new View(a), new LinearLayout.LayoutParams(1, px(10)));
        sendRow = new LinearLayout(a);
        sendRow.setOrientation(LinearLayout.VERTICAL);
        sendRow.setPadding(px(18), px(12), px(16), px(12));
        sendRow.setBackground(round(0x14FFFFFF, px(22), 0x1FFFFFFF));
        sendRowName = text("", 16, FG, 600);
        sendRowName.setSingleLine(true);
        sendRowName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        sendRowSub = text("", 13, FG2, 400);
        sendRowSub.setSingleLine(true);
        sendRowSub.setEllipsize(TextUtils.TruncateAt.END);
        sendRow.addView(sendRowName);
        sendRow.addView(sendRowSub);
        sendRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (com.namedrop.card.OutgoingFiles.hasQueued()) {
                new Thread(() -> com.namedrop.card.OutgoingFiles.clear(true), "send-clear").start();
                ui.postDelayed(this::onOutgoingChanged, 100);
            } else {
                host.pickFileToSend();
            }
        });
        pressable(sendRow);
        col.addView(sendRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(new View(a), new LinearLayout.LayoutParams(1, px(14)));

        // primary action
        primary = text("", 17, Color.BLACK, 620);
        primary.setGravity(Gravity.CENTER);
        primary.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            if (!host.isEngaged() && me.isEmpty() && kind == Mode.CONTACTS) {
                openEditor();
                return;
            }
            host.toggleNameDrop();
            render();
        });
        pressable(primary);
        col.addView(primary, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(58)));

        // The iOS look: the namedrop-ui overlay, topmost, INVISIBLE until a bump starts it.
        iosView = new com.namedrop.ui.NameDropView(a);
        // The charge clock starts at the boop SELECT minus IOS_LEAD_MS, and the SNAP resume lands
        // ~1.0 s after that SELECT (1.01 / 1.04 s, 2026-11-28), i.e. ~1.2 s into the charge. The glow
        // never tops out before the handshake (NameDropView.approach): it slows near the top, and the
        // handshake (pushed from the HCE service the moment the resume arrives) finishes the climb
        // and pops on arrival. 0.9 s left it waiting at the top ~0.5 s (user, 2026-11-29).
        iosView.setChargeSeconds(1.15f);
        iosView.setListener(new com.namedrop.ui.NameDropUi.Listener() {
            // As on an iPhone: the poster asks Receive Only / Share and keeps asking until tapped.
            // Their card is shown (with Done) only once both the tap and the card have happened.
            // The engine has already answered /Exchange with our card either way: the choice is
            // cosmetic for now.
            @Override public void onShare() { iosChose(); }
            @Override public void onReceiveOnly() { iosChose(); }
            @Override public void onCancel() { iosView.dismiss(); }
            @Override public void onDone() { iosView.dismiss(); }
            @Override public void onSave() {
                if (theirs != null) saveToContacts(theirs);
                iosView.dismiss();
            }
            @Override public void onDismissed() {
                iosBumpAt = 0;
                iosFizzled = false;
                iosHandshake = false;
                iosUserChose = false;
                iosTheirs = null;
            }
        });
        addView(iosView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        applyMode();
        refreshMyCard();
        tick.run();
    }

    // ---- wiring from MainActivity -----------------------------------------------------------

    public void onEngineEvent(String tag, String detail) {
        long now = SystemClock.uptimeMillis();
        switch (tag) {
            case "PEER":
                // Files: the iPhone connecting is the start of a send, not a card exchange. Don't
                // wait for a card (that would fail the take after PEER_TIMEOUT_MS).
                if (kind == Mode.FILES) break;
                peerAt = now;
                awaitingCard = true;
                if (iosBumpAt > 0 && !iosHandshake) {
                    iosHandshake = true;   // the iPhone connected: the handshake is certainly over
                    iosView.onHandshakeComplete();
                }
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            case "RECEIVED":
                awaitingCard = false;
                sendWaitingSince = 0;
                receivedAt = now;
                failAt = 0;
                theirs = readLastCard();
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                if (iosBumpAt > 0 && theirs != null) {
                    iosTheirs = iosCard(theirs);
                    if (iosUserChose) iosView.onCardReceived(iosTheirs);
                }
                break;
            case "SEND":
                if (detail.startsWith("connecting")) sendWaitingSince = now;
                // "done … exchange=200" comes ~40 ms BEFORE its RECEIVED: keep waiting until RECEIVED,
                // or the give-up fires in that gap (2026-12-02 22:32:57, "Sharing Cancelled" with the
                // card already in). Any other outcome ends the wait.
                else if (detail.startsWith("failed")
                        || (detail.startsWith("done") && !detail.contains("exchange=200"))) sendWaitingSince = 0;
                break;
            case "ASK":
                // The iPhone asked to send (auto-accepted by the engine). Files follow on /Upload.
                askAt = now;
                askSummary = detail;
                filesThisAsk = 0;
                failAt = 0;
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            case "FILE": {
                String[] f = detail.split("\t", 4);
                if (f.length < 4) break;
                lastFile = f;
                fileAt = now;
                filesThisAsk++;
                failAt = 0;
                refreshFileRow();
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                // One sheet per send: the first file opens it; later ones update the row only.
                if (filesThisAsk == 1) ui.postDelayed(() -> showFileSheet(f), 250);
                break;
            }
            case "SENT":
                // We sent a file and the iPhone took it (/Upload 200).
                sentAt = now;
                String[] sp = detail.split(" ", 2);
                try {
                    sentName = sp.length > 1 ? new String(java.util.Base64.getDecoder().decode(sp[1]),
                            java.nio.charset.StandardCharsets.UTF_8) : "";
                } catch (IllegalArgumentException e) {
                    sentName = "";
                }
                failAt = 0;
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                onOutgoingChanged();
                break;
            case "SEND_FAILED":
                fail(detail.startsWith("declined") ? "The iPhone declined the file."
                        : "The file didn't go through (" + shorten(detail) + "). Bring the phones together again.");
                onOutgoingChanged();
                break;
            case "FILE_ERROR":
                fail("A file arrived but couldn't be saved: " + shorten(detail));
                break;
            case "HOOK_STUCK":
            case "HOOK_BYPASSED":
                // Not a failure: NameDrop still runs, on the slower unhooked timing. It lasts until
                // a reboot, so the hint stays (across Stop/Start) until a hook comes up again.
                hookStuck = true;
                break;
            case "HOOK":
                if (detail.startsWith("active")) hookStuck = false;
                break;
            case "ERROR":
            case "SU_DENIED":
            case "LINK_DOWN":
                fail(tag.equals("SU_DENIED")
                        ? "Grant root to this app in Magisk → Superuser, then try again."
                        : tag.equals("LINK_DOWN") ? "The wireless link dropped. Stop and start again."
                        : "The engine stopped: " + shorten(detail));
                break;
            default:
                break;
        }
        render();
    }

    public void onPhotoPicked(Uri uri) {
        if (draft == null || uri == null) return;
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(act.getContentResolver(), uri);
            Bitmap bm = ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
                int w = info.getSize().getWidth(), hh = info.getSize().getHeight();
                float sc = 640f / Math.min(w, hh);
                if (sc < 1) dec.setTargetSize(Math.round(w * sc), Math.round(hh * sc));
                dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            int side = Math.min(bm.getWidth(), bm.getHeight());
            Bitmap sq = Bitmap.createBitmap(bm, (bm.getWidth() - side) / 2, (bm.getHeight() - side) / 2, side, side);
            Bitmap out = Bitmap.createScaledBitmap(sq, 320, 320, true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            draft.photoJpeg = bos.toByteArray();
            editorAvatar.setCard(draftForPreview());
            refreshPhotoActions();
        } catch (Exception e) {
            photoAction.setText("Couldn't read that photo");
        }
    }

    /** Back: close the top overlay. Returns false when there is nothing to close. */
    public boolean onBack() {
        if (editor != null && editor.getVisibility() == VISIBLE) {
            closeEditor(false);
            return true;
        }
        if (sheet != null && sheet.getVisibility() == VISIBLE) {
            hideSheet();
            return true;
        }
        return false;
    }

    // ---- state -> screen ------------------------------------------------------------------

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            ui.postDelayed(this, 150);
        }
    };

    private void fail(String why) {
        failAt = SystemClock.uptimeMillis();
        failWhy = why;
        awaitingCard = false;
        performHapticFeedback(HapticFeedbackConstants.REJECT);
        shake(centerAvatar);
        android.util.Log.i("NameDropUi", "fail: " + why);
        if (iosView.isActive()) iosView.onFailed("Sharing Failed");
    }

    private void render() {
        long now = SystemClock.uptimeMillis();
        boolean on = host.isEngaged();
        String st = host.engineState();
        boolean sess = on && host.iPhoneInSession();
        driveIos(sess, now);

        // Files: an /Ask that never produced a file (cancelled on the iPhone, or the upload stalled).
        if (kind == Mode.FILES && askAt > 0 && fileAt < askAt && now - askAt > FILE_TIMEOUT_MS) {
            askAt = 0;
            fail("The iPhone started sending but no file arrived. Try again with a smaller file.");
        }
        // An iPhone connected but no card arrived: the exchange failed (declined, or "Error sharing").
        if (awaitingCard && now - peerAt > PEER_TIMEOUT_MS) {
            fail("The iPhone connected but no card came back. Bring the phones together again.");
        }

        String t, s;
        boolean failing = failAt > 0 && now - failAt < FAIL_SHOW_MS;
        boolean succeeded = receivedAt > 0 && now - receivedAt < SUCCESS_SHOW_MS;

        if (failing) {
            t = "That didn't go through";
            s = failWhy;
        } else if (kind == Mode.FILES) {
            String[] fs = filesStatus(on, st, sess, now);
            t = fs[0];
            s = fs[1];
        } else if (succeeded) {
            String n = theirs != null && !theirs.fullName().isEmpty() ? theirs.fullName() : "the iPhone";
            t = "Card exchanged";
            s = "You and " + n + " swapped cards.";
        } else if (!on) {
            t = me.isEmpty() ? "Make your card" : "Ready when you are";
            s = me.isEmpty() ? "Add your name and how to reach you, then start NameDrop."
                    : "Start NameDrop, then bring an iPhone to the back of your phone.";
        } else if ("STARTING".equals(st)) {
            t = "Getting ready…";
            s = "Bringing up the wireless link.";
        } else if ("STOPPING".equals(st)) {
            t = "Stopping…";
            s = "";
        } else if (awaitingCard) {
            t = "Exchanging cards…";
            s = "Tap Share on the iPhone.";
        } else if (sess) {
            t = "iPhone found";
            s = "Keep holding them together.";
        } else {
            t = "Hold near an iPhone";
            s = hookStuck
                    ? "Restart your phone for faster taps. Until then it still works, but may take several tries."
                    : "Touch the top of the iPhone to the middle of your phone's back. Tap again if nothing happens.";
        }
        if (succeeded && theirs != null) centerAvatar.setCard(theirs);
        else centerAvatar.setCard(me);

        setStatus(t, s);

        boolean light = !on;
        primary.setText(!on ? (kind == Mode.FILES ? (com.namedrop.card.OutgoingFiles.hasQueued() ? "Start sending" : "Start receiving") : me.isEmpty() ? "Create my card" : "Start NameDrop")
                : "STARTING".equals(st) ? "Starting…" : "Stop");
        primary.setTextColor(light ? Color.BLACK : FG);
        primary.setBackground(round(light ? 0xFFFFFFFF : 0x1FFFFFFF, px(29), light ? 0 : 0x33FFFFFF));
    }

    // ---- Files mode (NFC-initiated AirDrop) ------------------------------------------------------

    private boolean receivingFile(long now) {
        return askAt > 0 && fileAt < askAt && now - askAt < FILE_TIMEOUT_MS;
    }

    /** {title, subtitle} for Files mode; failures are shown by the shared branch before this. */
    private String[] filesStatus(boolean on, String st, boolean sess, long now) {
        if (sentAt > 0 && now - sentAt < SUCCESS_SHOW_MS) {
            return new String[]{"Sent", (sentName.isEmpty() ? "Your file" : sentName) + " is on the iPhone."};
        }
        java.util.List<com.namedrop.card.OutgoingFiles.Entry> q = com.namedrop.card.OutgoingFiles.snapshot();
        if (!q.isEmpty()) {
            String what = q.get(0).name + (q.size() > 1 ? " and " + (q.size() - 1) + " more" : "");
            if (!on) return new String[]{"Ready to send", what + ". Start, then bring an iPhone to the back of your phone."};
            if ("STARTING".equals(st)) return new String[]{"Getting ready…", "Bringing up the wireless link."};
            if ("CONNECTED".equals(st)) return new String[]{"Sending…", what};
            if (sess) return new String[]{"iPhone found", "Keep holding them together."};
            return new String[]{"Ready to send", what + ". Touch the top of an iPhone to the middle of your phone's back."};
        }
        if (fileAt > 0 && now - fileAt < SUCCESS_SHOW_MS && lastFile != null) {
            return new String[]{filesThisAsk > 1 ? filesThisAsk + " files received" : "File received",
                    lastFile[2] + (filesThisAsk > 1 ? " and " + (filesThisAsk - 1) + " more" : "") + " · saved to Download/AirDrop"};
        }
        if (!on) return new String[]{"Receive files",
                "Start, then on the iPhone share something and tap AirDrop. Keep the share sheet open and bring the phones together."};
        if ("STARTING".equals(st)) return new String[]{"Getting ready…", "Bringing up the wireless link."};
        if ("STOPPING".equals(st)) return new String[]{"Stopping…", ""};
        if (receivingFile(now)) return new String[]{"Receiving…", shorten(askSummary)};
        if (sess) return new String[]{"iPhone found", "Keep holding them together."};
        return new String[]{"Ready for AirDrop", hookStuck
                ? "Restart your phone for faster taps. Until then it still works, but may take several tries."
                : "On the iPhone: Share → AirDrop, sheet open. Touch its top to the middle of your phone's back."};
    }

    private void setMode(Mode m) {
        if (m == kind) return;
        kind = m;
        prefs.edit().putString("mode", m == Mode.FILES ? "files" : "contacts").apply();
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        awaitingCard = false;
        applyMode();
        render();
    }

    private void applyMode() {
        boolean files = kind == Mode.FILES;
        style(segContacts, !files);
        style(segFiles, files);
        cardRow.setVisibility(files ? GONE : VISIBLE);
        fileRow.setVisibility(files ? VISIBLE : GONE);
        sendRow.setVisibility(files ? VISIBLE : GONE);
        if (files && iosView.isActive()) iosView.dismiss();
        refreshFileRow();
        refreshSendRow();
    }

    /** Switch to Files mode to show a queued send (a file was shared into the app). */
    public void showSend() {
        setMode(Mode.FILES);
        onOutgoingChanged();
    }

    /** The outgoing queue changed (picked, shared in, cancelled, sent). */
    public void onOutgoingChanged() {
        refreshSendRow();
        render();
    }

    private void refreshSendRow() {
        java.util.List<com.namedrop.card.OutgoingFiles.Entry> q = com.namedrop.card.OutgoingFiles.snapshot();
        if (q.isEmpty()) {
            sendRowName.setText("Send a file…");
            sendRowSub.setText("Pick a file, then bump an iPhone to AirDrop it");
        } else {
            long total = 0;
            for (com.namedrop.card.OutgoingFiles.Entry e : q) total += e.size;
            sendRowName.setText(q.size() == 1 ? q.get(0).name : q.size() + " files");
            sendRowSub.setText(humanSize(String.valueOf(total)) + " · ready to send · tap to cancel");
        }
    }

    private void refreshFileRow() {
        if (lastFile == null) {
            fileRowName.setText("No files yet");
            fileRowSub.setText("Received files are saved to Download/AirDrop");
        } else {
            fileRowName.setText(lastFile[2]);
            fileRowSub.setText(humanSize(lastFile[3]) + " · tap to open");
        }
    }

    private static String humanSize(String bytes) {
        try {
            long n = Long.parseLong(bytes.trim());
            if (n < 1024) return n + " B";
            if (n < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.0f KB", n / 1024.0);
            return String.format(java.util.Locale.ROOT, "%.1f MB", n / (1024.0 * 1024));
        } catch (NumberFormatException e) {
            return bytes;
        }
    }

    private void openFile(String[] f) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse(f[0]), f[1])
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(Intent.createChooser(i, f[2]));
        } catch (Exception e) {
            fail("No app here can open " + f[2] + ". It is in Download/AirDrop.");
        }
    }

    /** The received-file sheet: name, size, Open / Done (the contact sheet's layout). */
    private void showFileSheet(String[] f) {
        if (sheet != null) removeView(sheet);
        Context a = act;
        sheet = new FrameLayout(a);
        sheet.setBackgroundColor(0x99000000);
        sheet.setOnClickListener(v -> hideSheet());
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setClickable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF15151D);
        bg.setCornerRadii(new float[]{px(32), px(32), px(32), px(32), 0, 0, 0, 0});
        card.setBackground(bg);
        WindowInsets wi = getRootWindowInsets();
        int navB = wi == null ? 0 : wi.getInsets(WindowInsets.Type.systemBars()).bottom;
        card.setPadding(px(24), px(14), px(24), navB + px(20));
        View grab = new View(a);
        grab.setBackground(round(0x33FFFFFF, px(3), 0));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(px(40), px(5));
        glp.bottomMargin = px(18);
        card.addView(grab, glp);
        TextView h = text("Received over AirDrop", 14, FG2, 500);
        h.setGravity(Gravity.CENTER);
        card.addView(h, wrap());
        TextView n = text(f[2], 22, FG, 650);
        n.setGravity(Gravity.CENTER);
        n.setPadding(0, px(8), 0, 0);
        n.setMaxLines(2);
        n.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        card.addView(n, wrap());
        TextView sz = text(humanSize(f[3]) + " · Download/AirDrop", 15, FG2, 400);
        sz.setGravity(Gravity.CENTER);
        sz.setPadding(0, px(4), 0, 0);
        card.addView(sz, wrap());
        TextView open = text("Open", 17, Color.BLACK, 620);
        open.setGravity(Gravity.CENTER);
        open.setBackground(round(0xFFFFFFFF, px(28), 0));
        open.setOnClickListener(v -> {
            hideSheet();
            openFile(f);
        });
        pressable(open);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(56));
        olp.topMargin = px(24);
        card.addView(open, olp);
        TextView close = text("Done", 16, FG2, 500);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> hideSheet());
        card.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(48)));
        sheet.addView(card, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        addView(sheet, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        if (editor != null) editor.bringToFront();
        sheet.setAlpha(0);
        sheet.animate().alpha(1).setDuration(200).start();
    }

    /**
     * A still of the screen for the iOS overlay. PixelCopy, not draw(Canvas): a software Canvas throws on
     * any RuntimeShader on screen ("Software rendering doesn't support RuntimeShader", the crash on the
     * first iOS-look bump, 2026-11-25, from the since-removed Glow halo). Falls back to a plain dark frame.
     */
    private void captureStill(java.util.function.Consumer<android.graphics.Bitmap> done) {
        captureStill(null, done);
    }

    private void captureStill(android.graphics.Bitmap reuse, java.util.function.Consumer<android.graphics.Bitmap> done) {
        int w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        android.graphics.Bitmap still = reuse != null && reuse.getWidth() == w && reuse.getHeight() == h
                ? reuse : android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        int[] at = new int[2];
        getLocationInWindow(at);
        try {
            android.view.PixelCopy.request(act.getWindow(),
                    new android.graphics.Rect(at[0], at[1], at[0] + w, at[1] + h), still, result -> {
                        if (result != android.view.PixelCopy.SUCCESS) still.eraseColor(0xFF04040A);
                        done.accept(still);
                    }, ui);
        } catch (RuntimeException e) {
            still.eraseColor(0xFF04040A);
            done.accept(still);
        }
    }

    private static com.namedrop.ui.ContactCard iosCard(ContactCard c) {
        String line = !c.phone.isEmpty() ? c.phone : !c.email.isEmpty() ? c.email : null;
        return new com.namedrop.ui.ContactCard(c.fullName(), line, c.photo());
    }

    /**
     * Drive the overlay from what the card and engine report:
     *   SNAP starts (boop SELECT / our reader)   -> onBumpStarted (the charge); tag reads: nothing
     *   redirect (6A88), either role             -> expectHandshakeAt (aim the climb)
     *   handshake (resume), either role          -> onHandshakeComplete (finish the climb, pop)
     *   SNAP over with no handshake              -> onBumpFizzled (partial glow, sinks back)
     *   a new SNAP while it is sinking           -> onBumpContinued
     *   session closes (handshake done)          -> onHandshakeComplete (the pop + our card)
     *   PEER (iPhone tapped Share, QUIC is up)    -> onWaiting           (in onEngineEvent)
     *   RECEIVED / fail()                        -> onCardReceived / onFailed
     */
    /** The card just saw a new activation (posted from the HCE service): react now, not at the next tick. */
    public void onCardActivation() {
        render();
    }

    /** Keep {@link #iosStill} fresh while nothing is animating. */
    private void refreshIosStill(long now) {
        if (iosStillPending || iosView.isActive() || getWidth() == 0) return;
        if (iosStill != null && now - iosStillAt < IOS_STILL_EVERY_MS) return;
        iosStillPending = true;
        // Copy into the same bitmap each second (~10 MB at full size): no allocation churn.
        android.graphics.Bitmap reuse = iosStill;
        iosStill = null;   // not usable while the copy is writing into it
        captureStill(reuse, b -> {
            iosStillPending = false;
            iosStill = b;
            iosStillAt = SystemClock.uptimeMillis();
        });
    }

    private void driveIos(boolean sess, long now) {
        long rd = host.redirectCount();
        boolean newRedirect = iosLastRedirects >= 0 && rd != iosLastRedirects;
        iosLastRedirects = rd;
        long hs = host.handshakeCount();
        boolean newHandshake = iosLastHandshakes >= 0 && hs != iosLastHandshakes;
        iosLastHandshakes = hs;
        if (kind == Mode.FILES) {   // Files: no contact poster
            iosWasInSession = sess;
            return;
        }
        if (sess) iosLastSnapAt = now;
        // Glow only when NameDrop itself starts: the iPhone's boop SELECT, or our reader catching an
        // iPhone. NOT on a plain tag read: there the iPhone does not glow at all (user, 2026-11-29,
        // 19:02:40 / :45), so a Pixel glow on it was ours alone (the "stuck in the middle").
        if (sess && !iosView.isActive() && iosBumpAt == 0) {
            iosBumpAt = now;
            iosHandshake = false;
            iosFizzled = false;
            long at = host.lastActivationAt();
            long startAt = (host.cardActive() && at > 0 && now - at < 1000 ? at : now) - IOS_LEAD_MS;
            if (iosStill != null) {
                // The fast path: a still is ready, so the glow starts this frame.
                android.graphics.Bitmap still = iosStill;
                iosStill = null;   // the overlay owns it now; a fresh one is taken once it is done
                iosView.onBumpStarted(still, iosCard(me), startAt);
            } else {
                captureStill(still -> {
                    if (iosBumpAt == 0) return;
                    iosView.onBumpStarted(still, iosCard(me), startAt);
                    // The handshake may have landed, or the attempt broken off, while the copy was in flight.
                    if (iosHandshake) iosView.onHandshakeComplete();
                    else if (iosFizzled) iosView.onBumpFizzled();
                });
            }
        } else if (sess && iosBumpAt > 0 && iosFizzled && !iosHandshake) {
            // A new SNAP attempt while the last one's glow is sinking: carry on from where it is.
            iosFizzled = false;
            iosView.onBumpContinued();
        }
        if (newHandshake && iosBumpAt > 0 && !iosHandshake) {
            // The resume itself (or our reader's RESUMED), pushed from the HCE service at once.
            iosHandshake = true;
            iosFizzled = false;
            iosView.onBumpContinued();   // no-op unless it was sinking
            iosView.onHandshakeComplete();
        }
        if (newRedirect && iosBumpAt > 0 && !iosHandshake)
            iosView.expectHandshakeAt(host.lastRedirectAt() + REDIRECT_TO_HANDSHAKE_MS);
        // NameDrop started but broke off before the handshake (the session and its resume hold are
        // over): the partial glow, as on the iPhone. It used to POP here, as if it had succeeded.
        if (iosBumpAt > 0 && !iosHandshake && !iosFizzled && !sess && now - iosLastSnapAt > IOS_FIZZLE_GRACE_MS) {
            iosFizzled = true;
            iosView.onBumpFizzled();
        }
        if (host.isEngaged() && iosBumpAt == 0) refreshIosStill(now);
        boolean senderWaiting = sendWaitingSince > 0 && now - sendWaitingSince < SEND_WAIT_CAP_MS;
        if (iosView.isActive() && iosBumpAt > 0 && !awaitingCard && !senderWaiting && receivedAt < iosBumpAt
                && now - iosBumpAt > IOS_GIVE_UP_MS) {
            android.util.Log.i("NameDropUi", "gave up: " + (now - iosBumpAt) + " ms after the bump, no card"
                    + " (sendWaitingSince=" + (sendWaitingSince > 0 ? (now - sendWaitingSince) + " ms ago" : "none")
                    + ", userChose=" + iosUserChose + ")");
            iosBumpAt = 0;
            iosView.onFailed("Sharing Cancelled");
        }
        iosWasInSession = sess;
    }

    private void setStatus(String t, String s) {
        if (t.equals(shownTitle) && s.equals(shownSub)) return;
        shownTitle = t;
        shownSub = s;
        title.animate().cancel();
        sub.animate().cancel();
        title.animate().alpha(0).translationY(px(-4)).setDuration(110).withEndAction(() -> {
            title.setText(shownTitle);
            sub.setText(shownSub);
            title.setTranslationY(px(6));
            sub.setTranslationY(px(6));
            title.animate().alpha(1).translationY(0).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
            sub.animate().alpha(1).translationY(0).setDuration(320).setInterpolator(new DecelerateInterpolator()).start();
        }).start();
        sub.animate().alpha(0).setDuration(110).start();
    }

    private void refreshMyCard() {
        rowAvatar.setCard(me);
        centerAvatar.setCard(me);
        if (me.isEmpty()) {
            rowName.setText("Set up your card");
            rowSub.setText("Name, phone, email");
        } else {
            rowName.setText(me.fullName());
            String line = me.subtitle();
            if (line.isEmpty()) line = !me.phone.isEmpty() ? me.phone : me.email;
            rowSub.setText(line.isEmpty() ? "Your contact card" : line);
        }
    }

    private ContactCard readLastCard() {
        try {
            File f = host.lastCardFile();
            return f == null ? null : ContactCard.parse(Files.readAllBytes(f.toPath()));
        } catch (Exception e) {
            return null;
        }
    }

    // ---- editor ------------------------------------------------------------------------------

    private void openEditor() {
        if (editor == null) buildEditor();
        draft = me.copy();
        fFirst.setText(draft.first);
        fLast.setText(draft.last);
        fPhone.setText(draft.phone);
        fEmail.setText(draft.email);
        fOrg.setText(draft.org);
        fTitle.setText(draft.title);
        clearHint(nameHint, fFirst, fLast);
        clearHint(contactHint, fPhone, fEmail);
        editorAvatar.setCard(draftForPreview());
        refreshPhotoActions();
        // A lazily added overlay misses the window's initial inset dispatch: pad it directly.
        WindowInsets wi = getRootWindowInsets();
        if (wi != null) {
            Insets b = wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            editorCol.setPadding(0, b.top, 0, b.bottom);
        }
        editor.setVisibility(VISIBLE);
        editor.setTranslationY(getHeight());
        editor.animate().translationY(0).setDuration(340).setInterpolator(new DecelerateInterpolator(2f)).start();
    }

    private ContactCard draftForPreview() {
        if (draft == null) return me;
        ContactCard c = draft.copy();
        if (fFirst != null) {
            c.first = fFirst.getText().toString();
            c.last = fLast.getText().toString();
            c.org = fOrg.getText().toString();
        }
        return c;
    }

    private void refreshPhotoActions() {
        boolean has = draft != null && draft.photoJpeg != null;
        photoAction.setText(has ? "Change photo" : "Add photo");
        photoRemove.setVisibility(has ? VISIBLE : GONE);
    }

    private void closeEditor(boolean save) {
        InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(editor.getWindowToken(), 0);
        if (save) {
            draft.first = fFirst.getText().toString().trim();
            draft.last = fLast.getText().toString().trim();
            draft.phone = fPhone.getText().toString().trim();
            draft.email = fEmail.getText().toString().trim();
            draft.org = fOrg.getText().toString().trim();
            draft.title = fTitle.getText().toString().trim();
            me = draft;
            me.save(act);
            host.cardChanged();
            refreshMyCard();
        }
        draft = null;
        editor.animate().translationY(getHeight()).setDuration(260).setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> editor.setVisibility(GONE)).start();
        render();
    }

    private void buildEditor() {
        Context a = act;
        editor = new FrameLayout(a);
        editor.setBackgroundColor(0xFF0B0B12);
        editor.setClickable(true);
        LinearLayout col = new LinearLayout(a);
        editorCol = col;
        col.setOrientation(LinearLayout.VERTICAL);
        col.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets b = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(0, b.top, 0, b.bottom);
            return ins;
        });
        editor.addView(col, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        FrameLayout bar = new FrameLayout(a);
        bar.setPadding(px(8), 0, px(8), 0);
        TextView cancel = text("Cancel", 16, FG2, 500);
        cancel.setPadding(px(12), px(12), px(12), px(12));
        cancel.setOnClickListener(v -> closeEditor(false));
        bar.addView(cancel, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL));
        bar.addView(text("My Card", 17, FG, 620), new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        TextView done = text("Done", 16, 0xFF8FD8FF, 650);
        done.setPadding(px(12), px(12), px(12), px(12));
        done.setOnClickListener(v -> {
            if (fFirst.getText().toString().trim().isEmpty() && fLast.getText().toString().trim().isEmpty()) {
                showHint(nameHint, "Add a first or last name.", fFirst, fLast);
                fFirst.requestFocus();
                return;
            }
            // An iPhone keeps our card only if /Exchange names a Handle, which is our email or phone
            // (NameDropReceiver.ourHandle). With neither it shows success and silently drops the card.
            if (fPhone.getText().toString().trim().isEmpty() && fEmail.getText().toString().trim().isEmpty()) {
                showHint(contactHint, "Add a phone number or an email — an iPhone only keeps cards that have one.", fPhone, fEmail);
                fPhone.requestFocus();
                return;
            }
            closeEditor(true);
        });
        bar.addView(done, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL));
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(56)));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        LinearLayout form = new LinearLayout(a);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(px(24), px(8), px(24), px(32));
        sc.addView(form);
        col.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        editorAvatar = new AvatarView(a);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(px(104), px(104));
        alp.gravity = Gravity.CENTER_HORIZONTAL;
        alp.topMargin = px(12);
        form.addView(editorAvatar, alp);
        editorAvatar.setOnClickListener(v -> host.pickPhoto());
        LinearLayout pr = new LinearLayout(a);
        pr.setGravity(Gravity.CENTER);
        photoAction = text("Add photo", 14, 0xFF8FD8FF, 550);
        photoAction.setPadding(px(10), px(10), px(10), px(10));
        photoAction.setOnClickListener(v -> host.pickPhoto());
        photoRemove = text("Remove", 14, FG3, 500);
        photoRemove.setPadding(px(10), px(10), px(10), px(10));
        photoRemove.setOnClickListener(v -> {
            draft.photoJpeg = null;
            editorAvatar.setCard(draftForPreview());
            refreshPhotoActions();
        });
        pr.addView(photoAction);
        pr.addView(photoRemove);
        form.addView(pr, wrap());

        fFirst = field(form, "First name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        fLast = field(form, "Last name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        nameHint = hint(form);
        fPhone = field(form, "Phone", InputType.TYPE_CLASS_PHONE);
        fEmail = field(form, "Email", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        contactHint = hint(form);
        fOrg = field(form, "Company", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        fTitle = field(form, "Job title", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        TextView note = text("This is the card an iPhone receives when you NameDrop. Your email (or, without one, your phone) is how the iPhone files it.", 13, FG3, 400);
        note.setPadding(px(4), px(16), px(4), 0);
        form.addView(note, wrap());

        android.text.TextWatcher w = new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
            public void onTextChanged(CharSequence s, int st, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                if (draft != null) editorAvatar.setCard(draftForPreview());
            }
        };
        fFirst.addTextChangedListener(w);
        fLast.addTextChangedListener(w);
        for (EditText e : new EditText[] { fFirst, fLast }) e.addTextChangedListener(clearOnType(nameHint, fFirst, fLast));
        for (EditText e : new EditText[] { fPhone, fEmail }) e.addTextChangedListener(clearOnType(contactHint, fPhone, fEmail));
        fOrg.addTextChangedListener(w);

        editor.setVisibility(GONE);
        addView(editor, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        editor.requestApplyInsets();
    }

    private EditText field(LinearLayout form, String label, int type) {
        TextView l = text(label.toUpperCase(), 11, FG3, 600);
        l.setLetterSpacing(0.08f);
        l.setPadding(px(4), px(18), 0, px(6));
        form.addView(l, wrap());
        EditText e = new EditText(act);
        e.setInputType(type);
        e.setTextColor(FG);
        e.setHintTextColor(0x40FFFFFF);
        e.setHint(label);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        e.setSingleLine(true);
        e.setBackground(round(FIELD_BG, px(14), FIELD_STROKE));
        e.setPadding(px(16), px(14), px(16), px(14));
        form.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private static final int WARN = 0xFFFF6961;   // iOS-ish soft red, readable on the dark sheet
    private static final int FIELD_BG = 0x14FFFFFF, FIELD_STROKE = 0x1AFFFFFF;

    /** An inline warning line under a group of fields; hidden until a check fails. */
    private TextView hint(LinearLayout form) {
        TextView t = text("", 13, WARN, 500);
        t.setPadding(px(6), px(8), px(4), 0);
        t.setVisibility(GONE);
        form.addView(t, wrap());
        return t;
    }

    private void showHint(TextView hint, String msg, EditText... fields) {
        hint.setText("\u24D8  " + msg);
        if (hint.getVisibility() != VISIBLE) {
            hint.setAlpha(0f);
            hint.setTranslationY(-px(4));
            hint.setVisibility(VISIBLE);
            hint.animate().alpha(1f).translationY(0).setDuration(180).start();
        }
        for (EditText f : fields) {
            GradientDrawable g = round(0x1AFF6961, px(14), 0);
            g.setStroke(px(1.5f), 0xCCFF6961);
            f.setBackground(g);
            shake(f);
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.REJECT);
    }

    private void clearHint(TextView hint, EditText... fields) {
        if (hint == null || hint.getVisibility() != VISIBLE) return;
        hint.animate().cancel();
        hint.setVisibility(GONE);
        for (EditText f : fields) f.setBackground(round(FIELD_BG, px(14), FIELD_STROKE));
    }

    private android.text.TextWatcher clearOnType(TextView hint, EditText... fields) {
        return new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
            public void onTextChanged(CharSequence s, int st, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                if (e.toString().trim().length() > 0) clearHint(hint, fields);
            }
        };
    }

    private void hideSheet() {
        if (sheet == null) return;
        FrameLayout s = sheet;
        s.animate().alpha(0).setDuration(220).withEndAction(() -> {
            removeView(s);
            if (sheet == s) sheet = null;
        }).start();
    }

    /** Opens the system "new contact" screen pre-filled with their card; the user confirms there. */
    private void saveToContacts(ContactCard c) {
        Intent i = new Intent(ContactsContract.Intents.Insert.ACTION);
        i.setType(ContactsContract.RawContacts.CONTENT_TYPE);
        i.putExtra(ContactsContract.Intents.Insert.NAME, c.fullName());
        if (!c.phone.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.PHONE, c.phone);
        if (!c.email.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.EMAIL, c.email);
        if (!c.org.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.COMPANY, c.org);
        if (!c.title.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.JOB_TITLE, c.title);
        if (c.photoJpeg != null) {
            ArrayList<ContentValues> data = new ArrayList<>();
            ContentValues p = new ContentValues();
            p.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE);
            p.put(ContactsContract.CommonDataKinds.Photo.PHOTO, c.photoJpeg);
            data.add(p);
            i.putParcelableArrayListExtra(ContactsContract.Intents.Insert.DATA, data);
        }
        try {
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    // ---- little helpers --------------------------------------------------------------------

    private TextView segment(String label) {
        TextView t = text(label, 13, FG2, 600);
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(14), px(6), px(14), px(6));
        return t;
    }

    private void style(TextView seg, boolean selected) {
        seg.setTextColor(selected ? Color.BLACK : FG2);
        seg.setBackground(selected ? round(0xFFFFFFFF, px(15), 0) : null);
    }

    private void shake(View v) {
        ValueAnimator va = ValueAnimator.ofFloat(0, 1);
        va.setDuration(520);
        va.addUpdateListener(an -> {
            float f = (float) an.getAnimatedValue();
            v.setTranslationX((float) (Math.sin(f * Math.PI * 7) * (1 - f) * px(12)));
        });
        va.start();
    }

    private void pressable(View v) {
        v.setOnTouchListener((view, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start();
            } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
            }
            return false;
        });
    }

    private static String shorten(String s) {
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    private TextView text(String s, float sp, int color, int weight) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, weight, false));
        return t;
    }

    private static GradientDrawable round(int color, float radius, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        if (strokeColor != 0) g.setStroke(1, strokeColor);
        return g;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int px(float d) {
        return Math.round(d * dp);
    }
}
