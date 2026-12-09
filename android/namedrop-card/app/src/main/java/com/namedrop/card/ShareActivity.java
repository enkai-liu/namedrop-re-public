package com.namedrop.card;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;

import java.util.ArrayList;
import java.util.List;

/**
 * "Share → NameDrop to iPhone" (2026-11-29): queue the shared files to SEND by bumping, then bring
 * the main screen up in Files mode. No UI of its own. MainActivity keeps its own task (it is the
 * NFC foreground app and holds the preferred service), so this never stacks a second copy of it.
 */
public final class ShareActivity extends Activity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent in = getIntent();
        List<Uri> uris = new ArrayList<>();
        String type = in.getType();
        if (Intent.ACTION_SEND.equals(in.getAction())) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (l != null) uris.addAll(l);
        }
        // Do not let an external caller borrow this app’s access to a file or provider.
        for (Uri uri : uris) {
            if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                    || checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    != PackageManager.PERMISSION_GRANTED) {
                Probe.line("SEND rejected shared URI without a read grant");
                finish();
                return;
            }
        }
        String text = in.getStringExtra(Intent.EXTRA_TEXT);
        final android.content.Context app = getApplicationContext();
        // The read grant on a shared URI is tied to this activity: copy first, finish after (from the
        // thread, so a large file never blocks the main thread).
        Thread t = new Thread(() -> {
            for (Uri u : uris) {
                try {
                    OutgoingFiles.add(app, u, type);
                } catch (Exception e) {
                    Probe.line("SEND could not queue shared " + u + ": " + e);
                }
            }
            if (uris.isEmpty() && text != null && !text.isEmpty()) {
                try {
                    java.io.File f = new java.io.File(app.getCacheDir(), "shared-text.txt");
                    try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                        o.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    OutgoingFiles.add(app, Uri.fromFile(f), "text/plain");
                    f.delete();
                } catch (Exception e) {
                    Probe.line("SEND could not queue shared text: " + e);
                }
            }
            startActivity(new Intent(app, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_SHOW_SEND, true));
            runOnUiThread(this::finish);
        }, "share-queue");
        t.start();
    }
}
