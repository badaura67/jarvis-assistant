package com.jarvis.assistant.vision;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Lightweight hardware-accelerated emerald Obsidian emblem & mini animated waveform views
 * matching the futuristic JARVIS Vision floating HUD aesthetic.
 */
public final class VisionHudDrawables {
    private VisionHudDrawables() {}

    public static final class ArcReactorView extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint segPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float angle = 0f;
        private boolean active = true;
        private int accentColor = Color.parseColor("#10B981");

        public ArcReactorView(Context context) {
            super(context);
            init();
        }

        public ArcReactorView(Context context, AttributeSet attrs) {
            super(context, attrs);
            init();
        }

        private void init() {
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(2.5f);
            ringPaint.setColor(accentColor);

            segPaint.setStyle(Paint.Style.STROKE);
            segPaint.setStrokeWidth(4.5f);
            segPaint.setStrokeCap(Paint.Cap.ROUND);
            segPaint.setColor(Color.parseColor("#34D399"));

            corePaint.setStyle(Paint.Style.FILL);
            corePaint.setColor(Color.parseColor("#F4F4F5"));
        }

        public void setAccent(int color, boolean animate) {
            this.accentColor = color;
            this.active = animate;
            ringPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float r = Math.min(w, h) * 0.44f;

            // Soft outer glow
            corePaint.setColor(Color.argb(40, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)));
            c.drawCircle(cx, cy, r * 1.12f, corePaint);

            ringPaint.setStrokeWidth(2.2f);
            ringPaint.setAlpha(180);
            c.drawCircle(cx, cy, r, ringPaint);

            RectF oval = new RectF(cx - r * 0.78f, cy - r * 0.78f, cx + r * 0.78f, cy + r * 0.78f);
            segPaint.setColor(accentColor);
            for (int i = 0; i < 6; i++) {
                c.drawArc(oval, angle + i * 60f, 34f, false, segPaint);
            }

            ringPaint.setStrokeWidth(1.8f);
            ringPaint.setAlpha(230);
            c.drawCircle(cx, cy, r * 0.44f, ringPaint);

            corePaint.setColor(Color.parseColor("#F4F4F5"));
            c.drawCircle(cx, cy, r * 0.24f, corePaint);

            if (active) {
                angle = (angle + 1.2f) % 360f;
                postInvalidateDelayed(45);
            }
        }
    }

    public static final class WaveformView extends View {
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float phase = 0f;
        private boolean energized = false;
        private int barColor = Color.parseColor("#10B981");

        public WaveformView(Context context) {
            super(context);
            barPaint.setStyle(Paint.Style.STROKE);
            barPaint.setStrokeWidth(3.6f);
            barPaint.setStrokeCap(Paint.Cap.ROUND);
            barPaint.setColor(barColor);
        }

        public void setState(boolean listeningOrAnalyzing, int color) {
            this.energized = listeningOrAnalyzing;
            this.barColor = color;
            barPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            float cy = h * 0.5f;
            int bars = 9;
            float gap = w / (bars + 1f);
            for (int i = 1; i <= bars; i++) {
                float env = 1f - Math.abs((i - (bars + 1) * 0.5f) / ((bars + 1) * 0.5f));
                float amp = energized
                    ? (0.28f + 0.65f * (float) Math.abs(Math.sin(phase + i * 0.72f))) * env
                    : (0.18f + 0.24f * (float) Math.abs(Math.sin(phase * 0.5f + i * 0.85f))) * env;
                float half = Math.max(3f, h * 0.42f * amp);
                float x = i * gap;
                c.drawLine(x, cy - half, x, cy + half, barPaint);
            }
            phase += energized ? 0.34f : 0.12f;
            postInvalidateDelayed(energized ? 40 : 85);
        }
    }

    public static final class ShieldStatusIconView extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int tint = Color.parseColor("#22C55E");
        private boolean alertMode = false;

        public ShieldStatusIconView(Context context) {
            super(context);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(3.2f);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            fill.setStyle(Paint.Style.FILL);
        }

        public void setStatus(boolean alert) {
            this.alertMode = alert;
            this.tint = alert ? Color.parseColor("#EF4444") : Color.parseColor("#22C55E");
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(w * 0.5f, h * 0.08f);
            p.lineTo(w * 0.88f, h * 0.22f);
            p.lineTo(w * 0.82f, h * 0.62f);
            p.lineTo(w * 0.5f, h * 0.92f);
            p.lineTo(w * 0.18f, h * 0.62f);
            p.lineTo(w * 0.12f, h * 0.22f);
            p.close();
            fill.setColor(Color.argb(42, Color.red(tint), Color.green(tint), Color.blue(tint)));
            stroke.setColor(tint);
            c.drawPath(p, fill);
            c.drawPath(p, stroke);
            if (alertMode) {
                c.drawLine(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.56f, stroke);
                fill.setColor(tint);
                c.drawCircle(w * 0.5f, h * 0.70f, w * 0.055f, fill);
            } else {
                PointF a = new PointF(w * 0.32f, h * 0.52f);
                PointF b = new PointF(w * 0.45f, h * 0.66f);
                PointF d = new PointF(w * 0.70f, h * 0.37f);
                c.drawLine(a.x, a.y, b.x, b.y, stroke);
                c.drawLine(b.x, b.y, d.x, d.y, stroke);
            }
        }
    }
}
