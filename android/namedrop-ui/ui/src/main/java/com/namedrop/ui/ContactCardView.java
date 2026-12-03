package com.namedrop.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * The contact poster: title, round photo, name, detail line, one or two pill buttons.
 * Proportions were measured off the reference recordings (fractions of width / height below).
 * It only draws and reports taps; {@link NameDropView} moves, scales and blurs it.
 */
final class ContactCardView extends View {

    enum Mode { PROMPT, WAITING, RECEIVED, MESSAGE }

    interface Taps {
        void onPrimary();

        void onSecondary();
    }

    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint photoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF r = new RectF();
    private final RectF leftPill = new RectF();
    private final RectF rightPill = new RectF();
    private final RectF singlePill = new RectF();

    private ContactCard card = new ContactCard("", null, null);
    private Mode mode = Mode.PROMPT;
    private String message = "";
    private Taps taps;
    private Bitmap shaderFor;

    ContactCardView(Context c) {
        super(c);
        text.setTextAlign(Paint.Align.CENTER);
        pill.setColor(0xFFFFFFFF);
    }

    void setTaps(Taps t) {
        taps = t;
    }

    void show(ContactCard c, Mode m, String msg) {
        card = c == null ? new ContactCard("", null, null) : c;
        mode = m;
        message = msg == null ? "" : msg;
        invalidate();
    }

    Mode mode() {
        return mode;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        bg.setShader(new LinearGradient(0, 0, 0, h, 0xFFB1B1B6, 0xFF77777D, Shader.TileMode.CLAMP));
        float pw = w * 0.455f, ph = h * 0.058f, cy = h * 0.905f, gap = w * 0.03f;
        leftPill.set(w / 2f - gap / 2f - pw, cy - ph / 2f, w / 2f - gap / 2f, cy + ph / 2f);
        rightPill.set(w / 2f + gap / 2f, cy - ph / 2f, w / 2f + gap / 2f + pw, cy + ph / 2f);
        singlePill.set(w / 2f - pw / 2f, cy - ph / 2f, w / 2f + pw / 2f, cy + ph / 2f);
        shaderFor = null;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        r.set(0, 0, w, h);
        float corner = w * 0.11f;
        c.drawRoundRect(r, corner, corner, bg);

        // Title
        text.setColor(0xF2FFFFFF);
        text.setTypeface(Typeface.DEFAULT);
        text.setTextSize(w * 0.046f);
        c.drawText(title(), w / 2f, h * 0.130f, text);

        // Photo, or initials on a paler disc
        float pr = w * 0.31f, pcx = w / 2f, pcy = h * 0.39f;
        if (card.photo != null) {
            if (shaderFor != card.photo) {
                BitmapShader bs = new BitmapShader(card.photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float s = 2f * pr / Math.min(card.photo.getWidth(), card.photo.getHeight());
                Matrix m = new Matrix();
                m.setScale(s, s);
                m.postTranslate(pcx - card.photo.getWidth() * s / 2f, pcy - card.photo.getHeight() * s / 2f);
                bs.setLocalMatrix(m);
                photoPaint.setShader(bs);
                shaderFor = card.photo;
            }
            c.drawCircle(pcx, pcy, pr, photoPaint);
        } else {
            pill.setColor(0x55FFFFFF);
            c.drawCircle(pcx, pcy, pr, pill);
            pill.setColor(0xFFFFFFFF);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextSize(pr * 0.9f);
            c.drawText(initials(card.name), pcx, pcy + pr * 0.32f, text);
        }

        // Name: at most two lines, split at the first space, as on the reference
        text.setColor(0xFFFFFFFF);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(w * 0.142f);
        String n = card.name.trim();
        int sp = n.indexOf(' ');
        if (sp > 0) {
            c.drawText(fit(n.substring(0, sp), w * 0.9f), w / 2f, h * 0.680f, text);
            c.drawText(fit(n.substring(sp + 1), w * 0.9f), w / 2f, h * 0.754f, text);
        } else {
            c.drawText(fit(n, w * 0.9f), w / 2f, h * 0.717f, text);
        }

        if (card.detail != null) {
            text.setTypeface(Typeface.DEFAULT);
            text.setTextSize(w * 0.037f);
            c.drawText(card.detail, w / 2f, h * 0.822f, text);
        }

        // Buttons
        if (mode == Mode.PROMPT) {
            drawPill(c, leftPill, "Receive Only");
            drawPill(c, rightPill, "Share");
        } else if (mode == Mode.RECEIVED) {
            drawPill(c, leftPill, "Done");
            drawPill(c, rightPill, "Save");
        } else {
            drawPill(c, singlePill, mode == Mode.WAITING ? "Cancel" : "Done");
        }
    }

    private String title() {
        switch (mode) {
            case PROMPT: return "Share Your Contact";
            case WAITING: return "Waiting…";
            case RECEIVED: return "Contact Received";
            default: return message;
        }
    }

    /** Shrinks the text size until the string fits; long names must not run off the card. */
    private String fit(String s, float max) {
        float size = text.getTextSize();
        while (text.measureText(s) > max && size > 12f) {
            size *= 0.94f;
            text.setTextSize(size);
        }
        return s;
    }

    private static String initials(String name) {
        StringBuilder b = new StringBuilder();
        for (String part : name.trim().split("\\s+")) {
            if (!part.isEmpty() && b.length() < 2) b.append(Character.toUpperCase(part.charAt(0)));
        }
        return b.toString();
    }

    private void drawPill(Canvas c, RectF p, String label) {
        c.drawRoundRect(p, p.height() / 2f, p.height() / 2f, pill);
        text.setColor(0xFF000000);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(getWidth() * 0.037f);
        c.drawText(label, p.centerX(), p.centerY() + text.getTextSize() * 0.35f, text);
        text.setColor(0xFFFFFFFF);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_UP && taps != null && getAlpha() > 0.9f) {
            float x = e.getX(), y = e.getY();
            if (mode == Mode.PROMPT || mode == Mode.RECEIVED) {
                if (leftPill.contains(x, y)) taps.onSecondary();
                else if (rightPill.contains(x, y)) taps.onPrimary();
            } else if (singlePill.contains(x, y)) {
                taps.onPrimary();
            }
        }
        return true; // swallow everything: nothing under the overlay should react
    }
}
