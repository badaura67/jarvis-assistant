package com.jarvis.assistant.vision;

import android.graphics.PointF;
import android.graphics.RectF;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable and mutable data models for JARVIS Vision.
 * All coordinates are normalized to [0..1] relative to the displayed frame so tracking,
 * virtual zones, heatmaps, and HUD rendering stay resolution-independent.
 */
public final class VisionModels {
    private VisionModels() {}

    public static final class DetectionBox {
        public final String label;
        public final float score;
        public final RectF box; // normalized [0..1]
        public final boolean uncertain;

        public DetectionBox(String label, float score, RectF box, float certainThreshold) {
            this.label = label == null ? "object" : label.toLowerCase(Locale.ROOT).trim();
            this.score = score;
            this.box = new RectF(box);
            this.uncertain = score < certainThreshold;
        }
    }

    public static final class TrackedObject {
        public final int id;
        public String label;
        public float score;
        public boolean uncertain;
        public RectF box; // normalized [0..1]
        public final List<PointF> trail = new ArrayList<>();
        public String direction = "Stationary";
        public String movementStatus = "Entering"; // Entering | Stationary | Moving | Leaving
        public float speedPerSec = 0f; // normalized units per second
        public float totalDisplacement = 0f;
        public long firstSeenMs;
        public long lastSeenMs;
        public int missedFrames = 0;
        public final Map<String, Long> zoneEnterMs = new HashMap<>();

        public TrackedObject(int id, DetectionBox det, long nowMs) {
            this.id = id;
            this.label = det.label;
            this.score = det.score;
            this.uncertain = det.uncertain;
            this.box = new RectF(det.box);
            this.firstSeenMs = nowMs;
            this.lastSeenMs = nowMs;
            this.movementStatus = "Entering";
            this.trail.add(new PointF(det.box.centerX(), det.box.centerY()));
        }

        public String tag() {
            return String.format(Locale.ROOT, "T-%02d", id);
        }

        public float centerX() {
            return box.centerX();
        }

        public float centerY() {
            return box.centerY();
        }

        public boolean isMoving() {
            return "Moving".equals(movementStatus) || speedPerSec >= 0.045f;
        }

        public String directionArrow() {
            switch (direction) {
                case "N": return "↑";
                case "NE": return "↗";
                case "E": return "→";
                case "SE": return "↘";
                case "S": return "↓";
                case "SW": return "↙";
                case "W": return "←";
                case "NW": return "↖";
                default: return "•";
            }
        }

        public boolean isVehicle() {
            return "car".equals(label) || "motorcycle".equals(label)
                || "bus".equals(label) || "truck".equals(label) || "bicycle".equals(label);
        }
    }

    public static final class MonitoringZone {
        public final String id;
        public final String name;
        public final RectF rect; // normalized [0..1]
        public boolean restricted;

        public MonitoringZone(String id, String name, RectF rect, boolean restricted) {
            this.id = id;
            this.name = name;
            this.rect = new RectF(
                Math.max(0f, Math.min(1f, rect.left)),
                Math.max(0f, Math.min(1f, rect.top)),
                Math.max(0f, Math.min(1f, rect.right)),
                Math.max(0f, Math.min(1f, rect.bottom))
            );
            this.restricted = restricted;
        }

        public boolean contains(float nx, float ny) {
            return rect.contains(nx, ny);
        }
    }

    public static final class VisionEvent {
        public final String id;
        public final long timestampMs;
        public final String category;
        public final String message;
        public final float confidence;
        public final String zoneName;
        public final String trackTag;
        public final RectF box; // nullable
        public final String snapshotFile; // optional encrypted file name

        public VisionEvent(String id, long timestampMs, String category, String message,
                           float confidence, String zoneName, String trackTag,
                           RectF box, String snapshotFile) {
            this.id = id;
            this.timestampMs = timestampMs;
            this.category = category;
            this.message = message;
            this.confidence = confidence;
            this.zoneName = zoneName == null ? "" : zoneName;
            this.trackTag = trackTag == null ? "" : trackTag;
            this.box = box == null ? null : new RectF(box);
            this.snapshotFile = snapshotFile == null ? "" : snapshotFile;
        }
    }

    public static final class VisionConfig {
        public int sensitivity = 1; // 0 = low, 1 = medium, 2 = high
        public int targetFps = 6;
        public boolean useFrontCamera = false;
        public boolean useGpu = false;
        public boolean showTrails = true;
        public boolean showHeatmap = false;
        public boolean voiceAlerts = true;
        public boolean saveSnapshots = false; // OFF by default for privacy
        public int retentionDays = 7;
        public int cooldownSeconds = 12;
        public int dwellAlertSeconds = 10;
        public int resolutionMode = 1; // 0=480p, 1=720p, 2=1080p

        public float confidenceThreshold() {
            if (sensitivity == 0) return 0.58f;
            if (sensitivity == 2) return 0.30f;
            return 0.42f;
        }

        public float certainThreshold() {
            return Math.min(0.85f, confidenceThreshold() + 0.16f);
        }

        public float fastSpeedThreshold() {
            if (sensitivity == 0) return 0.55f;
            if (sensitivity == 2) return 0.25f;
            return 0.38f;
        }
    }
}
