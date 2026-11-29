package com.namedrop.ui.demo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Something to distort: a made-up home screen, or a checkerboard. The checkerboard is the useful
 * one for tuning, because the warp bends straight lines and you can see exactly how far.
 */
final class FakeHomeView extends View {
    private static final int[] ICONS = {
            0xFF34C759, 0xFF0A84FF, 0xFFFF9F0A, 0xFFFF375F, 0xFF5E5CE6, 0xFF64D2FF,
            0xFFFFD60A, 0xFFBF5AF2, 0xFF30D158, 0xFFFF453A, 0xFF0A84FF, 0xFFAC8E68};
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    boolean grid;

    FakeHomeView(Context c) {
        super(c);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (grid) {
            float cell = w / 12f;
            for (int y = 0; y * cell < h; y++) {
                for (int x = 0; x < 12; x++) {
                    p.setColor(((x + y) & 1) == 0 ? 0xFFFFFFFF : 0xFF101010);
                    c.drawRect(x * cell, y * cell, (x + 1) * cell, (y + 1) * cell, p);
                }
            }
            return;
        }
        p.setShader(new LinearGradient(0, 0, w, h, 0xFF2B1A6B, 0xFF0E1B3D, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);

        // two widgets
        float m = w * 0.06f, ww = (w - 3 * m) / 2f, top = h * 0.07f;
        p.setColor(0xFF3A4A5E);
        r.set(m, top, m + ww, top + ww);
        c.drawRoundRect(r, ww * 0.2f, ww * 0.2f, p);
        p.setColor(0xFFE0782A);
        r.set(2 * m + ww, top, 2 * m + 2 * ww, top + ww);
        c.drawRoundRect(r, ww * 0.2f, ww * 0.2f, p);

        // icon rows
        float size = w * 0.15f, gap = (w - 4 * size) / 5f, y0 = top + ww + h * 0.05f;
        for (int i = 0; i < ICONS.length; i++) {
            float x = gap + (i % 4) * (size + gap), y = y0 + (i / 4) * (size + h * 0.045f);
            p.setColor(ICONS[i]);
            r.set(x, y, x + size, y + size);
            c.drawRoundRect(r, size * 0.24f, size * 0.24f, p);
        }

        // dock
        p.setColor(0x33FFFFFF);
        r.set(m, h * 0.88f, w - m, h * 0.97f);
        c.drawRoundRect(r, h * 0.035f, h * 0.035f, p);
        for (int i = 0; i < 3; i++) {
            float x = w / 2f + (i - 1) * (size + gap) - size / 2f, y = h * 0.925f - size / 2f;
            p.setColor(ICONS[i]);
            r.set(x, y, x + size, y + size);
            c.drawRoundRect(r, size * 0.24f, size * 0.24f, p);
        }
    }
}
