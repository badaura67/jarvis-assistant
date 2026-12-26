"""JARVIS Vision — Deterministic Spatial Tracking, Zone Alerting, and Privacy Rules.

Provides a testable reference implementation matching the Android CameraX + MediaPipe
Vision engine (`ObjectTracker`, `ActivityEngine`, `VisionEventStore`, voice routing).
Never performs simulated detections or infers personal traits from appearance.
"""

from __future__ import annotations

import math
import re
from dataclasses import dataclass, field
from typing import Any


@dataclass
class Detection:
    label: str
    score: float
    box: tuple[float, float, float, float]  # normalized (left, top, right, bottom)
    uncertain: bool = False


@dataclass
class Zone:
    id: str
    name: str
    rect: tuple[float, float, float, float]
    restricted: bool = True

    def contains(self, nx: float, ny: float) -> bool:
        l, t, r, b = self.rect
        return l <= nx <= r and t <= ny <= b


@dataclass
class Track:
    id: int
    label: str
    score: float
    uncertain: bool
    box: tuple[float, float, float, float]
    first_seen: float
    last_seen: float
    trail: list[tuple[float, float]] = field(default_factory=list)
    direction: str = "Stationary"
    speed: float = 0.0
    missed: int = 0
    zone_enter: dict[str, float] = field(default_factory=dict)

    @property
    def center(self) -> tuple[float, float]:
        return ((self.box[0] + self.box[2]) * 0.5, (self.box[1] + self.box[3]) * 0.5)

    @property
    def tag(self) -> str:
        return f"T-{self.id:02d}"


def compute_iou(a: tuple[float, float, float, float], b: tuple[float, float, float, float]) -> float:
    l = max(a[0], b[0])
    t = max(a[1], b[1])
    r = min(a[2], b[2])
    bm = min(a[3], b[3])
    if r <= l or bm <= t:
        return 0.0
    inter = (r - l) * (bm - t)
    area_a = max(0.0, a[2] - a[0]) * max(0.0, a[3] - a[1])
    area_b = max(0.0, b[2] - b[0]) * max(0.0, b[3] - b[1])
    union = area_a + area_b - inter
    return 0.0 if union <= 0.0 else inter / union


def classify_direction(dx: float, dy: float, dist: float) -> str:
    if dist < 0.012:
        return "Stationary"
    deg = math.degrees(math.atan2(-dy, dx))
    if -22.5 <= deg < 22.5:
        return "E"
    if 22.5 <= deg < 67.5:
        return "NE"
    if 67.5 <= deg < 112.5:
        return "N"
    if 112.5 <= deg < 157.5:
        return "NW"
    if deg >= 157.5 or deg < -157.5:
        return "W"
    if -157.5 <= deg < -112.5:
        return "SW"
    if -112.5 <= deg < -67.5:
        return "S"
    return "SE"


def detect_obstruction(luminance_samples: list[float]) -> dict[str, Any]:
    """Detect covered/blocked lens from real frame luminance samples."""
    if not luminance_samples:
        return {"obstructed": False, "mean": 0.0, "variance": 0.0}
    mean = sum(luminance_samples) / len(luminance_samples)
    variance = sum((x - mean) ** 2 for x in luminance_samples) / len(luminance_samples)
    obstructed = mean < 18.0 or variance < 22.0
    return {"obstructed": obstructed, "mean": round(mean, 2), "variance": round(variance, 2)}


class VisionTracker:
    """Multi-object IoU + centroid tracker with zone transitions and cooldown alerts."""

    def __init__(self, cooldown_sec: float = 12.0, dwell_sec: float = 10.0) -> None:
        self.tracks: list[Track] = []
        self._next_id = 1
        self._cooldowns: dict[tuple[str, str, str], float] = {}
        self.cooldown_sec = cooldown_sec
        self.dwell_sec = dwell_sec

    def _allow(self, category: str, scope: str, subject: str, now: float) -> bool:
        key = (category, scope, subject)
        prev = self._cooldowns.get(key)
        if prev is not None and (now - prev) < self.cooldown_sec:
            return False
        self._cooldowns[key] = now
        return True

    def update(self, detections: list[Detection], zones: list[Zone], now: float) -> dict[str, Any]:
        matched_t: set[int] = set()
        matched_d: set[int] = set()
        events: list[dict[str, Any]] = []

        while True:
            best_score = -1.0
            best_pair: tuple[int, int] | None = None
            for ti, tr in enumerate(self.tracks):
                if ti in matched_t:
                    continue
                for di, det in enumerate(detections):
                    if di in matched_d:
                        continue
                    iou = compute_iou(tr.box, det.box)
                    if tr.label != det.label and iou < 0.45:
                        continue
                    dc = ((det.box[0] + det.box[2]) * 0.5, (det.box[1] + det.box[3]) * 0.5)
                    dist = math.hypot(dc[0] - tr.center[0], dc[1] - tr.center[1])
                    score = (1.0 + iou) if iou > 0.10 else ((0.5 - dist) if dist < 0.16 else -1.0)
                    if score > best_score:
                        best_score = score
                        best_pair = (ti, di)
            if not best_pair:
                break
            ti, di = best_pair
            matched_t.add(ti)
            matched_d.add(di)
            tr = self.tracks[ti]
            det = detections[di]
            px, py = tr.center
            dt = max(0.05, now - tr.last_seen)
            tr.box = det.box
            tr.score = det.score
            tr.uncertain = det.uncertain
            tr.last_seen = now
            tr.missed = 0
            nx, ny = tr.center
            dx, dy = nx - px, ny - py
            dist = math.hypot(dx, dy)
            tr.direction = classify_direction(dx, dy, dist)
            tr.speed = dist / dt
            tr.trail.append((nx, ny))
            tr.trail = tr.trail[-24:]

        for ti, tr in enumerate(self.tracks):
            if ti not in matched_t:
                tr.missed += 1
        self.tracks = [tr for tr in self.tracks if tr.missed <= 6]

        for di, det in enumerate(detections):
            if di in matched_d:
                continue
            tr = Track(
                id=self._next_id,
                label=det.label,
                score=det.score,
                uncertain=det.uncertain,
                box=det.box,
                first_seen=now,
                last_seen=now,
            )
            tr.trail.append(tr.center)
            self._next_id += 1
            self.tracks.append(tr)

        for tr in self.tracks:
            if tr.missed != 0:
                continue
            cx, cy = tr.center
            for z in zones:
                if not z.restricted:
                    continue
                inside = z.contains(cx, cy)
                was_inside = z.id in tr.zone_enter
                if inside and not was_inside:
                    tr.zone_enter[z.id] = now
                    if self._allow("zone_entry", z.id, tr.tag, now):
                        subject = f"a vehicle ({tr.label})" if tr.label in {"car", "motorcycle", "bus", "truck"} else f"an object ({tr.label})"
                        events.append({"category": "zone_entry", "zone": z.name, "track": tr.tag, "message": f"Sir, {subject} has entered {z.name}.", "confidence": tr.score})
                elif inside and was_inside:
                    dwell = now - tr.zone_enter[z.id]
                    if dwell >= self.dwell_sec and self._allow("prolonged_presence", z.id, tr.tag, now):
                        events.append({"category": "prolonged_presence", "zone": z.name, "track": tr.tag, "message": f"Sir, {tr.label} ({tr.tag}) has remained in {z.name} for {int(dwell)} seconds.", "confidence": tr.score})
                elif not inside and was_inside:
                    del tr.zone_enter[z.id]
                    if self._allow("zone_exit", z.id, tr.tag, now):
                        events.append({"category": "zone_exit", "zone": z.name, "track": tr.tag, "message": f"{tr.label} exited {z.name}.", "confidence": tr.score})

        return {"tracks": [t for t in self.tracks if t.missed == 0], "events": events}


def parse_vision_voice_command(text: str) -> str | None:
    """Map supported JARVIS Vision voice commands to canonical actions."""
    lower = (text or "").lower().strip()
    if re.search(r"\b(stop camera monitoring|shutdown camera|close vision)\b", lower):
        return "stop"
    if re.search(r"\btrack the (?:moving )?(?:vehicle|car|truck|motorcycle)\b", lower):
        return "track_vehicle"
    if re.search(r"\balert me when someone enters (?:this|the) zone\b", lower):
        return "arm_zone_alert"
    if re.search(r"\b(analyze what you see|explain what is happening)\b", lower):
        return "analyze_scene"
    if re.search(r"\b(activate|open|start|launch) (?:jarvis )?vision\b", lower):
        return "activate"
    return None


def project_fill_center(nx: float, ny: float, fw: float, fh: float, vw: float, vh: float) -> tuple[float, float]:
    """Project normalized [0..1] frame coordinates onto PreviewView FILL_CENTER display coordinates."""
    if fw <= 0 or fh <= 0 or vw <= 0 or vh <= 0:
        return (nx * vw, ny * vh)
    scale = max(vw / fw, vh / fh)
    sw, sh = fw * scale, fh * scale
    ox, oy = (vw - sw) * 0.5, (vh - sh) * 0.5
    return (ox + nx * sw, oy + ny * sh)


def assess_screen_state(luminance_samples: list[float]) -> dict[str, Any]:
    """Conservatively estimate whether a detected screen region appears dark/off, bright/on, or unclear."""
    if not luminance_samples:
        return {"state": "unclear", "mean": 0.0, "std": 0.0}
    mean = sum(luminance_samples) / len(luminance_samples)
    var = sum((x - mean) ** 2 for x in luminance_samples) / len(luminance_samples)
    std = math.sqrt(max(0.0, var))
    if mean < 28.0 and std < 18.0:
        return {"state": "likely_off", "mean": round(mean, 1), "std": round(std, 1)}
    if mean > 55.0 or std > 34.0:
        return {"state": "likely_on_or_lit", "mean": round(mean, 1), "std": round(std, 1)}
    return {"state": "unclear", "mean": round(mean, 1), "std": round(std, 1)}
