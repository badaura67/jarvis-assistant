package com.jarvis.assistant.vision;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import com.jarvis.assistant.vision.VisionModels.MonitoringZone;
import com.jarvis.assistant.vision.VisionModels.TrackedObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Fullscreen futuristic Obsidian & Liquid Glass emerald spatial intelligence HUD overlay.
 * Properly maps normalized [0..1] camera frame coordinates onto PreviewView FILL_CENTER
 * display coordinates so bounding boxes and trails stay aligned in portrait and landscape
 * without stretching.
 */
public final class VisionOverlayView extends View {
    public interface ZoneDrawListener {
        void onZoneCreated(RectF normalizedRect);
    }

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint uncertainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hudLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scanPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint heatPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint warnBorder = new Paint(Paint.ANTI_ALIAS_FLAG);

    private List<TrackedObject> tracks = new ArrayList<>();
    private List<MonitoringZone> zones = new ArrayList<>();
    private float[][] heatmap = null;
    private boolean showTrails = true;
    private boolean showHeatmap = false;
    private boolean scanningActive = false;
    private boolean hudChromeVisible = true;
    private boolean drawZoneMode = false;
    private int lockedTrackId = -1;
    private boolean alertFlash = false;
    private long alertFlashUntilMs = 0L;
    private float scanPos = 0f;
    private int frameWidth = 0;
    private int frameHeight = 0;

    private float dragStartX = -1f, dragStartY = -1f;
    private float dragCurX = -1f, dragCurY = -1f;
    private ZoneDrawListener zoneDrawListener;

    public VisionOverlayView(Context context) {
        super(context);
        init();
    }

    public VisionOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(2.6f);
        boxPaint.setColor(Color.argb(215, 16, 185, 129));
        boxPaint.setPathEffect(new DashPathEffect(new float[]{14f, 6f}, 0f));

        cornerPaint.setStyle(Paint.Style.STROKE);
        cornerPaint.setStrokeWidth(4.5f);
        cornerPaint.setStrokeCap(Paint.Cap.SQUARE);
        cornerPaint.setColor(Color.parseColor("#10B981"));

        uncertainPaint.setStyle(Paint.Style.STROKE);
        uncertainPaint.setStrokeWidth(2.8f);
        uncertainPaint.setColor(Color.parseColor("#FBBF24"));
        uncertainPaint.setPathEffect(new DashPathEffect(new float[]{10f, 7f}, 0f));

        lockPaint.setStyle(Paint.Style.STROKE);
        lockPaint.setStrokeWidth(4f);
        lockPaint.setColor(Color.parseColor("#34D399"));

        labelBgPaint.setStyle(Paint.Style.FILL);
        labelBgPaint.setColor(Color.argb(215, 10, 12, 18));

        textPaint.setColor(Color.parseColor("#F4F4F5"));
        textPaint.setTextSize(26f);
        textPaint.setFakeBoldText(true);

        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeWidth(3.2f);
        trailPaint.setStrokeCap(Paint.Cap.ROUND);
        trailPaint.setColor(Color.argb(190, 52, 211, 153));

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(Color.parseColor("#34D399"));

        zoneFillPaint.setStyle(Paint.Style.FILL);
        zoneStrokePaint.setStyle(Paint.Style.STROKE);
        zoneStrokePaint.setStrokeWidth(2.8f);
        zoneStrokePaint.setPathEffect(new DashPathEffect(new float[]{16f, 10f}, 0f));

        hudLinePaint.setStyle(Paint.Style.STROKE);
        hudLinePaint.setStrokeWidth(2.6f);
        hudLinePaint.setColor(Color.argb(135, 52, 211, 153));

        scanPaint.setStyle(Paint.Style.STROKE);
        scanPaint.setStrokeWidth(2f);
        scanPaint.setColor(Color.argb(85, 16, 185, 129));

        heatPaint.setStyle(Paint.Style.FILL);

        warnBorder.setStyle(Paint.Style.STROKE);
        warnBorder.setStrokeWidth(12f);
        warnBorder.setColor(Color.argb(175, 239, 68, 68));
    }

    public void setZoneDrawListener(ZoneDrawListener listener) {
        this.zoneDrawListener = listener;
    }

    public void setFrameDimensions(int fw, int fh) {
        this.frameWidth = fw;
        this.frameHeight = fh;
    }

    public void setDrawZoneMode(boolean enabled) {
        this.drawZoneMode = enabled;
        invalidate();
    }

    public void setHudChromeVisible(boolean visible) {
        this.hudChromeVisible = visible;
        invalidate();
    }

    public void setLockedTrackId(int trackId) {
        this.lockedTrackId = trackId;
        invalidate();
    }

    public void triggerAlertFlash() {
        this.alertFlash = true;
        this.alertFlashUntilMs = System.currentTimeMillis() + 1800L;
        invalidate();
    }

    public void updateState(List<TrackedObject> activeTracks, List<MonitoringZone> activeZones,
                            float[][] heat, boolean trails, boolean showHeat, boolean scanning) {
        this.tracks = activeTracks == null ? new ArrayList<>() : new ArrayList<>(activeTracks);
        this.zones = activeZones == null ? new ArrayList<>() : new ArrayList<>(activeZones);
        this.heatmap = heat;
        this.showTrails = trails;
        this.showHeatmap = showHeat;
        this.scanningActive = scanning;
        invalidate();
    }

    /**
     * Computes FILL_CENTER viewport scale & offset so normalized frame coordinates match
     * the exact pixels shown by PreviewView.
     */
    private float[] computeFillCenterTransform(float vw, float vh) {
        if (frameWidth <= 0 || frameHeight <= 0 || vw <= 0 || vh <= 0) {
            return new float[]{vw, vh, 0f, 0f};
        }
        float scale = Math.max(vw / frameWidth, vh / frameHeight);
        float scaledW = frameWidth * scale;
        float scaledH = frameHeight * scale;
        float offsetX = (vw - scaledW) * 0.5f;
        float offsetY = (vh - scaledH) * 0.5f;
        return new float[]{scaledW, scaledH, offsetX, offsetY};
    }

    private float mapX(float nx, float[] tf) {
        return tf[2] + nx * tf[0];
    }

    private float mapY(float ny, float[] tf) {
        return tf[3] + ny * tf[1];
    }

    private float unmapX(float vx, float[] tf) {
        return Math.max(0f, Math.min(1f, (vx - tf[2]) / Math.max(1f, tf[0])));
    }

    private float unmapY(float vy, float[] tf) {
        return Math.max(0f, Math.min(1f, (vy - tf[3]) / Math.max(1f, tf[1])));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!drawZoneMode) return false;
        float[] tf = computeFillCenterTransform(getWidth(), getHeight());
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragStartX = event.getX();
                dragStartY = event.getY();
                dragCurX = dragStartX;
                dragCurY = dragStartY;
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                dragCurX = event.getX();
                dragCurY = event.getY();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                float l = unmapX(Math.min(dragStartX, dragCurX), tf);
                float t = unmapY(Math.min(dragStartY, dragCurY), tf);
                float r = unmapX(Math.max(dragStartX, dragCurX), tf);
                float b = unmapY(Math.max(dragStartY, dragCurY), tf);
                dragStartX = dragStartY = dragCurX = dragCurY = -1f;
                if ((r - l) >= 0.08f && (b - t) >= 0.08f && zoneDrawListener != null) {
                    zoneDrawListener.onZoneCreated(new RectF(l, t, r, b));
                }
                invalidate();
                return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float[] tf = computeFillCenterTransform(w, h);
        float density = getResources().getDisplayMetrics().density;
        textPaint.setTextSize(10.5f * density);

        // 1. Optional decaying movement heatmap
        if (showHeatmap && heatmap != null) {
            float cw = tf[0] / ObjectTracker.HEATMAP_SIZE;
            float ch = tf[1] / ObjectTracker.HEATMAP_SIZE;
            for (int r = 0; r < ObjectTracker.HEATMAP_SIZE; r++) {
                for (int c = 0; c < ObjectTracker.HEATMAP_SIZE; c++) {
                    float v = heatmap[r][c];
                    if (v < 0.05f) continue;
                    int alpha = Math.min(115, (int) (v * 135f));
                    heatPaint.setColor(v > 0.65f
                        ? Color.argb(alpha, 245, 158, 11)
                        : Color.argb(alpha, 16, 185, 129));
                    float x0 = tf[2] + c * cw;
                    float y0 = tf[3] + r * ch;
                    canvas.drawRect(x0, y0, x0 + cw, y0 + ch, heatPaint);
                }
            }
        }

        // 2. Virtual monitoring zones
        for (MonitoringZone z : zones) {
            RectF zr = new RectF(mapX(z.rect.left, tf), mapY(z.rect.top, tf),
                mapX(z.rect.right, tf), mapY(z.rect.bottom, tf));
            if (z.restricted) {
                zoneFillPaint.setColor(Color.argb(26, 239, 68, 68));
                zoneStrokePaint.setColor(Color.argb(195, 248, 113, 113));
            } else {
                zoneFillPaint.setColor(Color.argb(24, 16, 185, 129));
                zoneStrokePaint.setColor(Color.argb(180, 52, 211, 153));
            }
            canvas.drawRect(zr, zoneFillPaint);
            canvas.drawRect(zr, zoneStrokePaint);
            String label = z.name + (z.restricted ? " · RESTRICTED" : "");
            float tw = textPaint.measureText(label);
            float th = textPaint.getTextSize() + 8f * density;
            canvas.drawRect(zr.left, zr.top, zr.left + tw + 14f * density, zr.top + th, labelBgPaint);
            textPaint.setColor(z.restricted ? Color.parseColor("#FCA5A5") : Color.parseColor("#6EE7B7"));
            canvas.drawText(label, zr.left + 7f * density, zr.top + th - 6f * density, textPaint);
        }

        // 3. Active zone drag preview
        if (drawZoneMode && dragStartX >= 0f) {
            RectF dr = new RectF(Math.min(dragStartX, dragCurX), Math.min(dragStartY, dragCurY),
                Math.max(dragStartX, dragCurX), Math.max(dragStartY, dragCurY));
            zoneFillPaint.setColor(Color.argb(42, 52, 211, 153));
            zoneStrokePaint.setColor(Color.parseColor("#34D399"));
            canvas.drawRect(dr, zoneFillPaint);
            canvas.drawRect(dr, zoneStrokePaint);
        }

        // 4. Subtle futuristic viewport frame brackets when HUD chrome visible
        if (hudChromeVisible) {
            drawCornerBrackets(canvas, w, h, density);
        }

        // 5. Subtle horizontal scan sweep while active
        if (scanningActive && hudChromeVisible) {
            scanPos += 0.006f;
            if (scanPos > 1f) scanPos = 0f;
            float sy = scanPos * h;
            canvas.drawLine(0, sy, w, sy, scanPaint);
            postInvalidateOnAnimation();
        }

        // 6. Tracked objects: trails + bounding boxes + corners + labels + crosshair
        for (TrackedObject t : tracks) {
            if (showTrails && t.trail.size() >= 2) {
                Path p = new Path();
                PointF first = t.trail.get(0);
                p.moveTo(mapX(first.x, tf), mapY(first.y, tf));
                for (int i = 1; i < t.trail.size(); i++) {
                    PointF pt = t.trail.get(i);
                    p.lineTo(mapX(pt.x, tf), mapY(pt.y, tf));
                }
                trailPaint.setColor(t.id == lockedTrackId
                    ? Color.argb(235, 52, 211, 153)
                    : Color.argb(165, 16, 185, 129));
                canvas.drawPath(p, trailPaint);
                PointF last = t.trail.get(t.trail.size() - 1);
                dotPaint.setColor(t.uncertain ? Color.parseColor("#FBBF24") : Color.parseColor("#34D399"));
                canvas.drawCircle(mapX(last.x, tf), mapY(last.y, tf), 4.5f * density, dotPaint);
            }

            RectF br = new RectF(mapX(t.box.left, tf), mapY(t.box.top, tf),
                mapX(t.box.right, tf), mapY(t.box.bottom, tf));
            // Skip tiny boxes completely off-screen
            if (br.right < 0 || br.left > w || br.bottom < 0 || br.top > h) continue;

            boolean locked = t.id == lockedTrackId;
            Paint stroke = locked ? lockPaint : (t.uncertain ? uncertainPaint : boxPaint);
            canvas.drawRect(br, stroke);

            // Crisp corner ticks on confident boxes
            if (!t.uncertain || locked) {
                cornerPaint.setColor(locked ? Color.parseColor("#6EE7B7") : Color.parseColor("#10B981"));
                float cl = Math.min(br.width(), br.height()) * 0.16f;
                cl = Math.max(8f * density, Math.min(20f * density, cl));
                canvas.drawLine(br.left, br.top, br.left + cl, br.top, cornerPaint);
                canvas.drawLine(br.left, br.top, br.left, br.top + cl, cornerPaint);
                canvas.drawLine(br.right, br.top, br.right - cl, br.top, cornerPaint);
                canvas.drawLine(br.right, br.top, br.right, br.top + cl, cornerPaint);
                canvas.drawLine(br.left, br.bottom, br.left + cl, br.bottom, cornerPaint);
                canvas.drawLine(br.left, br.bottom, br.left, br.bottom - cl, cornerPaint);
                canvas.drawLine(br.right, br.bottom, br.right - cl, br.bottom, cornerPaint);
                canvas.drawLine(br.right, br.bottom, br.right, br.bottom - cl, cornerPaint);
            }

            // Center crosshair on locked target (or subtle reticle on large confident object)
            if (locked) {
                float cx = br.centerX();
                float cy = br.centerY();
                float cr = 12f * density;
                canvas.drawLine(cx - cr, cy, cx + cr, cy, lockPaint);
                canvas.drawLine(cx, cy - cr, cx, cy + cr, lockPaint);
            }

            String caption = String.format(Locale.ROOT, "%s %s %.0f%%%s",
                t.tag(),
                t.label.toUpperCase(Locale.ROOT),
                t.score * 100f,
                t.uncertain ? " ?" : "");
            float tw = textPaint.measureText(caption);
            float padH = 6f * density;
            float lh = textPaint.getTextSize() + 7f * density;
            float lx = Math.max(4f, Math.min(w - tw - padH * 2f - 4f, br.left));
            float ly = Math.max(lh + 4f, br.top);
            canvas.drawRect(lx, ly - lh, lx + tw + padH * 2f, ly, labelBgPaint);
            canvas.drawRect(lx, ly - lh, lx + 3f * density, ly,
                t.uncertain ? dotPaint : cornerPaint);
            textPaint.setColor(t.uncertain
                ? Color.parseColor("#FDE68A")
                : (locked ? Color.parseColor("#6EE7B7") : Color.parseColor("#F4F4F5")));
            canvas.drawText(caption, lx + padH + 2f, ly - 6f * density, textPaint);
        }

        // 7. Alert edge pulse
        if (alertFlash) {
            if (System.currentTimeMillis() > alertFlashUntilMs) {
                alertFlash = false;
            } else {
                canvas.drawRect(0, 0, w, h, warnBorder);
                postInvalidateDelayed(90);
            }
        }
    }

    private void drawCornerBrackets(Canvas c, float w, float h, float density) {
        float m = 10f * density;
        float len = Math.min(w, h) * 0.055f;
        c.drawLine(m, m, m + len, m, hudLinePaint);
        c.drawLine(m, m, m, m + len, hudLinePaint);
        c.drawLine(w - m, m, w - m - len, m, hudLinePaint);
        c.drawLine(w - m, m, w - m, m + len, hudLinePaint);
        c.drawLine(m, h - m, m + len, h - m, hudLinePaint);
        c.drawLine(m, h - m, m, h - m - len, hudLinePaint);
        c.drawLine(w - m, h - m, w - m - len, h - m, hudLinePaint);
        c.drawLine(w - m, h - m, w - m, h - m - len, hudLinePaint);
    }
}
