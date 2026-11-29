package com.namedrop.ui.demo;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import com.namedrop.ui.ContactCard;
import com.namedrop.ui.NameDropUi;
import com.namedrop.ui.NameDropView;

/**
 * Stand-in for namedrop-card. It owns no NFC, no radio and no network: every event is fake and comes
 * from a button in the strip at the bottom, or from adb:
 *
 *   adb shell am broadcast -p com.namedrop.ui.demo -a com.namedrop.ui.demo.EVENT --es e auto
 *
 * with e = auto | bump | handshake | waiting | received | failed | dismiss | grid
 * ("auto" = bump, then the handshake 0.6 s later). The -p is required: without it the broadcast is
 * implicit and silently undelivered.
 */
public final class DemoActivity extends Activity {
    private static final String TAG = "NameDropDemo";
    static final String ACTION = "com.namedrop.ui.demo.EVENT";

    private static final ContactCard MINE = new ContactCard("Alex Kim", "+1 (555) 010-0142", null);
    private static final ContactCard THEIRS = new ContactCard("Sam Rivera", "+1 (555) 010-0177", null);

    private FakeHomeView home;
    private NameDropView overlay;
    private NameDropUi ui;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            fire(i.getStringExtra("e"));
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        home = new FakeHomeView(this);
        overlay = new NameDropView(this);
        ui = overlay; // from here on only the interface is used, exactly as the real host would

        FrameLayout screen = new FrameLayout(this);
        screen.addView(home, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        screen.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setBackgroundColor(0xFF202020);
        for (String e : new String[] {"auto", "bump", "handshake", "waiting", "received", "failed", "dismiss", "grid"}) {
            Button b = new Button(this);
            b.setText(e);
            b.setAllCaps(false);
            final String event = e;
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    fire(event);
                }
            });
            strip.addView(b);
        }
        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.addView(strip);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(screen, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Keep the strip clear of the gesture bar; the fake screen still runs up under the status bar.
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                strip.setPadding(0, 0, 0, insets.getInsets(WindowInsets.Type.systemBars()).bottom);
                return insets;
            }
        });
        setContentView(root);

        // What the real host does on each tap is its own business; this is one plausible wiring.
        ui.setListener(new NameDropUi.Listener() {
            @Override
            public void onShare() {
                Log.i(TAG, "tap: Share");
                ui.onWaiting();
            }

            @Override
            public void onReceiveOnly() {
                Log.i(TAG, "tap: Receive Only");
                ui.onWaiting();
            }

            @Override
            public void onCancel() {
                Log.i(TAG, "tap: Cancel");
                ui.onFailed("Sharing Cancelled");
            }

            @Override
            public void onDone() {
                Log.i(TAG, "tap: Done");
                ui.dismiss();
            }

            @Override
            public void onDismissed() {
                Log.i(TAG, "dismissed");
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceiver(receiver, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
    }

    @Override
    protected void onStop() {
        unregisterReceiver(receiver);
        super.onStop();
    }

    private void fire(String e) {
        Log.i(TAG, "event: " + e);
        if (e == null) return;
        switch (e) {
            case "auto":
                ui.onBumpStarted(snapshot(), MINE);
                overlay.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        ui.onHandshakeComplete();
                    }
                }, 600);
                break;
            case "bump": ui.onBumpStarted(snapshot(), MINE); break;
            case "handshake": ui.onHandshakeComplete(); break;
            case "waiting": ui.onWaiting(); break;
            case "received": ui.onCardReceived(THEIRS); break;
            case "failed": ui.onFailed("Sharing Cancelled"); break;
            case "dismiss": ui.dismiss(); break;
            case "grid":
                home.grid = !home.grid;
                home.invalidate();
                break;
            default: Log.w(TAG, "unknown event " + e);
        }
    }

    /** The demo's "screenshot": the fake home screen drawn into a bitmap. The real host supplies its own. */
    private Bitmap snapshot() {
        Bitmap b = Bitmap.createBitmap(Math.max(1, home.getWidth()), Math.max(1, home.getHeight()),
                Bitmap.Config.ARGB_8888);
        home.draw(new Canvas(b));
        return b;
    }
}
