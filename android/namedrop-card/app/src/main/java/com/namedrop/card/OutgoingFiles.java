package com.namedrop.card;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import com.namedrop.card.h3.AirDropSend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Files queued to send to an iPhone by bumping (NFC-initiated AirDrop, Pixel → iPhone).
 *
 * A picked or shared-in file is copied into files/outgoing/, where the root engine can read it, and
 * handed to the engine with a `sendfile` line. While anything is queued:
 * <ul>
 *   <li>our SNAP reader pushes the share-sheet label (SnapReader.offerFiles);</li>
 *   <li>our card refuses a NameDrop-labelled push (SnapApplet.refuseNameDrop), since an iPhone that
 *       asks for NameDrop runs NameDrop whatever we answer. Forcing our card's label
 *       (SnapApplet.offerLabel) is off by default: adb `--es mode card_offers_files --ez on true`;</li>
 *   <li>after a handshake in either role the engine finds the iPhone's `_asquic` listener and runs
 *       /Ask + /Upload at it.</li>
 * </ul>
 * The queue empties when the engine reports SENT.
 */
public final class OutgoingFiles {

    private static final String TAG = "NDHCE";

    public static final class Entry {
        public final String path, name, uti;
        public final long size;

        Entry(String path, String name, String uti, long size) {
            this.path = path;
            this.name = name;
            this.uti = uti;
            this.size = size;
        }
    }

    private static final List<Entry> queue = new ArrayList<>();
    /** Also offer the share-sheet label as a CARD (see the class comment). */
    static volatile boolean cardOffers = false;
    /** Last result for the UI: when and what (SENT / SEND_FAILED detail). */
    public static volatile long lastResultAt;
    public static volatile String lastResult = "";
    public static volatile boolean lastOk;

    private OutgoingFiles() {
    }

    public static synchronized boolean hasQueued() {
        return !queue.isEmpty();
    }

    public static synchronized List<Entry> snapshot() {
        return new ArrayList<>(queue);
    }

    /** Copy `uri` into files/outgoing and queue it. Runs I/O: call off the main thread. */
    public static Entry add(Context ctx, Uri uri, String mimeHint) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        String name = displayName(cr, uri);
        File dir = new File(ctx.getFilesDir(), "outgoing");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("cannot create " + dir);
        String safe = AirDropSend.safeName(name);
        File out = new File(dir, System.currentTimeMillis() + "-" + safe);
        long n;
        try (InputStream in = cr.openInputStream(uri); OutputStream o = new FileOutputStream(out)) {
            if (in == null) throw new IllegalStateException("cannot open " + uri);
            n = in.transferTo(o);
        }
        // The engine (root) reads it; the app's own files dir is enough for root.
        String mime = mimeHint != null ? mimeHint : cr.getType(uri);
        String uti = utiFor(safe, mime);
        Entry e = new Entry(out.getAbsolutePath(), safe, uti, n);
        synchronized (OutgoingFiles.class) {
            queue.add(e);
        }
        apply();
        NameDropControl.sendFile(e);
        Probe.line("SEND queued " + safe + " (" + n + " B, " + uti + ")");
        return e;
    }

    /** Drop everything queued (the user cancelled, or a send finished). */
    public static void clear(boolean tellEngine) {
        List<Entry> old;
        synchronized (OutgoingFiles.class) {
            old = new ArrayList<>(queue);
            queue.clear();
        }
        apply();
        for (Entry e : old) {
            if (!new File(e.path).delete()) Log.w(TAG, "could not delete " + e.path);
        }
        if (tellEngine) NameDropControl.sendLine("sendclear");
    }

    /** The engine reported SENT. */
    static void onSent(String detail) {
        lastOk = true;
        lastResult = detail;
        lastResultAt = android.os.SystemClock.uptimeMillis();
        clear(false);   // the engine already dropped them
    }

    static void onFailed(String detail) {
        lastOk = false;
        lastResult = detail;
        lastResultAt = android.os.SystemClock.uptimeMillis();
    }

    /** A freshly started engine has an empty queue: hand it ours again. */
    static void pushAll() {
        for (Entry e : snapshot()) NameDropControl.sendFile(e);
    }

    /** Point the SNAP labels at the queue state. */
    static void apply() {
        boolean on = hasQueued();
        SnapReader.offerFiles = on;
        SnapApplet.offerLabel = on && cardOffers ? SnapReader.LABEL_SHARESHEET : null;
        SnapApplet.refuseNameDrop = on;
        // Our ECP random picks the iPhone's role (EcpEmitter.setPayloadPrefix): to send, our reader must run SNAP.
        EcpEmitter.setPayloadPrefix(on ? "00ff" : "c0ff");
    }

    static void setCardOffers(boolean on) {
        cardOffers = on;
        apply();
        Probe.line("SEND card offers the share-sheet label while a file is queued: " + on);
    }

    private static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "file" : last;
    }

    /** UTI from the name, else from the MIME type. */
    static String utiFor(String name, String mime) {
        String u = AirDropSend.utiFor(name);
        if (!u.equals("public.data") || mime == null) return u;
        String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (ext != null) u = AirDropSend.utiFor("x." + ext);
        if (u.equals("public.data")) {
            if (mime.startsWith("image/")) return "public.image";
            if (mime.startsWith("video/")) return "public.movie";
            if (mime.startsWith("audio/")) return "public.audio";
            if (mime.startsWith("text/")) return "public.plain-text";
        }
        return u;
    }
}
