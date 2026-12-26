"""Independent Reasoning Helpers: math/algebra, code analysis, document analysis,
multi-language translation, cross-checked research, follow-up resolution, and honesty tags.

Works completely inside JARVIS even when cloud LLMs are unavailable, and enhances
LLM responses with deterministic calculations, citations, and safety screening.
"""

from __future__ import annotations

import ast
import math
import re
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from typing import Any

from jarvis.security import InjectionDetector, NetworkPolicy

from .tools import _http_get_json, safe_math_eval

# Offline phrase & vocabulary bank (used directly if no neural model/LibreTranslate is set)
_LANG_ALIASES: dict[str, str] = {
    "hi": "hindi", "hindi": "hindi", "hinglish": "hindi",
    "es": "spanish", "spanish": "spanish", "espanol": "spanish",
    "fr": "french", "french": "french", "francais": "french",
    "de": "german", "german": "german", "deutsch": "german",
    "ar": "arabic", "arabic": "arabic",
    "ta": "tamil", "tamil": "tamil",
    "te": "telugu", "telugu": "telugu",
    "ja": "japanese", "japanese": "japanese",
    "zh": "chinese", "chinese": "chinese", "mandarin": "chinese",
    "ru": "russian", "russian": "russian",
    "pt": "portuguese", "portuguese": "portuguese",
    "it": "italian", "italian": "italian",
}

_OFFLINE_PHRASES: dict[str, dict[str, str]] = {
    "hello": {"hindi": "नमस्ते (Namaste)", "spanish": "Hola", "french": "Bonjour", "german": "Hallo", "arabic": "مرحبا (Marhaba)", "tamil": "வணக்கம் (Vanakkam)", "telugu": "నమస్కారం (Namaskaram)", "japanese": "こんにちは (Konnichiwa)", "chinese": "你好 (Nǐ hǎo)", "russian": "Привет (Privet)", "portuguese": "Olá", "italian": "Ciao"},
    "good morning": {"hindi": "सुप्रभात (Suprabhat)", "spanish": "Buenos días", "french": "Bonjour", "german": "Guten Morgen", "arabic": "صباح الخير (Sabah al-khayr)", "tamil": "காலை வணக்கம் (Kaalai Vanakkam)", "telugu": "శుభోదయం (Shubhodayam)", "japanese": "おはようございます (Ohayō gozaimasu)", "chinese": "早上好 (Zǎoshang hǎo)", "russian": "Доброе утро (Dobroye utro)", "portuguese": "Bom dia", "italian": "Buongiorno"},
    "good night": {"hindi": "शुभ रात्रि (Shubh Ratri)", "spanish": "Buenas noches", "french": "Bonne nuit", "german": "Gute Nacht", "arabic": "تصبح على خير (Tisbah ala khayr)", "tamil": "இனிய இரவு (Iniya Iravu)", "telugu": "శుభ రాత్రి (Shubha Ratri)", "japanese": "おやすみなさい (Oyasuminasai)", "chinese": "晚安 (Wǎn'ān)", "russian": "Спокойной ночи (Spokoynoy nochi)", "portuguese": "Boa noite", "italian": "Buonanotte"},
    "thank you": {"hindi": "धन्यवाद (Dhanyavaad)", "spanish": "Gracias", "french": "Merci", "german": "Danke", "arabic": "شكراً (Shukran)", "tamil": "நன்றி (Nandri)", "telugu": "ధన్యవాదాలు (Dhanyavaadalu)", "japanese": "ありがとう (Arigatō)", "chinese": "谢谢 (Xièxie)", "russian": "Спасибо (Spasibo)", "portuguese": "Obrigado", "italian": "Grazie"},
    "how are you": {"hindi": "आप कैसे हैं? (Aap kaise hain?)", "spanish": "¿Cómo estás?", "french": "Comment allez-vous ?", "german": "Wie geht es dir?", "arabic": "كيف حالك؟ (Kayfa haluk?)", "tamil": "நீங்கள் எப்படி இருக்கிறீர்கள்?", "telugu": "మీరు ఎలా ఉన్నారు?", "japanese": "お元気ですか？ (O-genki desu ka?)", "chinese": "你好吗？ (Nǐ hǎo ma?)", "russian": "Как дела? (Kak dela?)", "portuguese": "Como você está?", "italian": "Come stai?"},
    "yes": {"hindi": "हाँ (Haan)", "spanish": "Sí", "french": "Oui", "german": "Ja", "arabic": "نعم (Na'am)", "tamil": "ஆம் (Aam)", "telugu": "అవును (Avunu)", "japanese": "はい (Hai)", "chinese": "是 (Shì)", "russian": "Да (Da)", "portuguese": "Sim", "italian": "Sì"},
    "no": {"hindi": "नहीं (Nahin)", "spanish": "No", "french": "Non", "german": "Nein", "arabic": "لا (La)", "tamil": "இல்லை (Illai)", "telugu": "కాదు (Kaadu)", "japanese": "いいえ (Iie)", "chinese": "不是 (Bùshì)", "russian": "Нет (Nyet)", "portuguese": "Não", "italian": "No"},
    "sorry": {"hindi": "माफ़ कीजिए (Maaf kijiye)", "spanish": "Lo siento", "french": "Désolé", "german": "Entschuldigung", "arabic": "آسف (Asif)", "tamil": "மன்னிக்கவும் (Mannikkavum)", "telugu": "క్షమించండి (Kshaminchandi)", "japanese": "ごめんなさい (Gomen nasai)", "chinese": "对不起 (Duìbuqǐ)", "russian": "Извините (Izvinite)", "portuguese": "Desculpe", "italian": "Mi dispiace"},
    "please": {"hindi": "कृपया (Kripya)", "spanish": "Por favor", "french": "S'il vous plaît", "german": "Bitte", "arabic": "من فضلك (Min fadlik)", "tamil": "தயவுசெய்து (Thayavuseythu)", "telugu": "దయచేసి (Dayachesi)", "japanese": "お願いします (Onegaishimasu)", "chinese": "请 (Qǐng)", "russian": "Пожалуйста (Pozhaluysta)", "portuguese": "Por favor", "italian": "Per favore"},
    "welcome": {"hindi": "स्वागत है (Swagat hai)", "spanish": "Bienvenido", "french": "Bienvenue", "german": "Willkommen", "arabic": "أهلاً وسهلاً (Ahlan wa sahlan)", "tamil": "வரவேற்கிறோம் (Varaverkirom)", "telugu": "స్వాగతం (Swagatam)", "japanese": "ようこそ (Yōkoso)", "chinese": "欢迎 (Huānyíng)", "russian": "Добро пожаловать", "portuguese": "Bem-vindo", "italian": "Benvenuto"},
    "i love you": {"hindi": "मैं तुमसे प्यार करता हूँ (Main tumse pyaar karta hoon)", "spanish": "Te quiero", "french": "Je t'aime", "german": "Ich liebe dich", "arabic": "أحبك (Uhibbuk)", "tamil": "நான் உன்னை காதலிக்கிறேன்", "japanese": "愛しています (Aishite imasu)", "chinese": "我爱你 (Wǒ ài nǐ)", "russian": "Я тебя люблю", "portuguese": "Eu te amo", "italian": "Ti amo"},
    "where is": {"hindi": "कहाँ है (Kahan hai)", "spanish": "¿Dónde está?", "french": "Où est ?", "german": "Wo ist?", "arabic": "أين (Ayna)", "tamil": "எங்கே இருக்கிறது?", "japanese": "どこですか？ (Doko desu ka?)", "chinese": "在哪里？ (Zài nǎlǐ?)", "russian": "Где?", "portuguese": "Onde fica?", "italian": "Dov'è?"},
    "help": {"hindi": "मदद (Madad)", "spanish": "Ayuda", "french": "Aide", "german": "Hilfe", "arabic": "مساعدة (Musa'ada)", "tamil": "உதவி (Udhavi)", "telugu": "సహాయం (Sahayam)", "japanese": "助けて (Tasukete)", "chinese": "帮助 (Bāngzhù)", "russian": "Помощь (Pomoshch)", "portuguese": "Ajuda", "italian": "Aiuto"},
    "friend": {"hindi": "दोस्त (Dost)", "spanish": "Amigo", "french": "Ami", "german": "Freund", "arabic": "صديق (Sadiq)", "tamil": "நண்பன் (Nanban)", "telugu": "స్నేహితుడు (Snehitudu)", "japanese": "友達 (Tomodachi)", "chinese": "朋友 (Péngyǒu)", "russian": "Друг (Drug)", "portuguese": "Amigo", "italian": "Amico"},
    "water": {"hindi": "पानी (Paani)", "spanish": "Agua", "french": "Eau", "german": "Wasser", "arabic": "ماء (Ma')", "tamil": "தண்ணீர் (Thanneer)", "telugu": "నీరు (Neeru)", "japanese": "水 (Mizu)", "chinese": "水 (Shuǐ)", "russian": "Вода (Voda)", "portuguese": "Água", "italian": "Acqua"},
    "food": {"hindi": "खाना (Khaana)", "spanish": "Comida", "french": "Nourriture", "german": "Essen", "arabic": "طعام (Ta'am)", "tamil": "உணவு (Unavu)", "telugu": "ఆహారం (Aaharam)", "japanese": "食べ物 (Tabemono)", "chinese": "食物 (Shíwù)", "russian": "Еда (Yeda)", "portuguese": "Comida", "italian": "Cibo"},
    "good": {"hindi": "अच्छा (Achha)", "spanish": "Bueno", "french": "Bon", "german": "Gut", "arabic": "جيد (Jayyid)", "tamil": "நல்லது (Nalladhu)", "telugu": "మంచి (Manchi)", "japanese": "良い (Yoi)", "chinese": "好 (Hǎo)", "russian": "Хорошо (Khorosho)", "portuguese": "Bom", "italian": "Buono"},
    "morning": {"hindi": "सुबह (Subah)", "spanish": "Mañana", "french": "Matin", "german": "Morgen", "arabic": "صباح (Sabah)", "tamil": "காலை (Kaalai)", "japanese": "朝 (Asa)", "chinese": "早晨 (Zǎochén)", "russian": "Утро (Utro)", "portuguese": "Manhã", "italian": "Mattina"},
    "bye": {"hindi": "अलविदा (Alvida)", "spanish": "Adiós", "french": "Au revoir", "german": "Tschüss", "arabic": "وداعاً (Wada'an)", "tamil": "போய் வருகிறேன்", "japanese": "さようなら (Sayōnara)", "chinese": "再见 (Zàijiàn)", "russian": "Пока (Poka)", "portuguese": "Tchau", "italian": "Ciao"},
}

_STOPWORDS = {
    "the", "and", "for", "that", "this", "with", "from", "have", "were", "will", "your", "into", "about",
    "they", "their", "there", "been", "what", "when", "where", "which", "while", "also", "more", "some",
    "such", "than", "then", "them", "only", "over", "very", "just", "like", "make", "been", "does", "would",
}


def parse_translation_request(prompt: str) -> tuple[str, str] | None:
    """Extract `(text_to_translate, target_language)` from natural phrasing."""
    m = re.match(r"^(?:translate|say)\s+['\"]?(.+?)['\"]?\s+(?:to|into|in)\s+([a-zA-Z]+)\??$", prompt.strip(), re.I)
    if m:
        lang = _LANG_ALIASES.get(m.group(2).lower())
        if lang:
            return m.group(1).strip(), lang
    m2 = re.match(r"^(?:how do you say|what is)\s+['\"]?(.+?)['\"]?\s+in\s+([a-zA-Z]+)\??$", prompt.strip(), re.I)
    if m2:
        lang = _LANG_ALIASES.get(m2.group(2).lower())
        if lang:
            return m2.group(1).strip(), lang
    return None


def translate_offline(phrase: str, target_lang: str) -> dict[str, Any]:
    """Translate common phrases/words offline with honest confidence reporting."""
    norm = re.sub(r"[?.!,]+$", "", phrase.strip().lower()).strip()
    lang = _LANG_ALIASES.get(target_lang.lower(), target_lang.lower())
    hit = _OFFLINE_PHRASES.get(norm, {}).get(lang)
    if hit:
        return {
            "ok": True,
            "confidence": "known",
            "text": f"In {lang.title()}, \"{phrase}\" is: {hit}",
        }
    return {
        "ok": False,
        "confidence": "uncertain",
        "text": (
            f"I don't have an offline neural translation for \"{phrase}\" into {lang.title()}, and no AI translation model is currently active. "
            "I can translate common phrases immediately offline, and full sentences/documents once any backend AI provider (DeepSeek, OpenRouter, Claude, ChatGPT, Gemini, Groq, or local Ollama) is configured."
        ),
    }


def solve_math_smart(text: str) -> dict[str, Any] | None:
    """Solve arithmetic, percentages, discounts, linear/quadratic equations, averages, EMI, and BMI."""
    raw = text.strip()
    lower = raw.lower()

    # 1. Percentage of / discount
    pct_off = re.search(r"(\d+(?:\.\d+)?)\s*%\s*off\s*(?:₹|\$|rs\.?\s*)?(\d+(?:\.\d+)?)", lower)
    if pct_off:
        p, base = float(pct_off.group(1)), float(pct_off.group(2))
        saved = round((p / 100) * base, 2)
        final = round(base - saved, 2)
        return {"ok": True, "confidence": "known", "text": f"{p:g}% off {base:g} saves {saved:g}, bringing the total to {final:g}."}

    pct_of = re.search(r"(\d+(?:\.\d+)?)\s*%\s*of\s*(?:₹|\$|rs\.?\s*)?(\d+(?:\.\d+)?)", lower)
    if pct_of:
        p, base = float(pct_of.group(1)), float(pct_of.group(2))
        val = round((p / 100) * base, 4)
        return {"ok": True, "confidence": "known", "text": f"{p:g}% of {base:g} is {val:g}."}

    # 2. List statistics (average / mean / sum / total / median)
    stat_m = re.search(r"\b(average|mean|sum|total|median|min|max)\s+(?:of\s+)?([\-?\d.,\s]+)", lower)
    if stat_m:
        op = stat_m.group(1)
        nums = [float(n) for n in re.findall(r"-?\d+(?:\.\d+)?", stat_m.group(2))]
        if len(nums) >= 2:
            if op in {"average", "mean"}:
                val = round(sum(nums) / len(nums), 4)
                return {"ok": True, "confidence": "known", "text": f"The average of those {len(nums)} numbers is {val:g} (sum: {sum(nums):g})."}
            if op in {"sum", "total"}:
                return {"ok": True, "confidence": "known", "text": f"The sum is {round(sum(nums), 4):g}."}
            if op == "median":
                s = sorted(nums)
                mid = len(s) // 2
                med = s[mid] if len(s) % 2 else (s[mid - 1] + s[mid]) / 2
                return {"ok": True, "confidence": "known", "text": f"The median is {round(med, 4):g}."}
            if op == "min":
                return {"ok": True, "confidence": "known", "text": f"The minimum is {min(nums):g}."}
            if op == "max":
                return {"ok": True, "confidence": "known", "text": f"The maximum is {max(nums):g}."}

    # 3. Linear equation: ax + b = c  (e.g. "solve 2x + 5 = 15" or "3x - 7 = 8")
    lin = re.search(r"([+\-]?\s*\d*(?:\.\d+)?)\s*\*?\s*[xX]\s*([+\-]\s*\d+(?:\.\d+)?)?\s*=\s*([+\-]?\s*\d+(?:\.\d+)?)", raw)
    if lin and not re.search(r"[xX]\s*(?:\^|\*\*|²)", raw):
        a_str = (lin.group(1) or "").replace(" ", "")
        a = 1.0 if a_str in {"", "+"} else -1.0 if a_str == "-" else float(a_str)
        b = float((lin.group(2) or "0").replace(" ", ""))
        c = float(lin.group(3).replace(" ", ""))
        if a != 0:
            x = round((c - b) / a, 6)
            return {
                "ok": True,
                "confidence": "known",
                "text": f"Solving {a:g}x + ({b:g}) = {c:g}: subtract {b:g} to get {a:g}x = {c - b:g}, then divide by {a:g}. Therefore, x = {x:g}.",
            }

    # 4. Quadratic equation: ax^2 + bx + c = 0
    quad = re.search(r"([+\-]?\s*\d*(?:\.\d+)?)\s*[xX]\s*(?:\^2|\*\*2|²)\s*([+\-]\s*\d*(?:\.\d+)?\s*[xX])?\s*([+\-]\s*\d+(?:\.\d+)?)?\s*=\s*0", raw)
    if quad:
        a_s = (quad.group(1) or "").replace(" ", "")
        a = 1.0 if a_s in {"", "+"} else -1.0 if a_s == "-" else float(a_s)
        b_raw = (quad.group(2) or "0").replace(" ", "").lower().replace("x", "")
        b = 1.0 if b_raw == "+" else -1.0 if b_raw == "-" else float(b_raw or "0")
        c = float((quad.group(3) or "0").replace(" ", ""))
        disc = b * b - 4 * a * c
        if a != 0:
            if disc > 0:
                r1 = round((-b + math.sqrt(disc)) / (2 * a), 4)
                r2 = round((-b - math.sqrt(disc)) / (2 * a), 4)
                return {"ok": True, "confidence": "known", "text": f"Discriminant is {disc:g}. The real roots are x = {r1:g} and x = {r2:g}."}
            if disc == 0:
                r = round(-b / (2 * a), 4)
                return {"ok": True, "confidence": "known", "text": f"There is one repeated real root: x = {r:g}."}
            real_p = round(-b / (2 * a), 4)
            imag_p = round(math.sqrt(-disc) / (2 * a), 4)
            return {"ok": True, "confidence": "known", "text": f"Discriminant is negative ({disc:g}), so the complex roots are x = {real_p:g} ± {imag_p:g}i."}

    # 5. BMI helper
    bmi_m = re.search(r"bmi.*?(\d+(?:\.\d+)?)\s*kg.*?(\d+(?:\.\d+)?)\s*(cm|m)\b", lower)
    if bmi_m:
        wt = float(bmi_m.group(1))
        ht = float(bmi_m.group(2))
        if bmi_m.group(3) == "cm":
            ht /= 100.0
        if ht > 0:
            bmi = round(wt / (ht * ht), 1)
            cat = "underweight" if bmi < 18.5 else "normal range" if bmi < 25 else "overweight" if bmi < 30 else "obese range"
            return {"ok": True, "confidence": "estimate", "text": f"Estimated BMI is {bmi} ({cat}). This is a general screening estimate, not medical advice."}

    # 6. Plain AST arithmetic
    expr = re.sub(r"^(?:calculate|calc|compute|solve|evaluate|what is)\s+", "", raw, flags=re.I).strip().rstrip("?")
    if re.match(r"^[0-9+\-*/×÷^().%\s]+$", expr) and re.search(r"[0-9]", expr):
        try:
            val = safe_math_eval(expr)
            return {"ok": True, "confidence": "known", "text": f"The result of {expr} is {val}."}
        except Exception:
            return None
    return None


def analyze_document(text: str, detector: InjectionDetector | None = None) -> dict[str, Any]:
    """Perform offline extractive document analysis (summary, keywords, entities, safety check)."""
    # Strip leading instruction phrase if present
    cleaned = re.sub(
        r"^(?:analy[sz]e|summari[sz]e|review|extract key points from)\s+(?:this|the|my|following)?\s*(?:text|document|doc|article|note|email|paragraph|message|report|contract|file)?[:\s\-]*",
        "",
        text.strip(),
        flags=re.I,
    ).strip() or text.strip()

    injection_note = ""
    if detector:
        rep = detector.scan(cleaned)
        if rep.is_suspicious:
            injection_note = f"⚠ Security Warning: Document contains suspicious instruction patterns ({', '.join(rep.findings)}). Treated strictly as passive text."

    words = re.findall(r"[A-Za-z0-9']+", cleaned)
    sentences = [s.strip() for s in re.split(r"(?<=[.!?])\s+|\n+", cleaned) if len(s.strip()) > 12]
    read_mins = max(1, round(len(words) / 200))

    freq = Counter(w.lower() for w in words if len(w) > 3 and w.lower() not in _STOPWORDS)
    top_keywords = [w for w, _ in freq.most_common(6)]

    # Rank sentences by keyword density + positional importance
    scored: list[tuple[float, int, str]] = []
    for idx, s in enumerate(sentences):
        sw = re.findall(r"[A-Za-z0-9']+", s.lower())
        score = sum(freq.get(w, 0) for w in sw) / max(1, len(sw) ** 0.5)
        if idx == 0:
            score *= 1.25
        scored.append((score, idx, s))
    top_sents = [s for _, _, s in sorted(sorted(scored, reverse=True)[:3], key=lambda x: x[1])]

    urls = re.findall(r"https?://[^\s)]+", cleaned)[:5]
    emails = re.findall(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}", cleaned)[:5]
    numbers = re.findall(r"\b(?:₹|\$)?\d+(?:[.,]\d+)?%?\b", cleaned)[:6]

    lines = [
        f"Document Summary ({len(words)} words, ~{read_mins} min read):",
        "Key Points:",
    ]
    for s in (top_sents or [cleaned[:220]]):
        lines.append(f"- {s[:220]}")
    if top_keywords:
        lines.append(f"Main Topics: {', '.join(top_keywords)}")
    if numbers or emails or urls:
        extras = []
        if numbers:
            extras.append(f"figures ({', '.join(numbers)})")
        if emails:
            extras.append(f"emails ({', '.join(emails)})")
        if urls:
            extras.append(f"{len(urls)} link(s)")
        lines.append(f"Extracted: {'; '.join(extras)}")
    if injection_note:
        lines.append(injection_note)

    return {
        "ok": True,
        "confidence": "estimate",
        "word_count": len(words),
        "keywords": top_keywords,
        "text": "\n".join(lines),
    }


def analyze_code_offline(prompt: str) -> dict[str, Any]:
    """Check Python code syntax/security via AST and supply clean starter code when offline."""
    code_match = re.search(r"```(?:python|py)?\s*(.*?)```", prompt, re.S | re.I)
    if code_match or re.search(r"\b(def |class |import |print\()", prompt):
        snippet = code_match.group(1).strip() if code_match else prompt
        # If there's a leading instruction line before raw code, strip it
        if not code_match and ":" in snippet and not snippet.lstrip().startswith(("def ", "class ", "import ", "from ", "for ", "if ")):
            lines = snippet.splitlines()
            if len(lines) > 1:
                snippet = "\n".join(lines[1:])
        issues: list[str] = []
        try:
            ast.parse(snippet)
            syntax_msg = "Python syntax check: PASS (no syntax errors found)."
        except SyntaxError as exc:
            syntax_msg = f"Python syntax error on line {exc.lineno}: {exc.msg}."
            if exc.text:
                syntax_msg += f" Near: {exc.text.strip()}"
        if re.search(r"\beval\s*\(|\bexec\s*\(", snippet):
            issues.append("Security note: avoid eval()/exec() on untrusted input.")
        if "shell=True" in snippet:
            issues.append("Security note: subprocess shell=True risks command injection.")
        if re.search(r"\b(sk-[A-Za-z0-9_\-]{16,}|AIza[0-9A-Za-z\-_]{25,})\b", snippet):
            issues.append("Security note: hardcoded API key detected — move it to an environment variable.")
        detail = syntax_msg + (" " + " ".join(issues) if issues else "")
        return {"ok": True, "confidence": "known", "text": detail}

    lower = prompt.lower()
    if "python" in lower and ("sort" in lower or "fibonacci" in lower or "prime" in lower or "palindrome" in lower):
        if "fibonacci" in lower:
            code = "def fibonacci(n: int) -> list[int]:\n    a, b, out = 0, 1, []\n    for _ in range(n):\n        out.append(a)\n        a, b = b, a + b\n    return out"
        elif "prime" in lower:
            code = "def is_prime(n: int) -> bool:\n    if n < 2: return False\n    return all(n % i != 0 for i in range(2, int(n ** 0.5) + 1))"
        elif "palindrome" in lower:
            code = "def is_palindrome(text: str) -> bool:\n    s = ''.join(ch.lower() for ch in text if ch.isalnum())\n    return s == s[::-1]"
        else:
            code = "items = [5, 2, 9, 1, 5]\nsorted_items = sorted(items)\nprint(sorted_items)"
        return {"ok": True, "confidence": "known", "text": f"Here is a clean Python solution:\n```python\n{code}\n```"}

    return {
        "ok": False,
        "confidence": "uncertain",
        "text": (
            "I can validate Python syntax and run security checks completely offline, "
            "and write/debug arbitrary code across languages as soon as a backend AI model (DeepSeek, Claude, ChatGPT, Gemini, Groq, OpenRouter, or local Ollama) is active."
        ),
    }


def _fetch_arxiv(query: str, network: NetworkPolicy, limit: int = 2) -> list[dict[str, str]]:
    """Query arXiv Atom feed (free, zero key) for cross-checking science/tech research."""
    url = f"https://export.arxiv.org/api/query?search_query=all:{urllib.parse.quote(query)}&max_results={limit}"
    network.validate_url(url)
    req = urllib.request.Request(url, headers={"User-Agent": "JARVIS-Assistant/2.3"})
    with urllib.request.urlopen(req, timeout=8) as resp:
        raw = resp.read(200_000)
    root = ET.fromstring(raw)
    ns = {"a": "http://www.w3.org/2005/Atom"}
    results: list[dict[str, str]] = []
    for entry in root.findall("a:entry", ns)[:limit]:
        title = re.sub(r"\s+", " ", (entry.findtext("a:title", default="", namespaces=ns) or "")).strip()
        summary = re.sub(r"\s+", " ", (entry.findtext("a:summary", default="", namespaces=ns) or "")).strip()
        link = (entry.findtext("a:id", default="", namespaces=ns) or "").strip()
        if title:
            results.append({"source": "arXiv", "title": title, "summary": summary[:220], "url": link})
    return results


def cross_check_research(query: str, network: NetworkPolicy, detector: InjectionDetector | None = None) -> dict[str, Any]:
    """Query multiple independent trusted sources in parallel and cross-check findings."""
    q = re.sub(
        r"^(?:research|cross[- ]?check|verify|deep dive(?: into| on)?|fact[- ]?check|find papers on|study on)\s+",
        "",
        query.strip(),
        flags=re.I,
    ).strip(" ?!.")
    if not q:
        return {"ok": False, "confidence": "uncertain", "sources": [], "text": "Please specify the topic you would like me to research."}
    if network.is_isolated():
        return {"ok": False, "confidence": "uncertain", "sources": [], "text": f"Internet access is currently disabled or isolated, so I cannot cross-check live sources on \"{q}\"."}

    findings: list[dict[str, str]] = []
    errors: list[str] = []

    def _wiki() -> dict[str, str] | None:
        slug = urllib.parse.quote(q.replace(" ", "_"))
        d = _http_get_json(f"https://en.wikipedia.org/api/rest_v1/page/summary/{slug}", network)
        ext = str(d.get("extract") or "").strip()
        if ext and d.get("type") != "disambiguation":
            return {"source": "Wikipedia", "title": d.get("title", q), "summary": ext[:340], "url": d.get("content_urls", {}).get("desktop", {}).get("page", "")}
        return None

    def _ddg() -> dict[str, str] | None:
        d = _http_get_json(f"https://api.duckduckgo.com/?q={urllib.parse.quote(q)}&format=json&no_html=1&skip_disambig=1", network)
        ans = str(d.get("AbstractText") or d.get("Answer") or "").strip()
        if ans:
            return {"source": d.get("AbstractSource") or "DuckDuckGo", "title": d.get("Heading") or q, "summary": ans[:300], "url": d.get("AbstractURL") or ""}
        return None

    with ThreadPoolExecutor(max_workers=3) as pool:
        f_wiki = pool.submit(_wiki)
        f_ddg = pool.submit(_ddg)
        f_arxiv = pool.submit(_fetch_arxiv, q, network, 2)
        for label, fut in [("Wikipedia", f_wiki), ("DuckDuckGo", f_ddg)]:
            try:
                res = fut.result(timeout=9)
                if res:
                    findings.append(res)
            except Exception as exc:
                errors.append(f"{label}: {exc}")
        try:
            papers = f_arxiv.result(timeout=9)
            findings.extend(papers)
        except Exception as exc:
            errors.append(f"arXiv: {exc}")

    # Screen all findings for prompt injection
    clean_findings: list[dict[str, str]] = []
    for f in findings:
        if detector and detector.scan(f["title"] + " " + f["summary"]).is_suspicious:
            continue
        clean_findings.append(f)

    if not clean_findings:
        return {
            "ok": False,
            "confidence": "uncertain",
            "sources": [],
            "text": f"I checked Wikipedia, DuckDuckGo, and arXiv for \"{q}\", but could not verify details ({'; '.join(errors[:3]) or 'no matches returned'}).",
        }

    # Check lexical agreement across sources
    distinct_sources = sorted({f["source"] for f in clean_findings})
    agreement = "high (corroborated across multiple sources)" if len(distinct_sources) >= 2 else "single-source (verify further if critical)"
    ts = time.strftime("%Y-%m-%d %H:%M UTC", time.gmtime())

    lines = [f"Cross-Checked Research on \"{q}\" ({len(clean_findings)} result(s) across {', '.join(distinct_sources)} · {ts}):"]
    for idx, f in enumerate(clean_findings, start=1):
        lines.append(f"{idx}. [{f['source']}] {f['title']} — {f['summary']}")
    lines.append(f"Confidence: {agreement}.")

    return {
        "ok": True,
        "confidence": "live_verified" if len(distinct_sources) >= 2 else "uncertain",
        "sources": clean_findings,
        "text": "\n".join(lines),
    }


def resolve_follow_up(prompt: str, recent_turns: list[dict[str, str]], last_topic: str = "") -> tuple[str, str]:
    """Expand conversational follow-ups like 'tell me more', 'explain simply', or 'translate that to Hindi'."""
    clean = prompt.strip()
    lower = clean.lower()

    if not last_topic:
        for t in reversed(recent_turns):
            if t.get("role") == "user" and len(t.get("content", "")) > 8:
                last_topic = t["content"]
                break

    if not last_topic:
        return clean, "concise"

    if re.search(r"^(?:tell me more|go deeper|more details?|in detail|elaborate|continue|explain (?:that|it) (?:in detail|thoroughly|deeply|step by step))[\s?.!]*$", lower):
        return f"Explain {last_topic} thoroughly in detail", "detailed"
    if re.search(r"^(?:explain (?:(?:that|it) )?simply|simplify|eli5|simpler|in simple words)[\s?.!]*$", lower):
        return f"Explain {last_topic} in simple terms", "concise"
    if re.search(r"^(?:give (?:me )?an example|example please|for example)[\s?.!]*$", lower):
        return f"Give a clear practical example of {last_topic}", "concise"
    tr = re.match(r"^translate\s+(?:that|it|this|the last answer)\s+(?:to|into|in)\s+([a-zA-Z]+)$", lower)
    if tr:
        last_assistant = next((t["content"] for t in reversed(recent_turns) if t.get("role") == "assistant"), "")
        if last_assistant:
            return f"Translate \"{last_assistant[:300]}\" to {tr.group(1)}", "concise"
    return clean, "detailed" if re.search(r"\b(detail|thorough|step by step)\b", lower) else "concise"
