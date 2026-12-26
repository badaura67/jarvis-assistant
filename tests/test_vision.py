"""Unit tests for JARVIS Vision tracking, zone alerting, obstruction detection, and voice commands."""

from __future__ import annotations

import unittest

from jarvis.vision import (
    Detection,
    VisionTracker,
    Zone,
    assess_screen_state,
    compute_iou,
    detect_obstruction,
    parse_vision_voice_command,
    project_fill_center,
)


class TestJarvisVision(unittest.TestCase):
    def test_iou_and_stable_tracking(self) -> None:
        self.assertGreater(compute_iou((0.1, 0.1, 0.4, 0.4), (0.15, 0.12, 0.45, 0.42)), 0.5)
        self.assertEqual(compute_iou((0.0, 0.0, 0.1, 0.1), (0.8, 0.8, 0.9, 0.9)), 0.0)

        tracker = VisionTracker(cooldown_sec=10.0, dwell_sec=5.0)
        r1 = tracker.update([Detection("car", 0.88, (0.10, 0.20, 0.30, 0.40))], [], now=1.0)
        r2 = tracker.update([Detection("car", 0.91, (0.20, 0.20, 0.40, 0.40))], [], now=2.0)

        self.assertEqual(len(r1["tracks"]), 1)
        self.assertEqual(len(r2["tracks"]), 1)
        self.assertEqual(r1["tracks"][0].id, r2["tracks"][0].id)
        self.assertEqual(r2["tracks"][0].direction, "E")
        self.assertGreater(r2["tracks"][0].speed, 0.05)

    def test_zone_entry_cooldown_and_dwell_use_neutral_language(self) -> None:
        tracker = VisionTracker(cooldown_sec=12.0, dwell_sec=10.0)
        zone_a = Zone(id="za", name="Zone A", rect=(0.3, 0.3, 0.8, 0.8), restricted=True)

        # Enter Zone A
        r1 = tracker.update([Detection("car", 0.85, (0.4, 0.4, 0.6, 0.6))], [zone_a], now=10.0)
        self.assertEqual(len(r1["events"]), 1)
        self.assertEqual(r1["events"][0]["category"], "zone_entry")
        self.assertIn("vehicle (car) has entered Zone A", r1["events"][0]["message"])

        # Same frame shortly after must not spam duplicate zone_entry
        r2 = tracker.update([Detection("car", 0.85, (0.41, 0.41, 0.61, 0.61))], [zone_a], now=12.0)
        self.assertEqual(len(r2["events"]), 0)

        # Prolonged presence triggers after dwell_sec
        r3 = tracker.update([Detection("car", 0.85, (0.41, 0.41, 0.61, 0.61))], [zone_a], now=21.0)
        self.assertTrue(any(e["category"] == "prolonged_presence" for e in r3["events"]))

        # Neutral wording check
        for ev in r1["events"] + r3["events"]:
            msg = ev["message"].lower()
            self.assertNotIn("criminal", msg)
            self.assertNotIn("suspicious", msg)

    def test_obstruction_detection(self) -> None:
        dark = detect_obstruction([5.0, 6.0, 4.0, 5.0])
        self.assertTrue(dark["obstructed"])

        flat_covered = detect_obstruction([120.0, 121.0, 120.0, 119.0])
        self.assertTrue(flat_covered["obstructed"])

        normal = detect_obstruction([20.0, 80.0, 150.0, 220.0, 45.0, 190.0])
        self.assertFalse(normal["obstructed"])

    def test_voice_command_routing(self) -> None:
        self.assertEqual(parse_vision_voice_command("Jarvis, activate vision"), "activate")
        self.assertEqual(parse_vision_voice_command("Jarvis, analyze what you see"), "analyze_scene")
        self.assertEqual(parse_vision_voice_command("Jarvis, track the moving vehicle"), "track_vehicle")
        self.assertEqual(parse_vision_voice_command("Jarvis, alert me when someone enters this zone"), "arm_zone_alert")
        self.assertEqual(parse_vision_voice_command("Jarvis, explain what is happening"), "analyze_scene")
        self.assertEqual(parse_vision_voice_command("Jarvis, stop camera monitoring"), "stop")
        self.assertIsNone(parse_vision_voice_command("What is quantum computing?"))

    def test_fill_center_and_screen_state(self) -> None:
        # Center of frame always maps to center of viewport regardless of aspect ratio
        cx, cy = project_fill_center(0.5, 0.5, 1280, 720, 1080, 2400)
        self.assertAlmostEqual(cx, 540.0, places=2)
        self.assertAlmostEqual(cy, 1200.0, places=2)

        self.assertEqual(assess_screen_state([10.0, 12.0, 14.0, 11.0])["state"], "likely_off")
        self.assertEqual(assess_screen_state([20.0, 140.0, 210.0, 90.0])["state"], "likely_on_or_lit")
        self.assertEqual(assess_screen_state([38.0, 42.0, 40.0, 39.0])["state"], "unclear")


if __name__ == "__main__":
    unittest.main()
