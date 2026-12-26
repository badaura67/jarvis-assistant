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
 * Futuristic cyan & electric blue spatial intelligence HUD overlay.
 * Draws real detection bounding boxes, tracking IDs, confidence scores, uncertainty cues,
 * motion trails, decaying movement heatmap, corner reticles, animated scan sweep, and
 * interactive touch-drawn virtual monitoring zones.
 */
public final class VisionOverlayView extends View {
    public interface ZoneDrawListener {
        void onZoneCreated(RectF normalizedRect);
    }

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint uncertainPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hudLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scanPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint heatPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private List<TrackedObject> tracks = new ArrayList<>();
    private List<MonitoringZone> zones = new ArrayList<>();
    private float[][] heatmap = null;
    private boolean showTrails = true;
    private boolean showHeatmap = false;
    private boolean scanningActive = false;
    private boolean drawZoneMode = false;
    private int lockedTrackId = -1;
    private boolean alertFlash = false;
    private long alertFlashUntilMs = 0L;
    private float scanPos = 0f;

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
        boxPaint.setStrokeWidth(3.5f);
        boxPaint.setColor(Color.parseColor("#22D3EE"));

        uncertainPaint.setStyle(Paint.Style.STROKE);
        uncertainPaint.setStrokeWidth(3f);
        uncertainPaint.setColor(Color.parseColor("#FBBF24"));
        uncertainPaint.setPathEffect(new DashPathEffect(new float[]{12f, 8f}, 0f));

        lockPaint.setStyle(Paint.Style.STROKE);
        lockPaint.setStrokeWidth(5f);
        lockPaint.setColor(Color.parseColor("#38BDF8"));

        labelBgPaint.setStyle(Paint.Style.FILL);
        labelBgPaint.setColor(Color.argb(205, 4, 12, 26));

        textPaint.setColor(Color.parseColor("#E0F2FE"));
        textPaint.setTextSize(28f);
        textPaint.setFakeBoldText(true);

        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeWidth(3.5f);
        trailPaint.setStrokeCap(Paint.Cap.ROUND);
        trailPaint.setColor(Color.argb(180, 34, 211, 238));

        zoneFillPaint.setStyle(Paint.Style.FILL);
        zoneStrokePaint.setStyle(Paint.Style.STROKE);
        zoneStrokePaint.setStrokeWidth(3f);
        zoneStrokePaint.setPathEffect(new DashPathEffect(new float[]{16f, 10f}, 0f));

        hudLinePaint.setStyle(Paint.Style.STROKE);
        hudLinePaint.setStrokeWidth(3f);
        hudLinePaint.setColor(Color.argb(145, 56, 189, 248));

        scanPaint.setStyle(Paint.Style.STROKE);
        scanPaint.setStrokeWidth(2.5f);
        scanPaint.setColor(Color.argb(110, 34, 211, 238));

        heatPaint.setStyle(Paint.Style.FILL);
    }

    public void setZoneDrawListener(ZoneDrawListener listener) {
        this.zoneDrawListener = listener;
    }

    public void setDrawZoneMode(boolean enabled) {
        this.drawZoneMode = enabled;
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

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!drawZoneMode) return false;
        float w = Math.max(1f, getWidth());
        float h = Math.max(1f, getHeight());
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
                float l = Math.min(dragStartX, dragCurX) / w;
                float t = Math.min(dragStartY, dragCurY) / h;
                float r = Math.max(dragStartX, dragCurX) / w;
                float b = Math.max(dragStartY, dragCurY) / h;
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

        // 1. Optional decaying movement heatmap
        if (showHeatmap && heatmap != null) {
            float cw = w / ObjectTracker.HEATMAP_SIZE;
            float ch = h / ObjectTracker.HEATMAP_SIZE;
            for (int r = 0; r < ObjectTracker.HEATMAP_SIZE; r++) {
                for (int c = 0; c < ObjectTracker.HEATMAP_SIZE; c++) {
                    float v = heatmap[r][c];
                    if (v < 0.05f) continue;
                    int alpha = Math.min(130, (int) (v * 145f));
                    heatPaint.setColor(v > 0.65f
                        ? Color.argb(alpha, 245, 158, 11)
                        : Color.argb(alpha, 34, 211, 238));
                    canvas.drawRect(c * cw, r * ch, (c + 1) * cw, (r + 1) * ch, heatPaint);
                }
            }
        }

        // 2. Virtual monitoring zones
        for (MonitoringZone z : zones) {
            RectF zr = new RectF(z.rect.left * w, z.rect.top * h, z.rect.right * w, z.rect.bottom * h);
            if (z.restricted) {
                zoneFillPaint.setColor(Color.argb(30, 239, 68, 68));
                zoneStrokePaint.setColor(Color.argb(200, 248, 113, 113));
            } else {
                zoneFillPaint.setColor(Color.argb(26, 34, 211, 238));
                zoneStrokePaint.setColor(Color.argb(180, 56, 189, 248));
            }
            canvas.drawRect(zr, zoneFillPaint);
            canvas.drawRect(zr, zoneStrokePaint);
            String label = z.name + (z.restricted ? " [RESTRICTED]" : "");
            float tw = textPaint.measureText(label);
            canvas.drawRect(zr.left, zr.top, zr.left + tw + 18f, zr.top + 38f, labelBgPaint);
            textPaint.setColor(z.restricted ? Color.parseColor("#FCA5A5") : Color.parseColor("#7DD3FC"));
            canvas.drawText(label, zr.left + 9f, zr.top + 28f, textPaint);
        }

        // 3. Active zone drag preview
        if (drawZoneMode && dragStartX >= 0f) {
            RectF dr = new RectF(Math.min(dragStartX, dragCurX), Math.min(dragStartY, dragCurY),
                Math.max(dragStartX, dragCurX), Math.max(dragStartY, dragCurY));
            zoneFillPaint.setColor(Color.argb(45, 56, 189, 248));
            zoneStrokePaint.setColor(Color.parseColor("#38BDF8"));
            canvas.drawRect(dr, zoneFillPaint);
            canvas.drawRect(dr, zoneStrokePaint);
        }

        // 4. Subtle futuristic frame brackets
        drawCornerBrackets(canvas, w, h);

        // 5. Animated horizontal radar scan sweep while actively monitoring
        if (scanningActive) {
            scanPos += 0.008f;
            if (scanPos > 1f) scanPos = 0f;
            float sy = scanPos * h;
            canvas.drawLine(0, sy, w, sy, scanPaint);
            postInvalidateOnAnimation();
        }

        // 6. Tracked objects: trails + bounding boxes + labels + confidence
        for (TrackedObject t : tracks) {
            if (showTrails && t.trail.size() >= 2) {
                Path p = new Path();
                PointF first = t.trail.get(0);
                p.moveTo(first.x * w, first.y * h);
                for (int i = 1; i < t.trail.size(); i++) {
                    PointF pt = t.trail.get(i);
                    p.lineTo(pt.x * w, pt.y * h);
                }
                trailPaint.setColor(t.id == lockedTrackId
                    ? Color.argb(230, 56, 189, 248)
                    : Color.argb(150, 34, 211, 238));
                canvas.drawPath(p, trailPaint);
            }

            RectF br = new RectF(t.box.left * w, t.box.top * h, t.box.right * w, t.box.bottom * h);
            boolean locked = t.id == lockedTrackId;
            Paint p = locked ? lockPaint : (t.uncertain ? uncertainPaint : boxPaint);
            canvas.drawRect(br, p);

            if (locked) {
                float cx = br.centerX();
                float cy = br.centerY();
                canvas.drawLine(cx - 18f, cy, cx + 18f, cy, lockPaint);
                canvas.drawLine(cx, cy - 18f, cx, cy + 18f, lockPaint);
            }

            String caption = String.format(Locale.ROOT, "%s %s %.0f%%%s",
                t.tag(),
                t.label.toUpperCase(Locale.ROOT),
                t.score * 100f,
                t.uncertain ? " ?" : "");
            float tw = textPaint.measureText(caption);
            float ly = Math.max(40f, br.top);
            canvas.drawRect(br.left, ly - 38f, br.left + tw + 18f, ly, labelBgPaint);
            textPaint.setColor(t.uncertain ? Color.parseColor("#FDE68A") : (locked ? Color.parseColor("#7DD3FC") : Color.parseColor("#E0F2FE")));
            canvas.drawText(caption, br.left + 9f, ly - 10f, textPaint);
        }

        // 7. Alert edge pulse
        if (alertFlash) {
            if (System.currentTimeMillis() > alertFlashUntilMs) {
                alertFlash = false;
            } else {
                Paint warnBorder = new Paint();
                warnBorder.setStyle(Paint.Style.STROKE);
                warnBorder.setStrokeWidth(14f);
                warnBorder.setColor(Color.argb(170, 239, 68, 68));
                canvas.drawRect(0, 0, w, h, warnBorder);
                postInvalidateDelayed(90);
            }
        }
    }

    private void drawCornerBrackets(Canvas c, float w, float h) {
        float m = 24f;
        float len = Math.min(w, h) * 0.08f;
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
