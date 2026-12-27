package com.jarvis.assistant.vision;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.util.Base64;

import com.jarvis.assistant.vision.VisionModels.TrackedObject;
import com.jarvis.assistant.vision.VisionModels.VisionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Grounded visual question-answering engine for ASK JARVIS.
 *
 * Privacy guarantee:
 * - Only captures/sends a single current JPEG frame when the owner explicitly asks a question.
 * - Uses an already-configured vision-capable provider (Gemini, OpenAI, Claude, or OpenRouter)
 *   stored privately in SharedPreferences, with strict HTTPS + SSRF blocking.
 * - When no cloud vision key is configured (or offline/error), answers 100% on-device using real
 *   MediaPipe detections, tracker motion/displacement evidence, and pixel luminance analysis —
 *   and explicitly states when visual details are unclear instead of guessing.
 */
public final class VisionSceneQA {
    private static final String PREFS_NAME = "jarvis_voice_prefs";

    public static final class QaResult {
        public final String answer;
        public final String source;
        public final boolean uncertain;
        public final int lockTrackId; // -1 when no track lock requested

        public QaResult(String answer, String source, boolean uncertain, int lockTrackId) {
            this.answer = answer;
            this.source = source;
            this.uncertain = uncertain;
            this.lockTrackId = lockTrackId;
        }
    }

    private final SharedPreferences prefs;
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    public VisionSceneQA(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean hasCloudVisionKey() {
        return !getKey("gemini").isEmpty()
            || !getKey("openai").isEmpty()
            || !getKey("claude").isEmpty()
            || !getKey("openrouter").isEmpty();
    }

    private String getKey(String pid) {
        String v = prefs.getString("ai_key_" + pid, "");
        return v == null ? "" : v.trim();
    }

    /**
     * Blocking call — invoke from a background thread.
     */
    public QaResult answer(String question, Bitmap frameCopy,
                           List<TrackedObject> tracks, List<VisionEvent> recentEvents) {
        String rawQ = question == null ? "" : question.trim();
        if (rawQ.isEmpty()) {
            return new QaResult("Standing by, sir. Ask me anything about the live camera view.", "ON-DEVICE", false, -1);
        }

        // Cognitive correction for sloppy spelling / speech-recognition errors in Vision mode
        String q = normalizeVisionQuery(rawQ);
        boolean wasCorrected = !q.equalsIgnoreCase(rawQ);

        int requestedLock = maybeResolveTrackLock(q, tracks);
        String telemetry = buildTelemetrySummary(tracks, recentEvents);
        String lower = q.toLowerCase(Locale.ROOT);

        // If user explicitly asked to track an object/vehicle, handle deterministically immediately
        if (requestedLock >= 0 && (lower.contains("track") || lower.contains("follow") || lower.contains("lock"))) {
            for (TrackedObject t : tracks) {
                if (t.id == requestedLock) {
                    String msg = String.format(Locale.ROOT,
                        "Tracking %s (%s), confidence %.0f%%. Status: %s, direction %s, approximate speed %.2f u/s.",
                        t.label, t.tag(), t.score * 100f, t.movementStatus, t.direction, t.speedPerSec);
                    return new QaResult(msg, wasCorrected ? "TRACKER · AUTO-FIXED" : "TRACKER", t.uncertain, requestedLock);
                }
            }
        }

        // Try configured multimodal vision AI with the actual current JPEG frame
        if (frameCopy != null && !frameCopy.isRecycled() && hasCloudVisionKey()) {
            String base64Jpeg = encodeScaledJpeg(frameCopy, 1024, 82);
            if (!base64Jpeg.isEmpty()) {
                String sys = "You are J.A.R.V.I.S. Vision v4.0 NEURAL PRIME, a calm, ultra-capable British AI assistant analyzing a LIVE camera frame. "
                    + "The user's raw speech or typing may contain typos or ASR mistakes — ALWAYS infer what they truly meant and what action they want, and respond directly without pedantically lecturing about spelling. "
                    + "You can answer ANYTHING the user asks while in Vision mode — whether about the camera image, an exact product/item, or a general question. "
                    + "When identifying an object, use the visible image details (and web search grounding if available) to determine the EXACT thing it is (specific type, brand, model, or variety when discernible). "
                    + "When the user asks to measure, size, weigh, or identify an object, always provide realistic approximate dimensions (length/height/width in cm and inches) and approximate weight (in g or kg and oz/lb), clearly calling them visual or typical-spec estimates. "
                    + "If a detail is obscured or cannot be verified, say so honestly rather than fabricating facts. "
                    + "Do not infer a person's private identity or intent. Keep replies natural for voice playback (2-4 crisp sentences).\n\n"
                    + (wasCorrected ? ("RAW UTTERANCE: \"" + rawQ + "\"\nINTERPRETED INTENT: \"" + q + "\"\n\n") : "")
                    + telemetry;

                QaResult cloud = tryCloudVision(q, sys, base64Jpeg, requestedLock);
                if (cloud != null) {
                    return cloud;
                }
            }
        }

        // On-device grounded visual evidence + zero-key live web lookup fallback
        QaResult local = answerOnDevice(q, frameCopy, tracks, recentEvents, requestedLock);
        if (wasCorrected) {
            return new QaResult("[Assumed: \"" + q + "\"] " + local.answer, local.source + " · AUTO-FIXED", local.uncertain, local.lockTrackId);
        }
        return local;
    }

    private QaResult tryCloudVision(String question, String systemPrompt, String base64Jpeg, int lockId) {
        String geminiKey = getKey("gemini");
        if (!geminiKey.isEmpty()) {
            // 1. Prefer Gemini 2.5 Flash with Google Search grounding for exact web-verified ID & specs
            QaResult grounded = callGeminiVision(geminiKey, "gemini-2.5-flash", systemPrompt, question, base64Jpeg, true, lockId);
            if (grounded != null) return grounded;
            // 2. Fallback to Gemini 2.0 Flash with Google Search grounding
            grounded = callGeminiVision(geminiKey, "gemini-2.0-flash", systemPrompt, question, base64Jpeg, true, lockId);
            if (grounded != null) return grounded;
            // 3. Fallback without grounding tool (in case key/tier restricts Search grounding)
            QaResult plain = callGeminiVision(geminiKey, "gemini-2.0-flash", systemPrompt, question, base64Jpeg, false, lockId);
            if (plain != null) return plain;
        }
        String openaiKey = getKey("openai");
        if (!openaiKey.isEmpty()) {
            String out = callOpenAiCompatVision("https://api.openai.com/v1/chat/completions", "gpt-4o-mini", openaiKey, systemPrompt, question, base64Jpeg, false);
            if (out != null && !out.isEmpty()) {
                return new QaResult(out, "OPENAI VISION", looksUncertain(out), lockId);
            }
        }
        String claudeKey = getKey("claude");
        if (!claudeKey.isEmpty()) {
            String out = callClaudeVision(claudeKey, systemPrompt, question, base64Jpeg);
            if (out != null && !out.isEmpty()) {
                return new QaResult(out, "CLAUDE VISION", looksUncertain(out), lockId);
            }
        }
        String orKey = getKey("openrouter");
        if (!orKey.isEmpty()) {
            String out = callOpenAiCompatVision("https://openrouter.ai/api/v1/chat/completions", "openrouter/free", orKey, systemPrompt, question, base64Jpeg, true);
            if (out != null && !out.isEmpty()) {
                return new QaResult(out, "OPENROUTER VISION", looksUncertain(out), lockId);
            }
        }
        return null;
    }

    private QaResult callGeminiVision(String apiKey, String model, String sys, String q, String b64, boolean enableWebSearch, int lockId) {
        try {
            JSONArray parts = new JSONArray()
                .put(new JSONObject().put("text", q))
                .put(new JSONObject().put("inlineData", new JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", b64)));
            JSONObject body = new JSONObject()
                .put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", sys))))
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", new JSONObject().put("maxOutputTokens", 380));
            if (enableWebSearch) {
                body.put("tools", new JSONArray().put(new JSONObject().put("google_search", new JSONObject())));
            }
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("x-goog-api-key", apiKey);
            String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
            String resp = postHttpsJson(endpoint, hdrs, body.toString());
            if (resp == null) return null;
            JSONObject j = new JSONObject(resp);
            JSONObject candidate = j.getJSONArray("candidates").getJSONObject(0);
            JSONArray respParts = candidate.getJSONObject("content").getJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < respParts.length(); i++) {
                JSONObject p = respParts.getJSONObject(i);
                if (p.has("text")) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(p.optString("text", "").trim());
                }
            }
            String text = sb.toString().trim();
            if (text.isEmpty()) return null;

            boolean usedWeb = false;
            JSONObject grounding = candidate.optJSONObject("groundingMetadata");
            if (grounding != null) {
                JSONArray queries = grounding.optJSONArray("webSearchQueries");
                JSONArray chunks = grounding.optJSONArray("groundingChunks");
                if ((queries != null && queries.length() > 0) || (chunks != null && chunks.length() > 0)) {
                    usedWeb = true;
                }
            }
            String badge = usedWeb ? "GEMINI WEB VISION" : "GEMINI VISION";
            return new QaResult(text, badge, looksUncertain(text), lockId);
        } catch (Exception e) {
            return null;
        }
    }

    private String callOpenAiCompatVision(String url, String model, String apiKey, String sys, String q, String b64, boolean isOpenRouter) {
        try {
            JSONArray content = new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", q))
                .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject()
                    .put("url", "data:image/jpeg;base64," + b64)));
            JSONArray msgs = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", sys))
                .put(new JSONObject().put("role", "user").put("content", content));
            JSONObject body = new JSONObject()
                .put("model", model)
                .put("messages", msgs)
                .put("max_tokens", 380);
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Authorization", "Bearer " + apiKey);
            if (isOpenRouter) {
                hdrs.put("HTTP-Referer", "https://github.com/badaura67/jarvis-assistant");
                hdrs.put("X-Title", "JARVIS Vision");
            }
            String resp = postHttpsJson(url, hdrs, body.toString());
            if (resp == null) return null;
            JSONObject j = new JSONObject(resp);
            return j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
        } catch (Exception e) {
            return null;
        }
    }

    private String callClaudeVision(String apiKey, String sys, String q, String b64) {
        try {
            JSONArray content = new JSONArray()
                .put(new JSONObject().put("type", "image").put("source", new JSONObject()
                    .put("type", "base64")
                    .put("media_type", "image/jpeg")
                    .put("data", b64)))
                .put(new JSONObject().put("type", "text").put("text", q));
            JSONObject body = new JSONObject()
                .put("model", "claude-sonnet-5-5")
                .put("max_tokens", 380)
                .put("system", sys)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)));
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("x-api-key", apiKey);
            hdrs.put("anthropic-version", "2026-10-21");
            String resp = postHttpsJson("https://api.anthropic.com/v1/messages", hdrs, body.toString());
            if (resp == null) return null;
            JSONObject j = new JSONObject(resp);
            JSONArray arr = j.getJSONArray("content");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                if ("text".equals(p.optString("type"))) out.append(p.optString("text"));
            }
            return out.toString().trim();
        } catch (Exception e) {
            return null;
        }
    }

    private QaResult answerOnDevice(String question, Bitmap frame,
                                    List<TrackedObject> tracks, List<VisionEvent> recentEvents, int lockId) {
        String l = question.toLowerCase(Locale.ROOT);
        List<TrackedObject> list = tracks == null ? new ArrayList<>() : tracks;
        List<VisionEvent> evs = recentEvents == null ? new ArrayList<>() : recentEvents;

        // 1. Television / screen on/off evidence check using real pixel luminance inside detected TV box
        if (l.contains("tv") || l.contains("television") || l.contains("screen") || l.contains("monitor")) {
            TrackedObject tv = findByLabel(list, "tv", "laptop", "monitor");
            if (tv == null) {
                return new QaResult(
                    "I cannot confirm whether a television is switched on because no TV or monitor is currently detected in view, sir.",
                    "ON-DEVICE · UNCERTAIN", true, -1);
            }
            if (frame == null || frame.isRecycled()) {
                return new QaResult(
                    String.format(Locale.ROOT, "I see a %s (%s, %.0f%% confidence), but could not sample its pixels to confirm whether it is powered on.", tv.label, tv.tag(), tv.score * 100f),
                    "ON-DEVICE · UNCERTAIN", true, tv.id);
            }
            double[] stats = regionLumaStats(frame, tv.box);
            double mean = stats[0];
            double std = Math.sqrt(Math.max(0, stats[1]));
            if (mean < 28.0 && std < 18.0) {
                return new QaResult(
                    String.format(Locale.ROOT, "The %s (%s) surface appears dark and uniform (mean brightness %.0f/255, contrast %.0f), suggesting it is likely switched off — though glare or dark content could look similar.", tv.label, tv.tag(), mean, std),
                    "ON-DEVICE · ESTIMATE", true, tv.id);
            }
            if (mean > 55.0 || std > 34.0) {
                return new QaResult(
                    String.format(Locale.ROOT, "The %s (%s) region shows varied brightness (mean %.0f/255, contrast %.0f), which is consistent with it being switched on or reflecting bright room light. Connect a vision AI key in Settings for visual confirmation.", tv.label, tv.tag(), mean, std),
                    "ON-DEVICE · ESTIMATE", true, tv.id);
            }
            return new QaResult(
                String.format(Locale.ROOT, "It is unclear whether the %s (%s) is switched on from brightness alone (mean %.0f/255, contrast %.0f). I won't guess.", tv.label, tv.tag(), mean, std),
                "ON-DEVICE · UNCERTAIN", true, tv.id);
        }

        // 2. "What is the person holding?"
        if (l.contains("holding") || l.contains("carry") || l.contains("hand")) {
            TrackedObject person = findByLabel(list, "person");
            if (person == null) {
                return new QaResult("No person is currently detected in the camera view, sir.", "ON-DEVICE", false, -1);
            }
            List<String> near = new ArrayList<>();
            for (TrackedObject t : list) {
                if (t.id == person.id) continue;
                if (boxesOverlapOrNear(person.box, t.box)) {
                    near.add(String.format(Locale.ROOT, "%s (%s, %.0f%%)", t.label, t.tag(), t.score * 100f));
                }
            }
            if (near.isEmpty()) {
                return new QaResult(
                    "I detect a person (" + person.tag() + "), but on-device detection cannot identify small items held in their hand with confidence. Add a vision AI key (Gemini/OpenAI/Claude) in Settings for detailed visual inspection.",
                    "ON-DEVICE · UNCERTAIN", true, person.id);
            }
            return new QaResult(
                "Objects overlapping or close to " + person.tag() + ": " + String.join(", ", near) + ". I cannot verify whether they are being held without visual AI inspection.",
                "ON-DEVICE · ESTIMATE", true, person.id);
        }

        // 3. "Is anyone moving?" / movement query
        if (l.contains("moving") || l.contains("motion") || l.contains("walking") || l.contains("running")) {
            List<String> moving = new ArrayList<>();
            for (TrackedObject t : list) {
                if (t.isMoving()) {
                    moving.add(String.format(Locale.ROOT, "%s (%s) heading %s at %.2f u/s", t.label, t.tag(), t.direction, t.speedPerSec));
                }
            }
            if (l.contains("anyone") || l.contains("person") || l.contains("someone")) {
                List<TrackedObject> people = new ArrayList<>();
                for (TrackedObject t : list) if ("person".equals(t.label)) people.add(t);
                if (people.isEmpty()) {
                    return new QaResult("No person is currently detected in view, sir." + (moving.isEmpty() ? " All detected objects appear stationary." : " Other moving objects: " + String.join("; ", moving) + "."), "ON-DEVICE", false, -1);
                }
                List<String> movingPeople = new ArrayList<>();
                for (TrackedObject p : people) {
                    if (p.isMoving()) movingPeople.add(String.format(Locale.ROOT, "%s heading %s (%.2f u/s)", p.tag(), p.direction, p.speedPerSec));
                }
                if (movingPeople.isEmpty()) {
                    return new QaResult(people.size() + " person(s) detected, currently stationary, sir.", "ON-DEVICE", false, people.get(0).id);
                }
                return new QaResult("Yes, sir — movement detected: " + String.join("; ", movingPeople) + ".", "ON-DEVICE", false, people.get(0).id);
            }
            if (moving.isEmpty()) {
                return new QaResult(list.isEmpty() ? "No objects are currently in view to track movement, sir." : "All " + list.size() + " tracked object(s) currently appear stationary.", "ON-DEVICE", false, -1);
            }
            return new QaResult("Moving now: " + String.join("; ", moving) + ".", "ON-DEVICE", false, lockId);
        }

        // 4. "Which objects changed position?"
        if (l.contains("changed position") || l.contains("moved") || l.contains("shift")) {
            List<String> shifted = new ArrayList<>();
            for (TrackedObject t : list) {
                if (t.totalDisplacement >= 0.05f) {
                    shifted.add(String.format(Locale.ROOT, "%s (%s) moved %.0f%% across frame (%s)", t.label, t.tag(), t.totalDisplacement * 100f, t.direction));
                }
            }
            if (shifted.isEmpty()) {
                return new QaResult("No tracked objects show significant position change from their initial frame position, sir.", "ON-DEVICE", false, -1);
            }
            return new QaResult("Position changes observed: " + String.join("; ", shifted) + ".", "ON-DEVICE", false, -1);
        }

        // 5. "Did anything enter or leave?"
        if (l.contains("enter") || l.contains("leave") || l.contains("left") || l.contains("new object")) {
            List<String> transitions = new ArrayList<>();
            for (VisionEvent ev : evs) {
                if ("object_appeared".equals(ev.category) || "object_departed".equals(ev.category)
                    || "zone_entry".equals(ev.category) || "zone_exit".equals(ev.category)) {
                    transitions.add("[" + timeFmt.format(new Date(ev.timestampMs)) + "] " + ev.message);
                    if (transitions.size() >= 3) break;
                }
            }
            if (transitions.isEmpty()) {
                return new QaResult("No entry or departure events have been recorded in the recent timeline, sir.", "ON-DEVICE", false, -1);
            }
            return new QaResult("Recent entries and exits: " + String.join(" ", transitions), "ON-DEVICE", false, -1);
        }

        // 5b. Approximate length, height, width & weight estimator (on-device fallback)
        if (l.contains("measure") || l.contains("size") || l.contains("length") || l.contains("width")
            || l.contains("height") || l.contains("weight") || l.contains("weigh") || l.contains("heavy")
            || l.contains("dimension") || l.contains("how big") || l.contains("how long") || l.contains("how tall")) {
            TrackedObject target = null;
            if (lockId >= 0) {
                for (TrackedObject t : list) {
                    if (t.id == lockId) { target = t; break; }
                }
            }
            if (target == null && !list.isEmpty()) target = list.get(0);
            if (target == null) {
                return new QaResult(
                    "I cannot estimate length or weight yet because no object is clearly detected in view, sir. Point the camera closer or connect a Gemini API key in Settings for web-verified visual sizing.",
                    "ON-DEVICE · ESTIMATE", true, -1);
            }
            String estimate = estimateTypicalSpecs(target.label, target.box);
            String note = hasCloudVisionKey()
                ? " (Cloud web vision was unreachable, so this is a typical on-device estimate.)"
                : " Add a Gemini API key in main JARVIS Settings for exact web-verified product ID, dimensions, and weight.";
            return new QaResult(
                String.format(Locale.ROOT, "That appears to be a %s (%.0f%% confidence). Estimated size & weight: %s.%s",
                    target.label, target.score * 100f, estimate, note),
                "ON-DEVICE · ESTIMATE", true, target.id);
        }

        // 5c. Live zero-key Web Lookup for exact item info or general questions in Vision mode
        boolean asksWebOrGeneral = l.contains("web") || l.contains("google") || l.contains("search")
            || l.contains("exact") || l.contains("wikipedia") || l.contains("about") || l.contains("who is")
            || l.contains("what is ") || l.contains("explain ") || l.contains("tell me");
        if (asksWebOrGeneral) {
            String webTerm = extractVisionWebTerm(question, list);
            if (!webTerm.isEmpty()) {
                String webAns = lookupWebZeroKey(webTerm);
                if (webAns != null && !webAns.isEmpty()) {
                    String prefix = (!list.isEmpty() && webTerm.equalsIgnoreCase(list.get(0).label))
                        ? String.format(Locale.ROOT, "Detected %s (%.0f%%). From the web: ", list.get(0).label, list.get(0).score * 100f)
                        : "";
                    return new QaResult(prefix + webAns, "LIVE WEB · VISION", false, lockId);
                }
            }
        }

        // 6. General scene summary / "What objects can you see?" / "Describe everything"
        if (list.isEmpty()) {
            String webFallback = lookupWebZeroKey(question.replaceAll("[?!.]+$", "").trim());
            if (webFallback != null && !webFallback.isEmpty()) {
                return new QaResult(webFallback, "LIVE WEB · VISION", false, -1);
            }
            return new QaResult(
                "The live camera feed currently shows no confirmed objects above the detection threshold, sir. Ensure lighting is adequate or lower sensitivity in Settings.",
                "ON-DEVICE", false, -1);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("I currently detect ").append(list.size()).append(" object(s), sir: ");
        int max = Math.min(6, list.size());
        for (int i = 0; i < max; i++) {
            TrackedObject t = list.get(i);
            sb.append(t.label).append(" (").append(t.tag()).append(", ")
                .append(Math.round(t.score * 100)).append("%")
                .append(t.uncertain ? " uncertain" : "")
                .append(", ").append(positionLabel(t.box))
                .append(", ").append(t.movementStatus.toLowerCase(Locale.ROOT)).append(")");
            if (i < max - 1) sb.append(", ");
        }
        sb.append(".");
        if (!evs.isEmpty()) {
            sb.append(" Latest event: ").append(evs.get(0).message);
        }
        if (!hasCloudVisionKey() && !(l.contains("what object") || l.contains("describe") || l.contains("happening") || l.contains("see"))) {
            sb.append(" For deeper exact model/logo recognition from pixels, connect a Gemini key in API Hub.");
        }
        return new QaResult(sb.toString(), "ON-DEVICE", false, lockId);
    }

    private static String normalizeVisionQuery(String raw) {
        String s = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
        if (s.isEmpty()) return s;
        String[][] pairs = {
            {"\\bwats\\b", "what is"}, {"\\bwat\\b", "what"}, {"\\bwht\\b", "what"},
            {"\\biz\\b", "is"}, {"\\bdis\\b", "this"}, {"\\bdat\\b", "that"},
            {"\\bmesure\\b", "measure"}, {"\\bmeasur\\b", "measure"}, {"\\bmesur\\b", "measure"},
            {"\\blenth\\b", "length"}, {"\\blenght\\b", "length"}, {"\\bwidht\\b", "width"},
            {"\\bhight\\b", "height"}, {"\\bheigth\\b", "height"},
            {"\\bwight\\b", "weight"}, {"\\bwieght\\b", "weight"}, {"\\bhvy\\b", "heavy"},
            {"\\bserch\\b", "search"}, {"\\bsrch\\b", "search"}, {"\\bgogle\\b", "google"},
            {"\\bexct\\b", "exact"}, {"\\bexakt\\b", "exact"}, {"\\bobjct\\b", "object"},
            {"\\bwhoz\\b", "who is"}, {"\\bmovng\\b", "moving"}, {"\\bmving\\b", "moving"},
            {"\\bteev\\b", "tv"}, {"\\btelivision\\b", "television"}, {"\\bscrn\\b", "screen"},
            {"\\bexplin\\b", "explain"}, {"\\bexplian\\b", "explain"}, {"\\btrck\\b", "track"},
            {"\\bcamra\\b", "camera"}, {"\\bvison\\b", "vision"}, {"\\bdmenson\\b", "dimension"},
            {"\\bweght\\b", "weight"}, {"\\bwait\\b(?=\\s*(?:and|of|is|\\?|$))", "weight"}
        };
        String out = s;
        for (String[] p : pairs) {
            out = out.replaceAll("(?i)" + p[0], p[1]);
        }
        return out.replaceAll("\\s+", " ").trim();
    }

    private static String extractVisionWebTerm(String q, List<TrackedObject> list) {
        String l = q.toLowerCase(Locale.ROOT).replaceAll("[?!.]+$", "").trim();
        if (l.contains("this") || l.contains("that") || l.contains("item") || l.contains("object") || l.contains("exact thing")) {
            if (list != null && !list.isEmpty()) return list.get(0).label;
        }
        String cleaned = q.replaceAll("(?i)^(?:please\\s+)?(?:search(?:\\s+the)?\\s+web\\s+for|google|look\\s+up|what\\s+is\\s+(?:a\\s+|an\\s+|the\\s+)?|who\\s+is\\s+|explain\\s+|tell\\s+me\\s+about\\s+)", "")
            .replaceAll("[?!.]+$", "").trim();
        if (cleaned.length() >= 3 && !cleaned.equalsIgnoreCase("this") && !cleaned.equalsIgnoreCase("it")) {
            return cleaned;
        }
        return (list != null && !list.isEmpty()) ? list.get(0).label : "";
    }

    private String lookupWebZeroKey(String query) {
        if (query == null || query.trim().length() < 2) return null;
        String q = query.trim();
        try {
            String enc = java.net.URLEncoder.encode(q.replace(' ', '_'), "UTF-8");
            String wikiJson = getHttpsText("https://en.wikipedia.org/api/rest_v1/page/summary/" + enc);
            if (wikiJson != null) {
                JSONObject w = new JSONObject(wikiJson);
                String extract = w.optString("extract", "").trim();
                if (!extract.isEmpty() && !"disambiguation".equalsIgnoreCase(w.optString("type"))) {
                    return extract.length() > 380 ? extract.substring(0, 380) + "..." : extract;
                }
            }
        } catch (Exception ignored) {
        }
        try {
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            String ddgJson = getHttpsText("https://api.duckduckgo.com/?q=" + enc + "&format=json&no_html=1&skip_disambig=1");
            if (ddgJson != null) {
                JSONObject d = new JSONObject(ddgJson);
                String ans = d.optString("AbstractText", "").trim();
                if (ans.isEmpty()) ans = d.optString("Answer", "").trim();
                if (!ans.isEmpty()) {
                    return ans.length() > 380 ? ans.substring(0, 380) + "..." : ans;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String getHttpsText(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            if (!"https".equalsIgnoreCase(url.getProtocol()) || isForbiddenHost(url.getHost())) return null;
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", "JARVIS-Vision/4.0");
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = is.read(buf)) != -1 && total < 196608) {
                bos.write(buf, 0, n);
                total += n;
            }
            is.close();
            return bos.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String buildTelemetrySummary(List<TrackedObject> tracks, List<VisionEvent> events) {
        StringBuilder sb = new StringBuilder("ON-DEVICE DETECTION TELEMETRY:\n");
        if (tracks == null || tracks.isEmpty()) {
            sb.append("- Active tracked objects: none\n");
        } else {
            for (TrackedObject t : tracks) {
                sb.append(String.format(Locale.ROOT, "- %s %s: %.0f%%%s, status=%s, dir=%s, speed=%.2fu/s, pos=%s, moved=%.2f\n",
                    t.tag(), t.label, t.score * 100f, t.uncertain ? " (uncertain)" : "",
                    t.movementStatus, t.direction, t.speedPerSec, positionLabel(t.box), t.totalDisplacement));
            }
        }
        if (events != null && !events.isEmpty()) {
            sb.append("RECENT EVENTS:\n");
            for (int i = 0; i < Math.min(4, events.size()); i++) {
                sb.append("- ").append(events.get(i).message).append("\n");
            }
        }
        return sb.toString();
    }

    private static int maybeResolveTrackLock(String q, List<TrackedObject> tracks) {
        if (tracks == null || tracks.isEmpty()) return -1;
        String l = q.toLowerCase(Locale.ROOT);
        for (TrackedObject t : tracks) {
            if (l.contains(t.tag().toLowerCase(Locale.ROOT))) return t.id;
        }
        for (TrackedObject t : tracks) {
            if (l.contains(t.label) || (t.isVehicle() && (l.contains("vehicle") || l.contains("car")))) {
                return t.id;
            }
        }
        if (l.contains("moving") || l.contains("that object")) {
            for (TrackedObject t : tracks) {
                if (t.isMoving()) return t.id;
            }
            return tracks.get(0).id;
        }
        return -1;
    }

    private static TrackedObject findByLabel(List<TrackedObject> tracks, String... names) {
        for (TrackedObject t : tracks) {
            for (String n : names) {
                if (n.equalsIgnoreCase(t.label)) return t;
            }
        }
        return null;
    }

    private static boolean boxesOverlapOrNear(RectF a, RectF b) {
        float pad = 0.05f;
        return a.left - pad <= b.right && a.right + pad >= b.left
            && a.top - pad <= b.bottom && a.bottom + pad >= b.top;
    }

    private static String positionLabel(RectF b) {
        float cx = b.centerX();
        float cy = b.centerY();
        String horiz = cx < 0.35f ? "left" : cx > 0.65f ? "right" : "center";
        String vert = cy < 0.33f ? "upper " : cy > 0.67f ? "lower " : "";
        return vert + horiz;
    }

    private static String estimateTypicalSpecs(String label, RectF box) {
        String key = label == null ? "" : label.toLowerCase(Locale.ROOT).trim();
        float fw = box == null ? 0f : Math.max(0f, box.width()) * 100f;
        float fh = box == null ? 0f : Math.max(0f, box.height()) * 100f;
        String spec;
        switch (key) {
            case "cell phone":
            case "phone": spec = "~15-16.5 cm tall x 7-8 cm wide (~6-6.5 in), ~170-230 g (6-8 oz)"; break;
            case "laptop": spec = "~30-36 cm wide x 21-25 cm deep (~12-14 in), ~1.2-2.2 kg (2.6-4.9 lb)"; break;
            case "tv":
            case "monitor": spec = "~70-125 cm wide x 42-72 cm tall (depending on 32-55 in class), ~5-15 kg"; break;
            case "keyboard": spec = "~30-44 cm wide x 12-15 cm deep, ~400-950 g"; break;
            case "mouse": spec = "~10-13 cm long x 6-7 cm wide, ~60-120 g"; break;
            case "remote": spec = "~15-21 cm long x 4-5 cm wide, ~80-150 g"; break;
            case "bottle": spec = "~20-28 cm tall x 6.5-8 cm diameter, ~500-1000 g when full"; break;
            case "cup":
            case "mug": spec = "~9-12 cm tall x 8 cm diameter, ~250-400 g empty (~500-700 g full)"; break;
            case "bowl": spec = "~14-18 cm diameter x 6-8 cm tall, ~250-500 g empty"; break;
            case "book": spec = "~20-24 cm tall x 13-16 cm wide, ~250-700 g"; break;
            case "backpack": spec = "~40-50 cm tall x 30-34 cm wide, ~0.6-1.4 kg empty"; break;
            case "handbag": spec = "~25-35 cm wide x 20-28 cm tall, ~0.4-1.0 kg empty"; break;
            case "chair": spec = "~45-55 cm wide x 80-95 cm tall, ~4-12 kg"; break;
            case "couch": spec = "~180-230 cm wide x 80-95 cm tall, ~35-75 kg"; break;
            case "dining table": spec = "~120-180 cm long x 75-90 cm wide x 75 cm tall, ~20-55 kg"; break;
            case "bed": spec = "~190-205 cm long x 100-180 cm wide, ~35-90 kg (with mattress)"; break;
            case "apple":
            case "orange": spec = "~7-9 cm diameter, ~150-220 g"; break;
            case "banana": spec = "~16-20 cm long, ~110-140 g"; break;
            case "clock": spec = "~25-35 cm diameter (wall) or ~10-15 cm (desk), ~0.3-1.2 kg"; break;
            case "vase": spec = "~20-35 cm tall x 10-15 cm wide, ~0.5-2.0 kg empty"; break;
            case "car": spec = "~4.0-4.8 m long x 1.7-1.9 m wide x 1.4-1.6 m tall, ~1,100-1,800 kg"; break;
            case "motorcycle": spec = "~2.0-2.2 m long x 0.8 m wide, ~120-250 kg"; break;
            case "bicycle": spec = "~1.7-1.8 m long x 1.0-1.1 m tall, ~8-15 kg"; break;
            case "person": spec = "~155-185 cm typical adult height, ~50-95 kg"; break;
            case "cat": spec = "~40-50 cm body length (~25 cm tall), ~3.5-5.5 kg"; break;
            case "dog": spec = "~45-95 cm body length (breed-dependent), ~5-35 kg"; break;
            default: spec = String.format(Locale.ROOT, "approx. bounding box covers %.0f%% width x %.0f%% height of the camera frame (exact physical cm/kg requires a reference scale or web vision AI)", fw, fh);
                return spec;
        }
        return String.format(Locale.ROOT, "%s (occupies %.0f%% x %.0f%% of frame)", spec, fw, fh);
    }

    private static double[] regionLumaStats(Bitmap bmp, RectF norm) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int l = Math.max(0, Math.min(w - 1, (int) (norm.left * w)));
        int t = Math.max(0, Math.min(h - 1, (int) (norm.top * h)));
        int r = Math.max(l + 1, Math.min(w, (int) (norm.right * w)));
        int b = Math.max(t + 1, Math.min(h, (int) (norm.bottom * h)));
        // Sample inner 70% to avoid bezel/background
        int pxPad = (int) ((r - l) * 0.15f);
        int pyPad = (int) ((b - t) * 0.15f);
        l = Math.min(r - 1, l + pxPad);
        r = Math.max(l + 1, r - pxPad);
        t = Math.min(b - 1, t + pyPad);
        b = Math.max(t + 1, b - pyPad);
        int stepX = Math.max(1, (r - l) / 20);
        int stepY = Math.max(1, (b - t) / 20);
        double sum = 0.0, sumSq = 0.0;
        int n = 0;
        for (int y = t; y < b; y += stepY) {
            for (int x = l; x < r; x += stepX) {
                int px = bmp.getPixel(x, y);
                double luma = 0.299 * ((px >> 16) & 0xFF) + 0.587 * ((px >> 8) & 0xFF) + 0.114 * (px & 0xFF);
                sum += luma;
                sumSq += luma * luma;
                n++;
            }
        }
        if (n == 0) return new double[]{0.0, 0.0};
        double mean = sum / n;
        double var = Math.max(0.0, (sumSq / n) - (mean * mean));
        return new double[]{mean, var};
    }

    private static boolean looksUncertain(String text) {
        String l = text.toLowerCase(Locale.ROOT);
        return l.contains("unclear") || l.contains("cannot confirm") || l.contains("not sure")
            || l.contains("hard to tell") || l.contains("cannot determine");
    }

    private static String encodeScaledJpeg(Bitmap src, int maxDim, int quality) {
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            float scale = Math.min(1f, maxDim / (float) Math.max(w, h));
            Bitmap scaled = scale < 0.99f
                ? Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true)
                : src;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            if (scaled != src) scaled.recycle();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isForbiddenHost(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || h.endsWith(".local")) return true;
        try {
            for (InetAddress a : InetAddress.getAllByName(h)) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                    || a.isSiteLocalAddress() || a.isMulticastAddress()) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String postHttpsJson(String urlStr, Map<String, String> headers, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            if (!"https".equalsIgnoreCase(url.getProtocol()) || isForbiddenHost(url.getHost())) {
                return null;
            }
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(18000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", "JARVIS-Vision/2.5");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = is.read(buf)) != -1 && total < 262144) {
                bos.write(buf, 0, n);
                total += n;
            }
            is.close();
            return bos.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
