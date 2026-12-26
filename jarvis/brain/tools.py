"""Safe Autonomous Tool Registry (zero-key knowledge, FX, units, weather fallback, drafts, AST math)."""

from __future__ import annotations

import ast
import datetime as dt
import json
import operator
import random
import re
import urllib.parse
import urllib.request
from typing import Any, Callable

from jarvis.security import AuditLog, InjectionDetector, NetworkPolicy, PermissionManager

_SAFE_OPS: dict[type[ast.AST], Callable[..., Any]] = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.FloorDiv: operator.floordiv,
    ast.Mod: operator.mod,
    ast.Pow: operator.pow,
    ast.UAdd: operator.pos,
    ast.USub: operator.neg,
}


def safe_math_eval(expression: str) -> float | int:
    """Safely evaluate arithmetic using an AST allowlist (never calls `eval()`)."""
    expr = expression.replace("×", "*").replace("÷", "/").replace("^", "**").strip()
    if len(expr) > 120:
        raise ValueError("Expression too long.")
    tree = ast.parse(expr, mode="eval")

    def _eval(node: ast.AST) -> float | int:
        if isinstance(node, ast.Expression):
            return _eval(node.body)
        if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
            return node.value
        if isinstance(node, ast.BinOp) and type(node.op) in _SAFE_OPS:
            left = _eval(node.left)
            right = _eval(node.right)
            if isinstance(node.op, ast.Pow) and abs(right) > 100:
                raise ValueError("Exponent too large.")
            return _SAFE_OPS[type(node.op)](left, right)
        if isinstance(node, ast.UnaryOp) and type(node.op) in _SAFE_OPS:
            return _SAFE_OPS[type(node.op)](_eval(node.operand))
        raise ValueError(f"Unsupported syntax in arithmetic expression: {type(node).__name__}")

    result = _eval(tree)
    return round(result, 6) if isinstance(result, float) else result


def convert_units(value: float, from_unit: str, to_unit: str) -> dict[str, Any]:
    """Offline unit converter covering length, weight, temperature, and data storage."""
    f = from_unit.lower().rstrip("s")
    t = to_unit.lower().rstrip("s")
    aliases = {
        "kilometer": "km", "kilometre": "km", "mile": "mi", "meter": "m", "metre": "m",
        "centimeter": "cm", "centimetre": "cm", "foot": "ft", "feet": "ft", "inch": "in", "inche": "in",
        "kilogram": "kg", "gram": "g", "pound": "lb", "ounce": "oz",
        "celsius": "c", "centigrade": "c", "fahrenheit": "f", "kelvin": "k",
        "hour": "hr", "minute": "min", "second": "sec",
    }
    f = aliases.get(f, f)
    t = aliases.get(t, t)

    if f in {"c", "f", "k"} and t in {"c", "f", "k"}:
        c = value if f == "c" else (value - 32) * 5 / 9 if f == "f" else value - 273.15
        out = c if t == "c" else c * 9 / 5 + 32 if t == "f" else c + 273.15
        out = round(out, 2)
        return {"ok": True, "value": out, "text": f"{value} °{f.upper()} is {out} °{t.upper()}."}

    groups: list[dict[str, float]] = [
        {"m": 1.0, "km": 1000.0, "cm": 0.01, "mm": 0.001, "mi": 1609.344, "ft": 0.3048, "in": 0.0254},
        {"g": 1.0, "kg": 1000.0, "lb": 453.59237, "oz": 28.349523},
        {"b": 1.0, "kb": 1024.0, "mb": 1024.0**2, "gb": 1024.0**3, "tb": 1024.0**4},
        {"sec": 1.0, "min": 60.0, "hr": 3600.0, "day": 86400.0},
    ]
    for grp in groups:
        if f in grp and t in grp:
            out = round((value * grp[f]) / grp[t], 4)
            return {"ok": True, "value": out, "text": f"{value} {f} equals {out} {t}."}
    return {"ok": False, "text": f"I cannot convert from {from_unit} to {to_unit} locally."}


def convert_currency(amount: float, from_cur: str, to_cur: str, network: NetworkPolicy) -> dict[str, Any]:
    """Live currency conversion via Open Exchange Rate API (free, zero API key)."""
    fc = from_cur.upper().strip()
    tc = to_cur.upper().strip()
    url = f"https://open.er-api.com/v6/latest/{urllib.parse.quote(fc)}"
    network.validate_url(url)
    req = urllib.request.Request(url, headers={"User-Agent": "JARVIS/2.2"})
    with urllib.request.urlopen(req, timeout=8) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    rate = (data.get("rates") or {}).get(tc)
    if rate is None:
        return {"ok": False, "text": f"Exchange rate unavailable for {fc} to {tc}."}
    converted = round(amount * float(rate), 2)
    return {
        "ok": True,
        "amount": amount,
        "from": fc,
        "to": tc,
        "rate": rate,
        "result": converted,
        "text": f"{amount:g} {fc} is approximately {converted:,.2f} {tc} (rate: 1 {fc} = {rate:.4f} {tc}).",
    }


def _http_get_json(url: str, network: NetworkPolicy, timeout: int = 8) -> Any:
    network.validate_url(url)
    req = urllib.request.Request(url, headers={"User-Agent": "JARVIS-Assistant/2.2"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def lookup_dictionary(word: str, network: NetworkPolicy) -> dict[str, Any]:
    """Look up English word meanings via free Dictionary API (zero key)."""
    clean = re.sub(r"[^a-zA-Z\-]", "", word.strip()).lower()
    if not clean:
        return {"ok": False, "text": "No valid word supplied."}
    url = f"https://api.dictionaryapi.dev/v2/entries/en/{urllib.parse.quote(clean)}"
    data = _http_get_json(url, network)
    if isinstance(data, list) and data:
        entry = data[0]
        meanings = entry.get("meanings") or []
        if meanings:
            pos = meanings[0].get("partOfSpeech", "")
            defs = meanings[0].get("definitions") or []
            if defs:
                defn = defs[0].get("definition", "")
                ex = defs[0].get("example", "")
                text = f"{clean.title()} ({pos}): {defn}" + (f" Example: {ex}" if ex else "")
                return {"ok": True, "word": clean, "text": text}
    return {"ok": False, "text": f"No dictionary definition found for '{clean}'."}


def lookup_knowledge(query: str, network: NetworkPolicy, detector: InjectionDetector | None = None) -> dict[str, Any]:
    """Multi-source autonomous answer engine (Wikipedia Summary -> Wiki Search -> DuckDuckGo)."""
    q = query.strip()
    if not q:
        return {"ok": False, "tried": [], "text": "No topic provided."}

    tried: list[str] = []
    # 1. Wikipedia direct REST summary
    try:
        tried.append("Wikipedia Summary")
        slug = urllib.parse.quote(q.strip().replace(" ", "_"))
        data = _http_get_json(f"https://en.wikipedia.org/api/rest_v1/page/summary/{slug}", network)
        extract = str(data.get("extract") or "").strip()
        if extract and data.get("type") != "disambiguation":
            if detector and detector.scan(extract).is_suspicious:
                extract = "[External content flagged as suspicious and withheld.]"
            return {"ok": True, "source": "Wikipedia", "title": data.get("title", q), "url": data.get("content_urls", {}).get("desktop", {}).get("page", ""), "text": extract[:520]}
    except Exception:
        pass

    # 2. Wikipedia Search -> top article summary
    try:
        tried.append("Wikipedia Search")
        s_url = f"https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch={urllib.parse.quote(q)}&format=json&srlimit=2"
        s_data = _http_get_json(s_url, network)
        hits = (s_data.get("query") or {}).get("search") or []
        if hits:
            best_title = hits[0].get("title", "")
            if best_title:
                slug = urllib.parse.quote(best_title.replace(" ", "_"))
                d = _http_get_json(f"https://en.wikipedia.org/api/rest_v1/page/summary/{slug}", network)
                extract = str(d.get("extract") or "").strip()
                if extract:
                    if detector and detector.scan(extract).is_suspicious:
                        extract = "[External content flagged as suspicious and withheld.]"
                    return {"ok": True, "source": "Wikipedia", "title": best_title, "url": d.get("content_urls", {}).get("desktop", {}).get("page", ""), "text": f"{best_title}: {extract[:500]}"}
    except Exception:
        pass

    # 3. DuckDuckGo Instant Answer API
    try:
        tried.append("DuckDuckGo Instant Answer")
        ddg = _http_get_json(f"https://api.duckduckgo.com/?q={urllib.parse.quote(q)}&format=json&no_html=1&skip_disambig=1", network)
        abstract = str(ddg.get("AbstractText") or ddg.get("Answer") or "").strip()
        if abstract:
            if detector and detector.scan(abstract).is_suspicious:
                abstract = "[External content flagged as suspicious and withheld.]"
            return {"ok": True, "source": ddg.get("AbstractSource") or "DuckDuckGo", "title": ddg.get("Heading") or q, "url": ddg.get("AbstractURL") or "", "text": abstract[:520]}
    except Exception:
        pass

    return {"ok": False, "tried": tried, "text": ""}


def fetch_weather_summary(city: str, network: NetworkPolicy) -> dict[str, Any]:
    """Fetch live weather using Open-Meteo with automatic wttr.in fallback (zero API key)."""
    errors: list[str] = []
    try:
        geo_url = f"https://geocoding-api.open-meteo.com/v1/search?name={urllib.parse.quote(city)}&count=1&format=json"
        geo = _http_get_json(geo_url, network)
        results = geo.get("results") or []
        if results:
            place = results[0]
            w_url = (
                f"https://api.open-meteo.com/v1/forecast?latitude={place['latitude']}"
                f"&longitude={place['longitude']}&current=temperature_2m,relative_humidity_2m,wind_speed_10m"
            )
            w = _http_get_json(w_url, network).get("current", {})
            return {
                "ok": True,
                "source": "Open-Meteo",
                "city": place.get("name", city),
                "temperature_c": w.get("temperature_2m"),
                "humidity": w.get("relative_humidity_2m"),
                "wind_kmh": w.get("wind_speed_10m"),
                "text": (
                    f"Outside in {place.get('name', city)}, it is currently {w.get('temperature_2m')} degrees Celsius, "
                    f"with {w.get('relative_humidity_2m')} percent humidity and winds at {w.get('wind_speed_10m')} kilometers per hour."
                ),
            }
    except Exception as exc:
        errors.append(f"Open-Meteo: {exc}")

    # Automatic fallback: wttr.in
    try:
        wttr = _http_get_json(f"https://wttr.in/{urllib.parse.quote(city)}?format=j1", network)
        cur = (wttr.get("current_condition") or [{}])[0]
        desc = ((cur.get("weatherDesc") or [{}])[0]).get("value", "clear")
        return {
            "ok": True,
            "source": "wttr.in",
            "city": city,
            "temperature_c": cur.get("temp_C"),
            "humidity": cur.get("humidity"),
            "text": (
                f"In {city}, it is currently {cur.get('temp_C')} degrees Celsius ({desc}), "
                f"with {cur.get('humidity')} percent humidity (via fallback weather feed)."
            ),
        }
    except Exception as exc:
        errors.append(f"wttr.in: {exc}")

    return {"ok": False, "errors": errors, "text": f"I tried both Open-Meteo and wttr.in for {city}, but neither responded ({'; '.join(errors)})."}


def draft_helper(task_text: str) -> dict[str, str]:
    """Offline structured writer for emails, leave messages, checklists, and study/action plans."""
    lower = task_text.lower()
    if any(k in lower for k in ("leave", "sick", "fever", "absent")):
        draft = (
            "Subject: Leave Request for Tomorrow\n\n"
            "Hello,\nI am unwell and would like to request leave for tomorrow so I can recover. "
            "I will catch up on pending work once I return. Thank you for understanding.\n\nBest regards,"
        )
        return {"kind": "email_draft", "text": f"Here is a draft ready to send:\n{draft}"}
    if any(k in lower for k in ("email", "mail", "message", "letter")):
        topic = re.sub(r"(?i)^(?:write|draft|compose)\s+(?:an?\s+)?(?:email|mail|message|letter)\s*(?:about|for|to)?\s*", "", task_text).strip() or "your request"
        draft = (
            f"Subject: {topic.title()[:60]}\n\n"
            f"Hello,\nI am writing regarding {topic}. Please let me know the next steps or a good time to connect.\n\nBest regards,"
        )
        return {"kind": "email_draft", "text": f"Here is a clean starting draft:\n{draft}"}
    if any(k in lower for k in ("study plan", "workout", "schedule", "routine", "checklist", "todo", "to-do", "plan")):
        return {
            "kind": "plan_draft",
            "text": (
                f"Action plan for '{task_text}':\n"
                "1. Define the clear target outcome and deadline.\n"
                "2. Split work into three 25-minute focus blocks with 5-minute breaks.\n"
                "3. Complete the highest-impact step first and note progress in JARVIS Memory.\n"
                "4. Review results and adjust tomorrow's next step."
            ),
        }
    return {"kind": "note_draft", "text": f"Structured note prepared:\n- Goal: {task_text}\n- Next action: Break down into first doable step.\n- Status: Ready."}


def random_utility(kind: str) -> dict[str, str]:
    if "coin" in kind or "flip" in kind:
        return {"text": f"It landed on {random.choice(['Heads', 'Tails'])}."}
    if "dice" in kind or "die" in kind or "roll" in kind:
        return {"text": f"The die rolled a {random.randint(1, 6)}."}
    return {"text": f"Random pick: {random.randint(1, 100)}."}


def get_clock_summary() -> dict[str, str]:
    now = dt.datetime.now()
    return {
        "time": now.strftime("%I:%M %p"),
        "date": now.strftime("%A, %B %d, %Y"),
        "text": f"It is {now.strftime('%I:%M %p')} on {now.strftime('%A, %B %d, %Y')}.",
    }


class ToolRegistry:
    """Central registry of permission-gated tools callable by the AI orchestrator."""

    def __init__(self, permissions: PermissionManager, network: NetworkPolicy, audit: AuditLog) -> None:
        self.permissions = permissions
        self.network = network
        self.audit = audit
        self._handlers: dict[str, tuple[str, str, Callable[..., Any]]] = {}

    def register(self, name: str, app_scope: str, action_scope: str, fn: Callable[..., Any]) -> None:
        self._handlers[name] = (app_scope, action_scope, fn)

    def invoke(self, name: str, params: dict[str, Any], actor: str = "brain") -> Any:
        if name not in self._handlers:
            raise KeyError(f"Unknown tool: {name}")
        app_scope, action_scope, fn = self._handlers[name]
        self.permissions.require(app_scope, action_scope, actor=actor)
        self.audit.record("tool_invoked", actor=actor, details={"tool": name, "scope": f"{app_scope}.{action_scope}"})
        return fn(**params)

    def list_tools(self) -> list[dict[str, Any]]:
        return [
            {
                "name": name,
                "scope": f"{app}.{action}",
                "allowed": self.permissions.is_allowed(app, action),
            }
            for name, (app, action, _) in sorted(self._handlers.items())
        ]
