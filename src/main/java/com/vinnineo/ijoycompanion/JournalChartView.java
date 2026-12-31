package com.vinnineo.ijoycompanion;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** v0.14: график скорости поездки (цвет по потоку: покой/тяга/рекуп), как на ГУ. */
public class JournalChartView extends View {
    private final int line, idle, traction, regen, labels;

    private long[] t;
    private float[] v;
    private int[] flow;
    private float max;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path ph = new Path();

    public JournalChartView(Context c) { this(c, null); }

    public JournalChartView(Context c, AttributeSet a) {
        super(c, a);
        line = c.getColor(R.color.line);
        idle = c.getColor(R.color.cyan);
        traction = c.getColor(R.color.amber);
        regen = c.getColor(R.color.mint);
        labels = c.getColor(R.color.dim);
    }

    public void setData(long[] t, float[] v, int[] flow, float max) {
        this.t = t; this.v = v; this.flow = flow; this.max = max;
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        int padL = dp(38), padB = dp(23), padT = dp(10), padR = dp(10);
        int cw = w - padL - padR, ch = h - padT - padB;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1f);
        p.setColor(line);
        c.drawLine(padL, padT + ch, padL + cw, padT + ch, p);
        c.drawLine(padL, padT, padL, padT + ch, p);
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(dp(12));
        p.setColor(labels);
        c.drawText(String.format(java.util.Locale.US, "%.0f", max), dp(4), padT + dp(12), p);
        c.drawText("0", dp(2), padT + ch, p);
        if (t == null || v == null || t.length < 2 || v.length < t.length || ch <= 0 || cw <= 0) return;
        long t0 = t[0], t1 = t[t.length - 1];
        long span = Math.max(1, t1 - t0);
        float m = Math.max(1f, max);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(2));
        p.setStrokeCap(Paint.Cap.ROUND);
        // сегменты по потоку
        int segStart = 0;
        for (int i = 1; i <= t.length; i++) {
            boolean end = i == t.length;
            boolean change = end || (flow != null && i < flow.length && flow[i] != flow[segStart]);
            if (change) {
                ph.reset();
                for (int k = segStart; k < i; k++) {
                    float x = padL + cw * (t[k] - t0) / (float) span;
                    float y = padT + ch - ch * Math.min(v[k], m) / m;
                    if (k == segStart) ph.moveTo(x, y); else ph.lineTo(x, y);
                }
                int f = flow != null && segStart < flow.length ? flow[segStart] : 0;
                p.setColor(f == 1 ? traction : f == 2 ? regen : idle);
                c.drawPath(ph, p);
                segStart = i - 1;
            }
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(labels);
        c.drawText("Время", padL + cw - p.measureText("Время"), padT + ch + dp(16), p);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}
