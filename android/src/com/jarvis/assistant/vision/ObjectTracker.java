package com.jarvis.assistant.vision;

import android.graphics.PointF;
import android.graphics.RectF;

import com.jarvis.assistant.vision.VisionModels.DetectionBox;
import com.jarvis.assistant.vision.VisionModels.MonitoringZone;
import com.jarvis.assistant.vision.VisionModels.TrackedObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Deterministic multi-object tracker using IoU + centroid proximity matching.
 * Computes stable track IDs, movement direction, approximate normalized speed,
 * trail history, zone entry/exit transitions, and a decaying spatial heatmap.
 */
public final class ObjectTracker {
    public static final int HEATMAP_SIZE = 16;
    private static final int MAX_TRAIL = 24;
    private static final int MAX_MISSED_FRAMES = 6;

    private final List<TrackedObject> tracks = new ArrayList<>();
    private final float[][] heatmap = new float[HEATMAP_SIZE][HEATMAP_SIZE];
    private int nextId = 1;

    public static final class UpdateResult {
        public final List<TrackedObject> activeTracks = new ArrayList<>();
        public final List<TrackedObject> enteredObjects = new ArrayList<>();
        public final List<TrackedObject> exitedObjects = new ArrayList<>();
        public final List<ZoneTransition> zoneTransitions = new ArrayList<>();
    }

    public static final class ZoneTransition {
        public final TrackedObject track;
        public final MonitoringZone zone;
        public final boolean entered;

        public ZoneTransition(TrackedObject track, MonitoringZone zone, boolean entered) {
            this.track = track;
            this.zone = zone;
            this.entered = entered;
        }
    }

    public synchronized void reset() {
        tracks.clear();
        for (int r = 0; r < HEATMAP_SIZE; r++) {
            for (int c = 0; c < HEATMAP_SIZE; c++) {
                heatmap[r][c] = 0f;
            }
        }
    }

    public synchronized float[][] getHeatmapSnapshot() {
        float[][] copy = new float[HEATMAP_SIZE][HEATMAP_SIZE];
        for (int r = 0; r < HEATMAP_SIZE; r++) {
            System.arraycopy(heatmap[r], 0, copy[r], 0, HEATMAP_SIZE);
        }
        return copy;
    }

    public synchronized UpdateResult update(List<DetectionBox> detections, List<MonitoringZone> zones, long nowMs) {
        UpdateResult out = new UpdateResult();

        // Decay heatmap gently every frame
        for (int r = 0; r < HEATMAP_SIZE; r++) {
            for (int c = 0; c < HEATMAP_SIZE; c++) {
                heatmap[r][c] *= 0.965f;
            }
        }

        boolean[] matchedTrack = new boolean[tracks.size()];
        boolean[] matchedDet = new boolean[detections.size()];

        // Greedy best-match using IoU (primary) + centroid distance fallback (secondary)
        while (true) {
            float bestScore = -1f;
            int bestT = -1;
            int bestD = -1;

            for (int ti = 0; ti < tracks.size(); ti++) {
                if (matchedTrack[ti]) continue;
                TrackedObject t = tracks.get(ti);
                for (int di = 0; di < detections.size(); di++) {
                    if (matchedDet[di]) continue;
                    DetectionBox d = detections.get(di);
                    if (!t.label.equals(d.label) && computeIoU(t.box, d.box) < 0.45f) continue;

                    float iou = computeIoU(t.box, d.box);
                    float dist = centroidDist(t.box, d.box);
                    float score = iou > 0.10f ? (1f + iou) : (dist < 0.16f ? (0.5f - dist) : -1f);
                    if (score > bestScore) {
                        bestScore = score;
                        bestT = ti;
                        bestD = di;
                    }
                }
            }

            if (bestT < 0 || bestD < 0) break;
            matchedTrack[bestT] = true;
            matchedDet[bestD] = true;

            TrackedObject t = tracks.get(bestT);
            DetectionBox d = detections.get(bestD);
            applyMatch(t, d, nowMs);
        }

        // Handle unmatched existing tracks
        Iterator<TrackedObject> it = tracks.iterator();
        int idx = 0;
        while (it.hasNext()) {
            TrackedObject t = it.next();
            if (!matchedTrack[idx]) {
                t.missedFrames++;
                t.movementStatus = "Leaving";
                if (t.missedFrames > MAX_MISSED_FRAMES) {
                    out.exitedObjects.add(t);
                    it.remove();
                }
            }
            idx++;
        }

        // Spawn new tracks for unmatched detections
        for (int di = 0; di < detections.size(); di++) {
            if (matchedDet[di]) continue;
            TrackedObject fresh = new TrackedObject(nextId++, detections.get(di), nowMs);
            fresh.movementStatus = "Entering";
            tracks.add(fresh);
            out.enteredObjects.add(fresh);
            stampHeatmap(fresh.centerX(), fresh.centerY(), 0.25f);
        }

        // Update zone entry/exit state for visible tracks
        for (TrackedObject t : tracks) {
            if (t.missedFrames == 0) {
                out.activeTracks.add(t);
                float cx = t.centerX();
                float cy = t.centerY();
                for (MonitoringZone z : zones) {
                    boolean inside = z.contains(cx, cy);
                    boolean wasInside = t.zoneEnterMs.containsKey(z.id);
                    if (inside && !wasInside) {
                        t.zoneEnterMs.put(z.id, nowMs);
                        out.zoneTransitions.add(new ZoneTransition(t, z, true));
                    } else if (!inside && wasInside) {
                        t.zoneEnterMs.remove(z.id);
                        out.zoneTransitions.add(new ZoneTransition(t, z, false));
                    }
                }
            }
        }

        return out;
    }

    private void applyMatch(TrackedObject t, DetectionBox d, long nowMs) {
        float prevX = t.centerX();
        float prevY = t.centerY();
        float dtSec = Math.max(0.05f, (nowMs - t.lastSeenMs) / 1000f);

        t.label = d.label;
        t.score = d.score;
        t.uncertain = d.uncertain;
        t.box = new RectF(d.box);
        t.lastSeenMs = nowMs;
        t.missedFrames = 0;

        float nx = t.centerX();
        float ny = t.centerY();
        float dx = nx - prevX;
        float dy = ny - prevY;
        float dist = (float) Math.hypot(dx, dy);

        // Smooth speed slightly to reduce frame-to-frame box jitter
        float instSpeed = dist / dtSec;
        t.speedPerSec = t.speedPerSec * 0.55f + instSpeed * 0.45f;
        t.direction = classifyDirection(dx, dy, dist);
        if (dist >= 0.015f || t.speedPerSec >= 0.045f) {
            t.movementStatus = "Moving";
        } else if ((nowMs - t.firstSeenMs) < 1200L) {
            t.movementStatus = "Entering";
        } else {
            t.movementStatus = "Stationary";
        }

        t.trail.add(new PointF(nx, ny));
        while (t.trail.size() > MAX_TRAIL) {
            t.trail.remove(0);
        }
        if (!t.trail.isEmpty()) {
            PointF origin = t.trail.get(0);
            t.totalDisplacement = (float) Math.hypot(nx - origin.x, ny - origin.y);
        }

        stampHeatmap(nx, ny, dist > 0.015f ? 0.45f : 0.18f);
    }

    private void stampHeatmap(float nx, float ny, float weight) {
        int col = Math.max(0, Math.min(HEATMAP_SIZE - 1, (int) (nx * HEATMAP_SIZE)));
        int row = Math.max(0, Math.min(HEATMAP_SIZE - 1, (int) (ny * HEATMAP_SIZE)));
        heatmap[row][col] = Math.min(1f, heatmap[row][col] + weight);
    }

    private static String classifyDirection(float dx, float dy, float dist) {
        if (dist < 0.012f) return "Stationary";
        double deg = Math.toDegrees(Math.atan2(-dy, dx)); // +Y is down on screen
        if (deg >= -22.5 && deg < 22.5) return "E";
        if (deg >= 22.5 && deg < 67.5) return "NE";
        if (deg >= 67.5 && deg < 112.5) return "N";
        if (deg >= 112.5 && deg < 157.5) return "NW";
        if (deg >= 157.5 || deg < -157.5) return "W";
        if (deg >= -157.5 && deg < -112.5) return "SW";
        if (deg >= -112.5 && deg < -67.5) return "S";
        return "SE";
    }

    public static float computeIoU(RectF a, RectF b) {
        float left = Math.max(a.left, b.left);
        float top = Math.max(a.top, b.top);
        float right = Math.min(a.right, b.right);
        float bottom = Math.min(a.bottom, b.bottom);
        if (right <= left || bottom <= top) return 0f;
        float inter = (right - left) * (bottom - top);
        float areaA = Math.max(0f, a.width()) * Math.max(0f, a.height());
        float areaB = Math.max(0f, b.width()) * Math.max(0f, b.height());
        float union = areaA + areaB - inter;
        return union <= 0f ? 0f : inter / union;
    }

    private static float centroidDist(RectF a, RectF b) {
        return (float) Math.hypot(a.centerX() - b.centerX(), a.centerY() - b.centerY());
    }
}
