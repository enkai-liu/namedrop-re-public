package com.namedrop.card.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/** A round avatar: the photo if there is one, otherwise initials on a gradient seeded by the name. */
public final class AvatarView extends View {
    private static final int[][] GRADIENTS = {
            {0xFF7F7FD5, 0xFF86A8E7}, {0xFFFF8A65, 0xFFF06292}, {0xFF4DD0E1, 0xFF7986CB},
            {0xFF81C784, 0xFF26A69A}, {0xFFBA68C8, 0xFF7E57C2}, {0xFFFFB74D, 0xFFFF7043},
            {0xFF64B5F6, 0xFF5C6BC0}, {0xFFA1887F, 0xFF8D6E63},
    };

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String initials = "";
    private int seed;
    private Bitmap photo;
    private boolean placeholder;

    public AvatarView(Context c) {
        super(c);
        text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));
        rim.setStyle(Paint.Style.STROKE);
        rim.setColor(0x33FFFFFF);
    }

    public void setCard(ContactCard card) {
        if (card == null || card.isEmpty()) {
            placeholder = true;
            initials = "";
            photo = null;
        } else {
            placeholder = false;
            initials = card.initials();
            seed = card.fullName().hashCode();
            photo = card.photo();
        }
        invalidate();
    }

    public void setPhoto(Bitmap b) {
        photo = b;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), r = Math.min(w, h) / 2f, cx = w / 2f, cy = h / 2f;
        if (photo != null) {
            BitmapShader s = new BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            float side = Math.min(photo.getWidth(), photo.getHeight());
            float sc = 2 * r / side;
            Matrix m = new Matrix();
            m.setScale(sc, sc);
            m.postTranslate(cx - photo.getWidth() * sc / 2f, cy - photo.getHeight() * sc / 2f);
            s.setLocalMatrix(m);
            fill.setShader(s);
            c.drawCircle(cx, cy, r, fill);
        } else if (placeholder) {
            fill.setShader(null);
            fill.setColor(0x1FFFFFFF);
            c.drawCircle(cx, cy, r, fill);
            // A simple person glyph.
            fill.setColor(0x80FFFFFF);
            c.drawCircle(cx, cy - r * 0.18f, r * 0.22f, fill);
            c.save();
            c.clipRect(0, 0, w, cy + r * 0.62f);
            c.drawOval(cx - r * 0.42f, cy + r * 0.14f, cx + r * 0.42f, cy + r * 0.95f, fill);
            c.restore();
        } else {
            int[] g = GRADIENTS[Math.floorMod(seed, GRADIENTS.length)];
            fill.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r, g[0], g[1], Shader.TileMode.CLAMP));
            c.drawCircle(cx, cy, r, fill);
            text.setTextSize(r * 0.78f);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(initials, cx, cy - (fm.ascent + fm.descent) / 2f, text);
        }
        rim.setStrokeWidth(Math.max(1f, r * 0.02f));
        c.drawCircle(cx, cy, r - rim.getStrokeWidth() / 2f, rim);
    }
}
