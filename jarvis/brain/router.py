"""Intelligent Intent & Tool Selection Router for J.A.R.V.I.S.

Automatically chooses the right strategy for every request so JARVIS:
- Answers simple/general questions directly via its AI model (NO unnecessary web browsing).
- Uses the calculation engine for math, equations, percentages, stats, units, and FX.
- Uses web search / trusted live feeds ONLY for current/real-time info.
- Uses multi-source cross-checking for deep research requests.
- Uses authorized encrypted memory for personal questions.
- Uses dedicated handlers for coding, translation, document analysis, and Android commands.
- Asks clarifying questions when a request is genuinely ambiguous.
"""

from __future__ import annotations

import re
from dataclasses import dataclass


@dataclass
class RouteDecision:
    intent: str  # direct_chat | calculation | current_info | research | personal_memory | code_assistant | translation | document_analysis | android_command | clarification
    detail_level: str = "concise"  # concise | detailed
    needs_web: bool = False
    reason: str = ""


_DETAILED_CUES = re.compile(
    r"\b(in detail|thoroughly|deep dive|step by step|step-by-step|explain fully|comprehensive|detailed|elaborate|full guide|break down|how does .+ work)\b",
    re.I,
)
_RESEARCH_CUES = re.compile(
    r"\b(research|cross[- ]?check|verify|multiple sources|compare sources|papers? on|academic|citations?|deep dive|evidence for|fact[- ]?check)\b",
    re.I,
)
_CURRENT_CUES = re.compile(
    r"\b(latest|today|right now|current(?:ly)?|live|breaking|news|headlines?|score|stock price|crypto price|weather|temperature|forecast|exchange rate|who won|this week|this month|yesterday|2026|2027)\b",
    re.I,
)
_MEMORY_CUES = re.compile(
    r"\b(my notes?|my memory|my reminders?|my project|what did i (?:say|tell|ask|save)|do you remember|remember (?:that|this|:)|save (?:this|that)|recall|from memory|call me|address me as|my preference)\b",
    re.I,
)
_CODE_CUES = re.compile(
    r"(```|\b(?:write|create|generate|debug|fix|explain|review|refactor)\s+(?:a\s+|the\s+|this\s+|my\s+)?(?:python|javascript|js|typescript|html|css|java|kotlin|c\+\+|sql|bash|code|script|function|class|regex|program|bug|error)\b|\btraceback\b|\bsyntaxerror\b|\btypeerror\b|\bexception\b|\bdef\s+\w+\(|\bfunction\s+\w+\()",
    re.I,
)
_TRANSLATE_CUES = re.compile(
    r"^(?:translate|how do you say|what is .+ in\s+(?:hindi|spanish|french|german|arabic|tamil|telugu|bengali|japanese|korean|chinese|russian|portuguese|italian|urdu|marathi))\b|\btranslate\b.+\b(?:to|into|in)\s+[a-zA-Z]+",
    re.I,
)
_DOC_CUES = re.compile(
    r"\b(analy[sz]e|summari[sz]e|extract|review|key points?|takeaways?|bullet points?)\s+(?:this|the|my|above|following)?\s*(?:text|document|doc|article|note|email|paragraph|message|report|contract|file)\b",
    re.I,
)
_ANDROID_CUES = re.compile(
    r"^(?:call|dial|sms|text|whatsapp|open app|open settings|navigate to|directions to|set (?:an? )?(?:alarm|timer)|turn on|turn off|battery|device status)\b",
    re.I,
)
_MATH_CUES = re.compile(
    r"(?:^(?:calculate|calc|compute|solve|evaluate|convert)\b|\b\d+(?:\.\d+)?\s*%\s*(?:of|off)\s*\d+|\b(?:average|mean|sum|total|median)\s+of\s+[\d.,\s]+|\b-?\d+(?:\.\d+)?\s*(?:[a-zA-Z]{1,10})\s+(?:to|in|into)\s+[a-zA-Z]{1,10}\b|\b\d*\s*x\s*(?:\^2|\*\*2|²)?\s*[+\-]\s*\d+\s*=\s*-?\d+|^[\d+\-*/×÷^().%\s=xX]+$|\b(?:emi|simple interest|compound interest|bmi)\b)",
    re.I,
)
_VAGUE_PATTERNS = re.compile(
    r"^(?:it|this|that|do it|fix it|help|explain|translate|calculate|research|search|tell me|open|write|debug|check)[\s?.!]*$",
    re.I,
)


def classify_intent(text: str, has_context: bool = False) -> RouteDecision:
    """Classify a user prompt into the optimal tool/reasoning strategy."""
    clean = (text or "").strip()
    if not clean:
        return RouteDecision("clarification", reason="Empty prompt.")

    detail = "detailed" if (_DETAILED_CUES.search(clean) or len(clean) > 280) else "concise"

    # Follow-up clarification check when nothing prior exists
    if _VAGUE_PATTERNS.match(clean) and not has_context:
        return RouteDecision("clarification", detail_level=detail, reason="Request lacks a subject and has no prior context.")

    # Explicit Android / companion device commands
    if _ANDROID_CUES.search(clean):
        needs_web = bool(re.search(r"\b(weather|directions|navigate|map)\b", clean, re.I))
        return RouteDecision("android_command", detail_level=detail, needs_web=needs_web, reason="Companion device command.")

    # Document analysis (explicit cue OR pasted multi-sentence/multi-line block)
    if _DOC_CUES.search(clean) or (len(clean) >= 320 and ("\n" in clean or clean.count(".") >= 3) and not _CODE_CUES.search(clean)):
        return RouteDecision("document_analysis", detail_level="detailed", reason="Long text or explicit document analysis request.")

    # Translation
    if _TRANSLATE_CUES.search(clean):
        return RouteDecision("translation", detail_level=detail, reason="Language translation request.")

    # Coding / debugging
    if _CODE_CUES.search(clean):
        return RouteDecision("code_assistant", detail_level="detailed", reason="Code generation, explanation, or debugging request.")

    # Multi-source cross-checked research
    if _RESEARCH_CUES.search(clean):
        return RouteDecision("research", detail_level="detailed", needs_web=True, reason="Multi-source research and cross-checking requested.")

    # Authorized personal memory
    if _MEMORY_CUES.search(clean):
        return RouteDecision("personal_memory", detail_level=detail, reason="Personal memory lookup or storage.")

    # Mathematical / conversion / finance calculation engine
    if _MATH_CUES.search(clean) and not re.search(r"\b(who|why|history|meaning|define)\b", clean, re.I):
        needs_fx = bool(re.search(r"\b(usd|inr|eur|gbp|aed|jpy|aud|cad|sgd|cny|sar)\b", clean, re.I))
        return RouteDecision("calculation", detail_level=detail, needs_web=needs_fx, reason="Mathematical or conversion task.")

    # Current / live real-time info
    if _CURRENT_CUES.search(clean):
        return RouteDecision("current_info", detail_level=detail, needs_web=True, reason="Time-sensitive or live data query.")

    # Default: simple or general knowledge -> answer directly via AI model without unnecessary browsing!
    return RouteDecision("direct_chat", detail_level=detail, needs_web=False, reason="General reasoning answered directly without web browsing.")
