package com.jarvis.assistant.vision;

import android.graphics.Bitmap;

import com.jarvis.assistant.vision.ObjectTracker.UpdateResult;
import com.jarvis.assistant.vision.ObjectTracker.ZoneTransition;
import com.jarvis.assistant.vision.VisionModels.MonitoringZone;
import com.jarvis.assistant.vision.VisionModels.TrackedObject;
import com.jarvis.assistant.vision.VisionModels.VisionConfig;
import com.jarvis.assistant.vision.VisionModels.VisionEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Neutral, privacy-safe activity & anomaly detector with cooldown deduplication.
 * Never infers identity, intent, criminality, or suspiciousness from appearance.
 */
public final class ActivityEngine {
    private final Map<String, Long> cooldownMap = new HashMap<>();
    private int obstructionStreak = 0;

    public synchronized void reset() {
        cooldownMap.clear();
        obstructionStreak = 0;
    }

    /**
     * Checks real camera frame luminance mean & variance to detect covered/obstructed lens.
     */
    public synchronized VisionEvent checkObstruction(Bitmap frame, long nowMs, VisionConfig cfg) {
        if (frame == null || frame.isRecycled()) return null;
        int w = frame.getWidth();
        int h = frame.getHeight();
        int stepX = Math.max(1, w / 24);
        int stepY = Math.max(1, h / 24);

        double sum = 0.0;
        double sumSq = 0.0;
        int count = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int px = frame.getPixel(x, y);
                int r = (px >> 16) & 0xFF;
                int g = (px >> 8) & 0xFF;
                int b = px & 0xFF;
                double luma = 0.299 * r + 0.587 * g + 0.114 * b;
                sum += luma;
                sumSq += luma * luma;
                count++;
            }
        }
        if (count == 0) return null;
        double mean = sum / count;
        double variance = Math.max(0.0, (sumSq / count) - (mean * mean));

        boolean obstructed = mean < 18.0 || variance < 22.0;
        if (obstructed) {
            obstructionStreak++;
        } else {
            obstructionStreak = 0;
            return null;
        }

        if (obstructionStreak >= 4 && allowEvent("obstruction", "camera", "lens", nowMs, cfg.cooldownSeconds)) {
            return new VisionEvent(
                UUID.randomUUID().toString(),
                nowMs,
                "camera_obstruction",
                "Sir, the camera view appears to be obstructed.",
                mean < 12.0 ? 0.92f : 0.72f,
                "Camera",
                "",
                null,
                ""
            );
        }
        return null;
    }

    public synchronized List<VisionEvent> evaluate(UpdateResult upd, List<MonitoringZone> zones,
                                                   long nowMs, VisionConfig cfg) {
        List<VisionEvent> events = new ArrayList<>();

        // 1. Restricted zone entries & exits
        for (ZoneTransition zt : upd.zoneTransitions) {
            if (!zt.zone.restricted) continue;
            TrackedObject t = zt.track;
            if (zt.entered) {
                String cat = "zone_entry";
                if (allowEvent(cat, zt.zone.id, t.tag(), nowMs, cfg.cooldownSeconds)) {
                    String subject = t.isVehicle() ? "a vehicle (" + t.label + ")" : "an object (" + t.label + ")";
                    String msg = String.format(Locale.ROOT, "Sir, %s has entered %s.", subject, zt.zone.name);
                    events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, cat, msg,
                        t.score, zt.zone.name, t.tag(), t.box, ""));
                }
            } else {
                String cat = "zone_exit";
                if (allowEvent(cat, zt.zone.id, t.tag(), nowMs, cfg.cooldownSeconds)) {
                    String msg = String.format(Locale.ROOT, "%s exited %s.", t.label, zt.zone.name);
                    events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, cat, msg,
                        t.score, zt.zone.name, t.tag(), t.box, ""));
                }
            }
        }

        // 2. Prolonged presence & rapid movement inside frame
        for (TrackedObject t : upd.activeTracks) {
            if (!t.uncertain && t.speedPerSec >= cfg.fastSpeedThreshold()) {
                if (allowEvent("rapid_motion", "frame", t.tag(), nowMs, cfg.cooldownSeconds)) {
                    String msg = String.format(Locale.ROOT, "Rapid movement observed: %s (%s) heading %s.",
                        t.label, t.tag(), t.direction);
                    events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, "rapid_motion", msg,
                        t.score, "Frame", t.tag(), t.box, ""));
                }
            }

            for (MonitoringZone z : zones) {
                if (!z.restricted) continue;
                Long enteredAt = t.zoneEnterMs.get(z.id);
                if (enteredAt != null) {
                    long dwellSec = (nowMs - enteredAt) / 1000L;
                    if (dwellSec >= cfg.dwellAlertSeconds
                        && allowEvent("prolonged_presence", z.id, t.tag(), nowMs, Math.max(cfg.cooldownSeconds, 20))) {
                        String msg = String.format(Locale.ROOT, "Sir, %s (%s) has remained in %s for %d seconds.",
                            t.label, t.tag(), z.name, dwellSec);
                        events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, "prolonged_presence", msg,
                            t.score, z.name, t.tag(), t.box, ""));
                    }
                }
            }
        }

        // 3. Sudden appearance (only confident detections)
        for (TrackedObject t : upd.enteredObjects) {
            if (!t.uncertain && allowEvent("object_appeared", "frame", t.label, nowMs, Math.max(8, cfg.cooldownSeconds / 2))) {
                String msg = String.format(Locale.ROOT, "Detected %s (%s, %.0f%% confidence).",
                    t.label, t.tag(), t.score * 100f);
                events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, "object_appeared", msg,
                    t.score, "Frame", t.tag(), t.box, ""));
            }
        }

        // 4. Departure / disappearance
        for (TrackedObject t : upd.exitedObjects) {
            if (nowMs - t.firstSeenMs >= 2500L
                && allowEvent("object_departed", "frame", t.tag(), nowMs, cfg.cooldownSeconds)) {
                String msg = String.format(Locale.ROOT, "%s (%s) left the camera view.", t.label, t.tag());
                events.add(new VisionEvent(UUID.randomUUID().toString(), nowMs, "object_departed", msg,
                    t.score, "Frame", t.tag(), t.box, ""));
            }
        }

        return events;
    }

    private boolean allowEvent(String category, String scope, String subject, long nowMs, int cooldownSec) {
        String key = category + "|" + scope + "|" + subject;
        Long prev = cooldownMap.get(key);
        long minGapMs = Math.max(2, cooldownSec) * 1000L;
        if (prev != null && (nowMs - prev) < minGapMs) {
            return false;
        }
        cooldownMap.put(key, nowMs);
        // Bound map growth
        if (cooldownMap.size() > 256) {
            cooldownMap.entrySet().removeIf(e -> (nowMs - e.getValue()) > 120_000L);
        }
        return true;
    }
}
