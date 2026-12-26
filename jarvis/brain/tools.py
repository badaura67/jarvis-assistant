"""Safe Tool Registry for the Central AI Brain (AST math, clock, weather, news, memory, apps)."""

from __future__ import annotations

import ast
import datetime as dt
import json
import operator
import urllib.parse
import urllib.request
from typing import Any, Callable

from jarvis.security import AuditLog, NetworkPolicy, PermissionManager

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


def fetch_weather_summary(city: str, network: NetworkPolicy) -> dict[str, Any]:
    """Fetch live weather using Open-Meteo (free, no API key required)."""
    geo_url = f"https://geocoding-api.open-meteo.com/v1/search?name={urllib.parse.quote(city)}&count=1&format=json"
    network.validate_url(geo_url)
    with urllib.request.urlopen(geo_url, timeout=8) as resp:
        geo = json.loads(resp.read().decode("utf-8"))
    results = geo.get("results") or []
    if not results:
        return {"ok": False, "text": f"I could not locate {city}."}
    place = results[0]
    w_url = (
        f"https://api.open-meteo.com/v1/forecast?latitude={place['latitude']}"
        f"&longitude={place['longitude']}&current=temperature_2m,relative_humidity_2m,wind_speed_10m"
    )
    network.validate_url(w_url)
    with urllib.request.urlopen(w_url, timeout=8) as resp:
        w = json.loads(resp.read().decode("utf-8")).get("current", {})
    return {
        "ok": True,
        "city": place.get("name", city),
        "temperature_c": w.get("temperature_2m"),
        "humidity": w.get("relative_humidity_2m"),
        "wind_kmh": w.get("wind_speed_10m"),
        "text": (
            f"Outside in {place.get('name', city)}, it is currently {w.get('temperature_2m')} degrees Celsius, "
            f"with {w.get('relative_humidity_2m')} percent humidity and winds at {w.get('wind_speed_10m')} kilometers per hour."
        ),
    }


def get_clock_summary() -> dict[str, str]:
    now = dt.datetime.now()
    return {
        "time": now.strftime("%I:%M %p"),
        "date": now.strftime("%A, %B %d, %Y"),
        "text": f"It is {now.strftime('%I:%M %p')} on {now.strftime('%A, %B %d, %Y')}.",
    }
