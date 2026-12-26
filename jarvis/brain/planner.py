"""Task decomposition, multi-step execution planner, and live progress tracker."""

from __future__ import annotations

import re
import threading
import time
import uuid
from dataclasses import dataclass, field
from typing import Any


@dataclass
class TaskStep:
    index: int
    description: str
    tool: str
    params: dict[str, Any] = field(default_factory=dict)
    status: str = "pending"  # pending | running | done | failed | cancelled
    result: Any = None
    error: str | None = None
    attempts: int = 0


@dataclass
class TaskPlan:
    id: str
    goal: str
    steps: list[TaskStep]
    status: str = "pending"  # pending | running | done | failed | cancelled
    created_at: float = field(default_factory=time.time)
    finished_at: float | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "goal": self.goal,
            "status": self.status,
            "created_at": self.created_at,
            "finished_at": self.finished_at,
            "steps": [
                {
                    "index": s.index,
                    "description": s.description,
                    "tool": s.tool,
                    "status": s.status,
                    "attempts": s.attempts,
                    "error": s.error,
                    "summary": str(s.result)[:200] if s.result is not None else None,
                }
                for s in self.steps
            ],
        }


class TaskPlanner:
    """Breaks complex user requests into ordered tool-execution steps and tracks live state."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._plans: dict[str, TaskPlan] = {}
        self._cancelled = False

    def cancel_all(self, reason: str = "emergency_stop") -> None:
        """Immediately cancel every pending or running task plan (invoked by failsafe)."""
        with self._lock:
            self._cancelled = True
            for plan in self._plans.values():
                if plan.status in {"pending", "running"}:
                    plan.status = "cancelled"
                    plan.finished_at = time.time()
                    for step in plan.steps:
                        if step.status in {"pending", "running"}:
                            step.status = "cancelled"
                            step.error = f"Cancelled: {reason}"

    def reset_cancellation(self) -> None:
        with self._lock:
            self._cancelled = False

    def is_cancelled(self) -> bool:
        with self._lock:
            return self._cancelled

    def decompose(self, goal: str) -> TaskPlan:
        """Decompose a natural-language goal (including chained `and then` / `and` clauses)."""
        raw_parts = re.split(r"\s+(?:and then|then|after that|;)\s+", goal.strip(), flags=re.IGNORECASE)
        if len(raw_parts) == 1 and re.search(r"\b(briefing|status report|good morning)\b", goal, re.I):
            raw_parts = ["clock", "weather_brief", "news_intel", "memory_summary"]

        steps: list[TaskStep] = []
        for idx, part in enumerate(raw_parts, start=1):
            tool, params, desc = self._route_clause(part.strip())
            steps.append(TaskStep(index=idx, description=desc, tool=tool, params=params))

        plan = TaskPlan(id=f"task_{uuid.uuid4().hex[:10]}", goal=goal.strip(), steps=steps)
        with self._lock:
            self._plans[plan.id] = plan
            # Keep last 50 plans in memory
            if len(self._plans) > 50:
                oldest = sorted(self._plans.values(), key=lambda p: p.created_at)[:-50]
                for old in oldest:
                    self._plans.pop(old.id, None)
        return plan

    @staticmethod
    def _route_clause(text: str) -> tuple[str, dict[str, Any], str]:
        lower = text.lower()

        if text == "clock" or (re.search(r"\b(time|date|clock)\b", lower) and len(lower) < 40):
            return "clock", {}, "Check current local time and date"

        if text == "memory_summary" or re.search(r"\b(show|list|read|my)\s+(notes|memories|reminders)\b", lower):
            return "memory_list", {"scope": "long_term", "limit": 6}, "Read stored long-term memories"

        remember_match = re.match(r"^(?:remember|note|save note|remind me to)[:\s]+(.+)", text, re.I)
        if remember_match:
            return "memory_add", {"content": remember_match.group(1).strip(), "scope": "long_term"}, "Save encrypted memory note"

        search_mem = re.match(r"^(?:recall|search memory for|what do you remember about)\s+(.+)", text, re.I)
        if search_mem:
            return "memory_search", {"query": search_mem.group(1).strip()}, "Search encrypted memory"

        calc_match = re.match(r"^(?:calculate|calc|compute|solve|what is)\s+(.+)", text, re.I)
        if calc_match and re.search(r"[0-9]", calc_match.group(1)) and re.search(r"[+\-*/×÷^()]", calc_match.group(1)):
            return "math", {"expression": calc_match.group(1).strip()}, "Evaluate arithmetic safely"
        if re.match(r"^[0-9+\-*/×÷^().%\s]+$", text) and re.search(r"[+\-*/×÷^]", text):
            return "math", {"expression": text}, "Evaluate arithmetic safely"

        pct_match = re.search(r"(\d+(?:\.\d+)?)\s*%\s*of\s*(\d+(?:\.\d+)?)", lower)
        if pct_match:
            a, b = pct_match.group(1), pct_match.group(2)
            return "math", {"expression": f"({a} / 100) * {b}"}, f"Calculate {a}% of {b}"

        fx_match = re.search(r"(?:convert\s+)?(\d+(?:\.\d+)?)\s*([a-zA-Z]{3})\s+(?:to|in|into)\s+([a-zA-Z]{3})\b", text, re.I)
        if fx_match and fx_match.group(2).upper() in {"USD", "INR", "EUR", "GBP", "AED", "JPY", "AUD", "CAD", "SGD", "CNY", "SAR"}:
            return "currency", {"amount": float(fx_match.group(1)), "from_cur": fx_match.group(2).upper(), "to_cur": fx_match.group(3).upper()}, f"Convert {fx_match.group(1)} {fx_match.group(2).upper()} to {fx_match.group(3).upper()}"

        unit_match = re.search(r"(?:convert\s+)?(-?\d+(?:\.\d+)?)\s*(km|kilometers?|kilometres?|mi|miles?|m|meters?|metres?|cm|ft|feet|foot|in|inch|inches|kg|kilograms?|g|grams?|lb|pounds?|oz|ounces?|c|celsius|f|fahrenheit|k|kelvin|kb|mb|gb|tb|hr|hours?|min|minutes?|sec|seconds?)\s+(?:to|in|into)\s+([a-zA-Z]+)", lower)
        if unit_match:
            return "units", {"value": float(unit_match.group(1)), "from_unit": unit_match.group(2), "to_unit": unit_match.group(3)}, f"Convert {unit_match.group(1)} {unit_match.group(2)} to {unit_match.group(3)}"

        dict_match = re.match(r"^(?:define|meaning of|definition of|what does)\s+([a-zA-Z\-]+)(?:\s+mean)?\??$", text, re.I)
        if dict_match:
            return "dictionary", {"word": dict_match.group(1).strip()}, f"Look up meaning of {dict_match.group(1)}"

        if re.search(r"\b(flip a coin|toss a coin|coin flip|roll a die|roll a dice|dice roll)\b", lower):
            return "random", {"kind": lower}, "Run random utility"

        if re.match(r"^(?:write|draft|compose|create|make)\s+(?:an?\s+|me\s+a\s+)?(?:email|mail|message|letter|checklist|to-do|todo|study plan|workout|schedule|plan|routine)\b", lower):
            return "draft", {"task_text": text}, "Draft structured document locally"

        if text == "weather_brief":
            return "weather", {"city": "Delhi"}, "Fetch current weather"
        weather_match = re.search(r"weather(?:\s+(?:in|for|at))?\s+([a-zA-Z\s,]+)\??$", text, re.I)
        if weather_match:
            return "weather", {"city": weather_match.group(1).strip()}, f"Fetch weather for {weather_match.group(1).strip()}"

        if text == "news_intel" or re.search(r"\b(news|headlines|intel|daily briefing)\b", lower):
            cat = "India" if "india" in lower else "Tech" if re.search(r"\b(tech|ai)\b", lower) else "Science" if re.search(r"\b(science|space)\b", lower) else "World" if "world" in lower else "All"
            return "news_intel", {"category": cat}, f"Gather {cat} intelligence headlines"

        timer_match = re.search(r"timer.*?(\d+)\s*(s|sec|second|seconds|m|min|minute|minutes|h|hr|hour|hours)", lower)
        if timer_match:
            qty = int(timer_match.group(1))
            unit = timer_match.group(2)[0]
            seconds = qty * 3600 if unit == "h" else qty * 60 if unit == "m" else qty
            return "timer", {"seconds": seconds, "label": f"{qty}{unit} Timer"}, f"Set {qty}{unit} timer"

        url_match = re.search(r"(https?://[^\s]+)", text)
        if url_match and re.search(r"\b(open|read|browse|visit|fetch|summarize)\b", lower):
            return "browser_read", {"url": url_match.group(1).rstrip(".,)")}, "Read webpage via browser agent"

        web_search = re.match(r"^(?:search|google|look up|research)\s+(.+)", text, re.I)
        if web_search:
            return "browser_search", {"query": web_search.group(1).strip()}, "Search the web safely"

        if re.search(r"\b(prefer|call me|address me as)\b", lower):
            return "preference", {"text": text}, "Update owner preference"

        return "chat", {"prompt": text}, "Autonomous reasoning & multi-source resolution"

    def list_plans(self, limit: int = 20) -> list[dict[str, Any]]:
        with self._lock:
            ordered = sorted(self._plans.values(), key=lambda p: p.created_at, reverse=True)
            return [p.to_dict() for p in ordered[:limit]]
