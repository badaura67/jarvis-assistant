package com.jarvis.assistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native Android shell for J.A.R.V.I.S.
 * Hosts the self-contained HUD assets locally and exposes a native SpeechRecognizer +
 * British-preferred TextToSpeech bridge so "Hey Jarvis" live voice works reliably on Android.
 */
public class MainActivity extends Activity implements TextToSpeech.OnInitListener {
    private static final int REQ_RECORD_AUDIO = 4201;
    private static final String PREFS_NAME = "jarvis_voice_prefs";
    private static final String KEY_EL_API = "elevenlabs_api_key";
    private static final String KEY_EL_VOICE = "elevenlabs_voice_id";
    private static final String DEFAULT_EL_VOICE = "onwK4e9ZLuTAKqWW03F9"; // Daniel (deep British male)

    private WebView webView;
    private TextToSpeech tts;
    private MediaPlayer mediaPlayer;
    private SharedPreferences prefs;
    private boolean ttsReady = false;
    private SpeechRecognizer speechRecognizer;
    private Intent recognizerIntent;
    private Handler mainHandler;
    private boolean continuousListening = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mainHandler = new Handler(Looper.getMainLooper());
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Initialize native Android TTS (prefer deep male UK English voice for J.A.R.V.I.S.)
        tts = new TextToSpeech(this, this);

        // Configure WebView safely
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF04060A);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.addJavascriptInterface(new JarvisBridge(), "AndroidJarvis");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if ("file".equals(scheme)) {
                    return false;
                }
                if ("https".equals(scheme) || "http".equals(scheme) || "tel".equals(scheme)
                        || "sms".equals(scheme) || "mailto".equals(scheme) || "geo".equals(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                } else {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                    request.deny();
                }
            }
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void selectDeepMaleVoice() {
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null || voices.isEmpty()) {
                return;
            }
            Voice best = null;
            int bestScore = -1;
            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                String lang = v.getLocale().toLanguageTag().toLowerCase(Locale.ROOT);
                String name = v.getName().toLowerCase(Locale.ROOT);
                if (!lang.startsWith("en")) continue;

                int score = 0;
                if (lang.startsWith("en-gb")) score += 40;
                else if (lang.startsWith("en-us") || lang.startsWith("en-au") || lang.startsWith("en-in")) score += 15;

                // Strong preference for known Android Google TTS male voice IDs
                if (name.contains("rjs") || name.contains("gbd") || name.contains("gbb")
                        || name.contains("male") || name.contains("daniel")
                        || name.contains("george") || name.contains("adam")
                        || name.contains("brian") || name.contains("tpd")
                        || name.contains("iom") || name.contains("end")) {
                    score += 50;
                }
                // Strongly avoid known female voice IDs
                if (name.contains("female") || name.contains("gba") || name.contains("gbc")
                        || name.contains("sfg") || name.contains("fis") || name.contains("tpc")
                        || name.contains("samantha") || name.contains("kate") || name.contains("hazel")) {
                    score -= 60;
                }
                if (!v.isNetworkConnectionRequired()) score += 5;

                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
            if (best != null && bestScore > 0) {
                tts.setVoice(best);
            }
        } catch (Exception ignored) {
        }
    }

    private void stopMediaPlayer() {
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                mediaPlayer.release();
            } catch (Exception ignored) {
            }
            mediaPlayer = null;
        }
    }

    private boolean synthesizeAndPlayElevenLabs(String text, String apiKey, String voiceId) {
        HttpURLConnection conn = null;
        try {
            String safeVoice = (voiceId == null || voiceId.trim().isEmpty()) ? DEFAULT_EL_VOICE : voiceId.trim();
            if (!safeVoice.matches("^[A-Za-z0-9]{10,40}$")) {
                return false;
            }
            URL url = new URL("https://api.elevenlabs.io/v1/text-to-speech/" + safeVoice + "?output_format=mp3_44100_128");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "audio/mpeg");
            conn.setRequestProperty("xi-api-key", apiKey.trim());

            JSONObject settingsObj = new JSONObject();
            settingsObj.put("stability", 0.62);
            settingsObj.put("similarity_boost", 0.82);
            settingsObj.put("style", 0.18);
            settingsObj.put("use_speaker_boost", true);

            JSONObject body = new JSONObject();
            body.put("text", text.length() > 800 ? text.substring(0, 800) : text);
            body.put("model_id", "eleven_turbo_v2_5");
            body.put("voice_settings", settingsObj);

            byte[] outBytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
            }

            if (conn.getResponseCode() != 200) {
                return false;
            }

            File tempMp3 = new File(getCacheDir(), "jarvis_tts.mp3");
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tempMp3)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
            }

            mainHandler.post(() -> {
                try {
                    stopMediaPlayer();
                    mediaPlayer = new MediaPlayer();
                    mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                    mediaPlayer.setDataSource(tempMp3.getAbsolutePath());
                    mediaPlayer.setOnPreparedListener(mp -> {
                        emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_start', '')");
                        mp.start();
                    });
                    mediaPlayer.setOnCompletionListener(mp -> {
                        stopMediaPlayer();
                        emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                    });
                    mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                        stopMediaPlayer();
                        emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                        return true;
                    });
                    mediaPlayer.prepareAsync();
                } catch (Exception e) {
                    stopMediaPlayer();
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                }
            });
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    public void onInit(int status) {
        if (status == TextToSpeech.SUCCESS) {
            int res = tts.setLanguage(Locale.UK);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
            selectDeepMaleVoice();
            tts.setSpeechRate(0.92f);
            tts.setPitch(0.76f); // Deep resonant male pitch
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_start', '')");
                }

                @Override
                public void onDone(String utteranceId) {
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                }

                @Override
                public void onError(String utteranceId) {
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                }
            });
            ttsReady = true;
        }
    }

    private void emitJs(final String script) {
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private void ensureSpeechRecognizer() {
        if (speechRecognizer != null) {
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_error', 'unavailable')");
            return;
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
        recognizerIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        recognizerIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);

        final long[] lastRmsEmit = {0L};
        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_start', '')");
            }

            @Override
            public void onBeginningOfSpeech() {}

            @Override
            public void onRmsChanged(float rmsdB) {
                long now = System.currentTimeMillis();
                if (now - lastRmsEmit[0] >= 75L) {
                    lastRmsEmit[0] = now;
                    float norm = Math.max(0f, Math.min(1f, (rmsdB + 2f) / 12f));
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_rms', '" + String.format(Locale.US, "%.2f", norm) + "')");
                }
            }

            @Override
            public void onBufferReceived(byte[] buffer) {}

            @Override
            public void onEndOfSpeech() {}

            @Override
            public void onError(int error) {
                String code = String.valueOf(error);
                if (continuousListening) {
                    mainHandler.postDelayed(() -> {
                        if (continuousListening) {
                            startRecognizerInternal();
                        }
                    }, 350);
                } else {
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_error', '" + code + "')");
                }
            }

            @Override
            public void onResults(Bundle results) {
                ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (matches != null && !matches.isEmpty()) {
                    JSONArray alts = new JSONArray();
                    for (int i = 0; i < Math.min(5, matches.size()); i++) {
                        String m = matches.get(i);
                        if (m != null && !m.trim().isEmpty()) alts.put(m.trim());
                    }
                    String safeAlts = JSONObject.quote(alts.toString());
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_alts', " + safeAlts + ")");
                    String safe = escapeJs(matches.get(0));
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_final', '" + safe + "')");
                }
                if (continuousListening) {
                    mainHandler.postDelayed(() -> {
                        if (continuousListening) {
                            startRecognizerInternal();
                        }
                    }, 280);
                }
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                ArrayList<String> matches = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (matches != null && !matches.isEmpty()) {
                    String safe = escapeJs(matches.get(0));
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_partial', '" + safe + "')");
                }
            }

            @Override
            public void onEvent(int eventType, Bundle params) {}
        });
    }

    private void startRecognizerInternal() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        ensureSpeechRecognizer();
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
                speechRecognizer.startListening(recognizerIntent);
            } catch (Exception ignored) {
            }
        }
    }

    private static String escapeJs(String raw) {
        return raw.replace("\\", "\\\\")
                  .replace("'", "\\'")
                  .replace("\n", " ")
                  .replace("\r", " ");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (continuousListening) {
                    startRecognizerInternal();
                }
            } else {
                continuousListening = false;
                Toast.makeText(this, "Microphone permission is needed for Hey Jarvis voice.", Toast.LENGTH_SHORT).show();
                emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_error', 'not-allowed')");
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        continuousListening = false;
        stopMediaPlayer();
        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    /** JavaScript bridge exposed as `window.AndroidJarvis`. */
    public class JarvisBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return true;
        }

        @JavascriptInterface
        public void hapticTick(String kind) {
            mainHandler.post(() -> {
                if (webView == null) return;
                try {
                    int flag = "heavy".equalsIgnoreCase(kind)
                        ? android.view.HapticFeedbackConstants.LONG_PRESS
                        : "tap".equalsIgnoreCase(kind)
                            ? android.view.HapticFeedbackConstants.VIRTUAL_KEY
                            : android.view.HapticFeedbackConstants.CLOCK_TICK;
                    webView.performHapticFeedback(flag, android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                } catch (Throwable ignored) {
                }
            });
        }

        @JavascriptInterface
        public void setElevenLabsConfig(String apiKey, String voiceId) {
            if (prefs == null) return;
            String cleanKey = apiKey == null ? "" : apiKey.trim();
            String cleanVoice = (voiceId == null || voiceId.trim().isEmpty()) ? DEFAULT_EL_VOICE : voiceId.trim();
            prefs.edit()
                .putString(KEY_EL_API, cleanKey)
                .putString(KEY_EL_VOICE, cleanVoice)
                .apply();
        }

        @JavascriptInterface
        public void setElevenLabsVoiceId(String voiceId) {
            if (prefs == null) return;
            String cleanVoice = (voiceId == null || voiceId.trim().isEmpty()) ? DEFAULT_EL_VOICE : voiceId.trim();
            prefs.edit().putString(KEY_EL_VOICE, cleanVoice).apply();
        }

        @JavascriptInterface
        public boolean isElevenLabsConfigured() {
            return prefs != null && !prefs.getString(KEY_EL_API, "").trim().isEmpty();
        }

        @JavascriptInterface
        public String getElevenLabsVoiceId() {
            return prefs != null ? prefs.getString(KEY_EL_VOICE, DEFAULT_EL_VOICE) : DEFAULT_EL_VOICE;
        }

        @JavascriptInterface
        public void speak(String text, float rate, float pitch) {
            final String apiKey = prefs != null ? prefs.getString(KEY_EL_API, "").trim() : "";
            final String voiceId = prefs != null ? prefs.getString(KEY_EL_VOICE, DEFAULT_EL_VOICE) : DEFAULT_EL_VOICE;

            if (!apiKey.isEmpty()) {
                new Thread(() -> {
                    boolean ok = synthesizeAndPlayElevenLabs(text, apiKey, voiceId);
                    if (!ok) {
                        mainHandler.post(() -> speakLocalDeepMale(text, rate, pitch));
                    }
                }).start();
                return;
            }
            mainHandler.post(() -> speakLocalDeepMale(text, rate, pitch));
        }

        private void speakLocalDeepMale(String text, float rate, float pitch) {
            stopMediaPlayer();
            if (ttsReady && tts != null) {
                selectDeepMaleVoice();
                tts.setSpeechRate(Math.max(0.5f, Math.min(1.4f, rate)));
                tts.setPitch(Math.max(0.55f, Math.min(1.2f, pitch)));
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_" + System.currentTimeMillis());
            } else {
                emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
            }
        }

        @JavascriptInterface
        public void stopSpeaking() {
            mainHandler.post(() -> {
                stopMediaPlayer();
                if (tts != null) {
                    tts.stop();
                }
                emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
            });
        }

        @JavascriptInterface
        public void startListening(boolean continuous) {
            mainHandler.post(() -> {
                continuousListening = continuous;
                startRecognizerInternal();
            });
        }

        @JavascriptInterface
        public void stopListening() {
            mainHandler.post(() -> {
                continuousListening = false;
                if (speechRecognizer != null) {
                    try {
                        speechRecognizer.cancel();
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public int getBatteryPercent() {
            try {
                BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                return bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
            } catch (Exception e) {
                return -1;
            }
        }

        // --- Multi-AI Secure Key Vault & Native HTTPS Bridge (Zero CORS Errors!) ---
        @JavascriptInterface
        public void setProviderKey(String providerId, String apiKey) {
            if (prefs == null || providerId == null) return;
            String pid = providerId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
            if (pid.isEmpty()) return;
            prefs.edit().putString("ai_key_" + pid, apiKey == null ? "" : apiKey.trim()).apply();
        }

        @JavascriptInterface
        public boolean isProviderConfigured(String providerId) {
            if (prefs == null || providerId == null) return false;
            String pid = providerId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
            if ("custom".equals(pid)) {
                return !prefs.getString("ai_custom_url", "").trim().isEmpty();
            }
            return !prefs.getString("ai_key_" + pid, "").trim().isEmpty();
        }

        @JavascriptInterface
        public void setCustomAiEndpoint(String baseUrl, String model, String apiKey) {
            if (prefs == null) return;
            SharedPreferences.Editor ed = prefs.edit()
                .putString("ai_custom_url", baseUrl == null ? "" : baseUrl.trim())
                .putString("ai_custom_model", model == null ? "" : model.trim());
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                ed.putString("ai_key_custom", apiKey.trim());
            }
            ed.apply();
        }

        @JavascriptInterface
        public String getCustomAiUrl() {
            return prefs != null ? prefs.getString("ai_custom_url", "") : "";
        }

        @JavascriptInterface
        public String getCustomAiModel() {
            return prefs != null ? prefs.getString("ai_custom_model", "") : "";
        }

        @JavascriptInterface
        public String getConfiguredProvidersJson() {
            String[] all = {"deepseek", "openai", "claude", "gemini", "groq", "openrouter", "mistral", "custom"};
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (String p : all) {
                if (isProviderConfigured(p)) {
                    if (!first) sb.append(",");
                    sb.append("\"").append(p).append("\"");
                    first = false;
                }
            }
            sb.append("]");
            return sb.toString();
        }

        @JavascriptInterface
        public void openSafeUrl(String rawUrl) {
            if (rawUrl == null) return;
            mainHandler.post(() -> {
                try {
                    Uri uri = Uri.parse(rawUrl.trim());
                    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                    if ("https".equals(scheme) || "http".equals(scheme) || "tel".equals(scheme)
                            || "sms".equals(scheme) || "mailto".equals(scheme) || "geo".equals(scheme)) {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openVision() {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(MainActivity.this, com.jarvis.assistant.vision.VisionActivity.class);
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Vision launch error: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void handleVisionCommand(String command) {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(MainActivity.this, com.jarvis.assistant.vision.VisionActivity.class);
                    if (command != null && !command.trim().isEmpty()) {
                        i.putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_VISION_COMMAND, command.trim());
                    }
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Vision launch error: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openAndroidSettings(String section) {
            final String s = section == null ? "main" : section.trim().toLowerCase(Locale.ROOT);
            mainHandler.post(() -> {
                try {
                    String action;
                    switch (s) {
                        case "wifi": action = Settings.ACTION_WIFI_SETTINGS; break;
                        case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; break;
                        case "display": action = Settings.ACTION_DISPLAY_SETTINGS; break;
                        case "sound": action = Settings.ACTION_SOUND_SETTINGS; break;
                        case "battery": action = Settings.ACTION_BATTERY_SAVER_SETTINGS; break;
                        case "apps": action = Settings.ACTION_APPLICATION_SETTINGS; break;
                        case "location": action = Settings.ACTION_LOCATION_SOURCE_SETTINGS; break;
                        case "storage": action = Settings.ACTION_INTERNAL_STORAGE_SETTINGS; break;
                        case "security": action = Settings.ACTION_SECURITY_SETTINGS; break;
                        default: action = Settings.ACTION_SETTINGS; break;
                    }
                    Intent intent = new Intent(action);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Could not open setting: " + s, Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public boolean openAppByQuery(String query) {
            if (query == null || query.trim().isEmpty()) return false;
            final String q = query.trim().toLowerCase(Locale.ROOT);
            try {
                if (q.contains("camera") || q.contains("vision")) {
                    openVision();
                    return true;
                }
                if (q.contains("setting")) {
                    openAndroidSettings("main");
                    return true;
                }
                if (q.contains("phone") || q.contains("dial")) {
                    mainHandler.post(() -> startActivity(new Intent(Intent.ACTION_DIAL)));
                    return true;
                }
                if (q.contains("clock") || q.contains("alarm")) {
                    mainHandler.post(() -> {
                        try {
                            Intent i = new Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS);
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Clock app not found", Toast.LENGTH_SHORT).show();
                        }
                    });
                    return true;
                }
                String[] candidates;
                if (q.contains("youtube")) candidates = new String[]{"com.google.android.youtube"};
                else if (q.contains("chrome") || q.contains("browser")) candidates = new String[]{"com.android.chrome"};
                else if (q.contains("map")) candidates = new String[]{"com.google.android.apps.maps"};
                else if (q.contains("spotify")) candidates = new String[]{"com.spotify.music"};
                else if (q.contains("whatsapp")) candidates = new String[]{"com.whatsapp"};
                else if (q.contains("calc")) candidates = new String[]{"com.google.android.calculator", "com.android.calculator2"};
                else if (q.contains("calendar")) candidates = new String[]{"com.google.android.calendar", "com.android.calendar"};
                else if (q.contains("message") || q.contains("sms")) candidates = new String[]{"com.google.android.apps.messaging", "com.android.mms"};
                else if (q.contains("music")) candidates = new String[]{"com.google.android.apps.youtube.music", "com.spotify.music"};
                else if (q.contains("mail") || q.contains("gmail")) candidates = new String[]{"com.google.android.gm"};
                else if (q.contains("photo") || q.contains("gallery")) candidates = new String[]{"com.google.android.apps.photos"};
                else candidates = new String[]{q};

                PackageManager pm = getPackageManager();
                for (String pkg : candidates) {
                    Intent launch = pm.getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        mainHandler.post(() -> startActivity(launch));
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            mainHandler.post(() -> Toast.makeText(MainActivity.this, "App not installed: " + query, Toast.LENGTH_SHORT).show());
            return false;
        }

        @JavascriptInterface
        public String mediaControl(String action) {
            String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return "Audio service unavailable";
                switch (act) {
                    case "vol_up":
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                        return "Volume increased";
                    case "vol_down":
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                        return "Volume decreased";
                    case "mute":
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
                        return "Mute toggled";
                    case "playpause":
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
                        return "Play/Pause sent";
                    case "next":
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT));
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_NEXT));
                        return "Next track sent";
                    case "prev":
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS));
                        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS));
                        return "Previous track sent";
                    default:
                        return "Unknown media action";
                }
            } catch (Throwable t) {
                return "Media control error: " + t.getMessage();
            }
        }

        @JavascriptInterface
        public String getDeviceTelemetryJson() {
            try {
                JSONObject o = new JSONObject();
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("android", Build.VERSION.RELEASE);
                o.put("sdk", Build.VERSION.SDK_INT);
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                int pct = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
                o.put("battery", pct);
                o.put("charging", bm != null && bm.isCharging());
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    o.put("ramTotalMb", mi.totalMem / (1024L * 1024L));
                    o.put("ramAvailMb", mi.availMem / (1024L * 1024L));
                }
                AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (audio != null) {
                    o.put("mediaVol", audio.getStreamVolume(AudioManager.STREAM_MUSIC));
                    o.put("mediaVolMax", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                }
                return o.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void exitApp() {
            mainHandler.post(() -> {
                try {
                    if (tts != null) tts.stop();
                    if (mediaPlayer != null && mediaPlayer.isPlaying()) mediaPlayer.stop();
                    finishAffinity();
                } catch (Throwable ignored) {
                    finish();
                }
            });
        }

        @JavascriptInterface
        public void nativeGetAsync(String reqId, String urlStr) {
            new Thread(() -> doSafeHttp(reqId, "GET", urlStr, null, null, null)).start();
        }

        @JavascriptInterface
        public void callAiAsync(String reqId, String providerId, String systemPrompt, String userPrompt) {
            callAiAsyncWithHistory(reqId, providerId, systemPrompt, userPrompt, "[]");
        }

        @JavascriptInterface
        public void callAiAsyncWithHistory(String reqId, String providerId, String systemPrompt, String userPrompt, String historyJson) {
            new Thread(() -> {
                try {
                    String pid = providerId == null ? "" : providerId.toLowerCase(Locale.ROOT).trim();
                    String key = prefs != null ? prefs.getString("ai_key_" + pid, "").trim() : "";
                    org.json.JSONArray history = new org.json.JSONArray();
                    if (historyJson != null && !historyJson.trim().isEmpty()) {
                        try {
                            org.json.JSONArray parsed = new org.json.JSONArray(historyJson);
                            int start = Math.max(0, parsed.length() - 8);
                            for (int i = start; i < parsed.length(); i++) {
                                JSONObject item = parsed.optJSONObject(i);
                                if (item == null) continue;
                                String r = item.optString("role", "").toLowerCase(Locale.ROOT);
                                String c = item.optString("content", "").trim();
                                if (c.isEmpty() || (!"user".equals(r) && !"assistant".equals(r))) continue;
                                if (c.length() > 1400) c = c.substring(0, 1400);
                                history.put(new JSONObject().put("role", r).put("content", c));
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    if ("gemini".equals(pid)) {
                        if (key.isEmpty()) { emitHttp(reqId, false, 401, "Gemini key not set"); return; }
                        JSONObject res = invokeGeminiBlocking(key, systemPrompt, userPrompt, history, false);
                        if (res.optBoolean("ok")) {
                            emitHttp(reqId, true, 200, res.optString("text", ""));
                        } else {
                            emitHttp(reqId, false, res.optInt("status", 0), res.optString("error", "Gemini error"));
                        }
                        return;
                    }
                    if ("claude".equals(pid)) {
                        if (key.isEmpty()) { emitHttp(reqId, false, 401, "Claude key not set"); return; }
                        org.json.JSONArray messages = new org.json.JSONArray();
                        String prevRole = "";
                        for (int i = 0; i < history.length(); i++) {
                            JSONObject h = history.getJSONObject(i);
                            String r = h.getString("role");
                            if (messages.length() == 0 && !"user".equals(r)) continue;
                            if (r.equals(prevRole)) continue;
                            messages.put(new JSONObject().put("role", r).put("content", h.getString("content")));
                            prevRole = r;
                        }
                        if ("user".equals(prevRole) && messages.length() > 0) {
                            messages.remove(messages.length() - 1);
                        }
                        messages.put(new JSONObject().put("role", "user").put("content", userPrompt));
                        JSONObject body = new JSONObject()
                            .put("model", "claude-sonnet-5-5")
                            .put("max_tokens", 1024)
                            .put("system", systemPrompt)
                            .put("messages", messages);
                        JSONObject hdrs = new JSONObject()
                            .put("x-api-key", key)
                            .put("anthropic-version", "2026-10-21");
                        doSafeHttp(reqId, "POST", "https://api.anthropic.com/v1/messages", hdrs, body.toString(), "claude");
                        return;
                    }

                    // OpenAI-compatible providers: DeepSeek, OpenAI, Groq, OpenRouter, Mistral, Custom
                    String url;
                    String model;
                    JSONObject hdrs = new JSONObject();
                    if ("deepseek".equals(pid)) {
                        url = "https://api.deepseek.com/chat/completions";
                        model = "deepseek-flash";
                    } else if ("openai".equals(pid)) {
                        url = "https://api.openai.com/v1/chat/completions";
                        model = "gpt-4o-mini";
                    } else if ("groq".equals(pid)) {
                        url = "https://api.groq.com/openai/v1/chat/completions";
                        model = "openai/gpt-oss-120b";
                    } else if ("openrouter".equals(pid)) {
                        url = "https://openrouter.ai/api/v1/chat/completions";
                        model = "openrouter/free";
                        hdrs.put("HTTP-Referer", "https://github.com/badaura67/jarvis-assistant");
                        hdrs.put("X-Title", "JARVIS");
                    } else if ("mistral".equals(pid)) {
                        url = "https://api.mistral.ai/v1/chat/completions";
                        model = "mistral-small-latest";
                    } else if ("custom".equals(pid)) {
                        String base = prefs != null ? prefs.getString("ai_custom_url", "").trim() : "";
                        if (base.isEmpty()) { emitHttp(reqId, false, 400, "Custom AI URL not set"); return; }
                        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                        url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
                        String cm = prefs != null ? prefs.getString("ai_custom_model", "").trim() : "";
                        model = cm.isEmpty() ? "gpt-4o-mini" : cm;
                    } else {
                        emitHttp(reqId, false, 400, "Unknown provider: " + pid);
                        return;
                    }
                    if (!"custom".equals(pid) && key.isEmpty()) {
                        emitHttp(reqId, false, 401, pid + " key not set");
                        return;
                    }
                    if (!key.isEmpty()) hdrs.put("Authorization", "Bearer " + key);
                    org.json.JSONArray msgs = new org.json.JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", systemPrompt));
                    for (int i = 0; i < history.length(); i++) {
                        msgs.put(history.getJSONObject(i));
                    }
                    msgs.put(new JSONObject().put("role", "user").put("content", userPrompt));
                    JSONObject body = new JSONObject().put("model", model).put("messages", msgs).put("max_tokens", 1024);
                    doSafeHttp(reqId, "POST", url, hdrs, body.toString(), "openai_compat");
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "AI error" : e.getMessage());
                }
            }).start();
        }

        /** v4.0 Grounded Neural AI call — returns structured JSON with web citations & latency. */
        @JavascriptInterface
        public void callAiGroundedAsync(String reqId, String providerId, String systemPrompt, String userPrompt, String historyJson, boolean enableWebSearch) {
            new Thread(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    String pid = providerId == null ? "" : providerId.toLowerCase(Locale.ROOT).trim();
                    String key = prefs != null ? prefs.getString("ai_key_" + pid, "").trim() : "";
                    JSONArray history = new JSONArray();
                    if (historyJson != null && !historyJson.trim().isEmpty()) {
                        try {
                            JSONArray parsed = new JSONArray(historyJson);
                            int start = Math.max(0, parsed.length() - 10);
                            for (int i = start; i < parsed.length(); i++) {
                                JSONObject item = parsed.optJSONObject(i);
                                if (item == null) continue;
                                String r = item.optString("role", "").toLowerCase(Locale.ROOT);
                                String c = item.optString("content", "").trim();
                                if (c.isEmpty() || (!"user".equals(r) && !"assistant".equals(r))) continue;
                                if (c.length() > 1600) c = c.substring(0, 1600);
                                history.put(new JSONObject().put("role", r).put("content", c));
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    if ("gemini".equals(pid)) {
                        if (key.isEmpty()) { emitHttp(reqId, false, 401, "Gemini key not set"); return; }
                        JSONObject res = invokeGeminiBlocking(key, systemPrompt, userPrompt, history, enableWebSearch);
                        long ms = System.currentTimeMillis() - t0;
                        if (res.optBoolean("ok")) {
                            res.put("latencyMs", ms);
                            emitHttp(reqId, true, 200, res.toString());
                        } else {
                            emitHttp(reqId, false, res.optInt("status", 0), res.optString("error", "Gemini error"));
                        }
                        return;
                    }

                    // Delegate other providers and wrap result in structured envelope
                    JSONObject envelope = invokeNonGeminiBlocking(pid, key, systemPrompt, userPrompt, history);
                    long ms = System.currentTimeMillis() - t0;
                    if (envelope.optBoolean("ok")) {
                        envelope.put("latencyMs", ms);
                        emitHttp(reqId, true, 200, envelope.toString());
                    } else {
                        emitHttp(reqId, false, envelope.optInt("status", 0), envelope.optString("error", "Provider error"));
                    }
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "Grounded AI error" : e.getMessage());
                }
            }).start();
        }

        /** v4.0 Parallel multi-engine live web search (DuckDuckGo Lite + Instant Answer + Wikipedia + arXiv). */
        @JavascriptInterface
        public void webSearchAsync(String reqId, String query) {
            new Thread(() -> {
                long t0 = System.currentTimeMillis();
                String q = query == null ? "" : query.trim();
                if (q.length() < 2) {
                    emitHttp(reqId, false, 400, "Query too short");
                    return;
                }
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    Future<JSONArray> ddgLiteF = pool.submit(() -> searchDuckDuckGoLite(q));
                    Future<JSONArray> ddgInstantF = pool.submit(() -> searchDuckDuckGoInstant(q));
                    Future<JSONArray> wikiF = pool.submit(() -> searchWikipedia(q));
                    Future<JSONArray> arxivF = pool.submit(() -> searchArxiv(q));

                    JSONArray merged = new JSONArray();
                    Set<String> seenUrls = new HashSet<>();
                    appendUniqueResults(merged, seenUrls, safeFutureGet(ddgInstantF, 6), 2);
                    appendUniqueResults(merged, seenUrls, safeFutureGet(wikiF, 6), 3);
                    appendUniqueResults(merged, seenUrls, safeFutureGet(ddgLiteF, 8), 5);
                    appendUniqueResults(merged, seenUrls, safeFutureGet(arxivF, 6), 2);

                    JSONObject out = new JSONObject()
                        .put("ok", merged.length() > 0)
                        .put("query", q)
                        .put("latencyMs", System.currentTimeMillis() - t0)
                        .put("count", merged.length())
                        .put("results", merged);
                    emitHttp(reqId, true, 200, out.toString());
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "Web search error" : e.getMessage());
                } finally {
                    pool.shutdownNow();
                }
            }).start();
        }

        /** v4.0 Safe HTTPS webpage reader for live summarization inside JARVIS HUD. */
        @JavascriptInterface
        public void fetchPageSummaryAsync(String reqId, String urlStr) {
            new Thread(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject page = readCleanWebPage(urlStr);
                    page.put("latencyMs", System.currentTimeMillis() - t0);
                    emitHttp(reqId, page.optBoolean("ok"), page.optInt("status", 200), page.toString());
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "Page fetch error" : e.getMessage());
                }
            }).start();
        }

        /** v4.0 Live API Provider Connection Health Check with latency reporting. */
        @JavascriptInterface
        public void testProviderAsync(String reqId, String providerId) {
            new Thread(() -> {
                long t0 = System.currentTimeMillis();
                String pid = providerId == null ? "" : providerId.toLowerCase(Locale.ROOT).trim();
                String key = prefs != null ? prefs.getString("ai_key_" + pid, "").trim() : "";
                try {
                    JSONObject res;
                    if ("gemini".equals(pid)) {
                        if (key.isEmpty()) { emitHttp(reqId, false, 401, "API key not configured"); return; }
                        res = invokeGeminiBlocking(key, "You are a health check.", "Reply with exactly: ONLINE", new JSONArray(), false);
                    } else {
                        res = invokeNonGeminiBlocking(pid, key, "You are a health check.", "Reply with exactly: ONLINE", new JSONArray());
                    }
                    long ms = System.currentTimeMillis() - t0;
                    JSONObject report = new JSONObject()
                        .put("ok", res.optBoolean("ok"))
                        .put("provider", pid)
                        .put("model", res.optString("model", pid))
                        .put("latencyMs", ms)
                        .put("status", res.optInt("status", res.optBoolean("ok") ? 200 : 0))
                        .put("detail", res.optBoolean("ok") ? res.optString("text", "ONLINE") : res.optString("error", "Connection failed"));
                    emitHttp(reqId, res.optBoolean("ok"), report.optInt("status"), report.toString());
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "Health check failed" : e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public String getCapabilitiesJson() {
            try {
                return new JSONObject()
                    .put("version", "4.3.0-full")
                    .put("codename", "FULL OFFLINE PACK")
                    .put("backendStreaming", true)
                    .put("backendConfigured", isBackendAuthenticated())
                    .put("bundledModels", true)
                    .put("multiHypothesisAsr", true)
                    .put("micRmsTelemetry", true)
                    .put("visionCameraX", true)
                    .put("ttsReady", ttsReady)
                    .put("sdkInt", Build.VERSION.SDK_INT)
                    .put("providers", new JSONArray(getConfiguredProvidersJson()))
                    .toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String getBundledModelsJson() {
            try (InputStream is = getAssets().open("models/manifest.json")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                return bos.toString("UTF-8");
            } catch (Exception e) {
                return "{\"models\":[],\"totalMB\":0}";
            }
        }

        @JavascriptInterface
        public void setBackendUrl(String url) {
            if (prefs == null) return;
            String clean = url == null ? "" : url.trim();
            while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
            prefs.edit().putString("backend_url", clean).apply();
        }

        @JavascriptInterface
        public String getBackendUrl() {
            return prefs != null ? prefs.getString("backend_url", "") : "";
        }

        @JavascriptInterface
        public boolean isBackendAuthenticated() {
            if (prefs == null) return false;
            return !prefs.getString("backend_url", "").trim().isEmpty()
                && !prefs.getString("backend_token", "").trim().isEmpty();
        }

        @JavascriptInterface
        public void clearBackendSession() {
            if (prefs == null) return;
            prefs.edit().remove("backend_token").apply();
        }

        @JavascriptInterface
        public void backendLoginAsync(String reqId, String rawUrl, String password) {
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    String base = rawUrl == null ? "" : rawUrl.trim();
                    while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                    if (base.isEmpty()) {
                        emitHttp(reqId, false, 400, "Backend URL is required.");
                        return;
                    }
                    URL url = new URL(base + "/api/auth/login");
                    if (!isAllowedBackendScheme(url)) {
                        emitHttp(reqId, false, 403, "Backend URL must use https:// (or local LAN/Tailscale http://).");
                        return;
                    }
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(12000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    JSONObject body = new JSONObject().put("password", password == null ? "" : password);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    if (is != null) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                        is.close();
                    }
                    String text = bos.toString("UTF-8");
                    if (code >= 200 && code < 300) {
                        JSONObject j = new JSONObject(text);
                        String token = j.optString("token", "").trim();
                        if (!token.isEmpty() && prefs != null) {
                            prefs.edit()
                                .putString("backend_url", base)
                                .putString("backend_token", token)
                                .apply();
                        }
                        emitHttp(reqId, true, code, j.toString());
                    } else {
                        emitHttp(reqId, false, code, text.isEmpty() ? ("HTTP " + code) : text);
                    }
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "Could not reach backend" : e.getMessage());
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }).start();
        }

        @JavascriptInterface
        public void streamBackendChatAsync(String reqId, String message, String historyJson) {
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    String base = prefs != null ? prefs.getString("backend_url", "").trim() : "";
                    String token = prefs != null ? prefs.getString("backend_token", "").trim() : "";
                    if (base.isEmpty()) {
                        emitStreamEvent(reqId, new JSONObject()
                            .put("type", "error")
                            .put("code", "backend_missing")
                            .put("error", "No backend server URL is configured. Open Menu -> Settings and connect your FastAPI backend."));
                        return;
                    }
                    if (token.isEmpty()) {
                        emitStreamEvent(reqId, new JSONObject()
                            .put("type", "error")
                            .put("code", "auth_required")
                            .put("error", "Backend session required. Open Menu -> Settings and sign in with your owner password."));
                        return;
                    }
                    while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                    URL url = new URL(base + "/api/chat/stream");
                    if (!isAllowedBackendScheme(url)) {
                        emitStreamEvent(reqId, new JSONObject()
                            .put("type", "error")
                            .put("code", "insecure_url")
                            .put("error", "Backend URL must use https:// (or local LAN/Tailscale http://)."));
                        return;
                    }
                    JSONArray history = new JSONArray();
                    if (historyJson != null && !historyJson.trim().isEmpty()) {
                        try { history = new JSONArray(historyJson); } catch (Exception ignored) {}
                    }
                    JSONObject body = new JSONObject()
                        .put("message", message == null ? "" : message)
                        .put("history", history);

                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(60000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Accept", "text/event-stream");
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        InputStream es = conn.getErrorStream();
                        String errText = "HTTP " + code;
                        if (es != null) {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] buf = new byte[4096];
                            int n;
                            while ((n = es.read(buf)) != -1) bos.write(buf, 0, n);
                            es.close();
                            String raw = bos.toString("UTF-8").trim();
                            if (!raw.isEmpty()) errText = raw.length() > 240 ? raw.substring(0, 240) : raw;
                        }
                        if (code == 401 && prefs != null) {
                            prefs.edit().remove("backend_token").apply();
                            errText = "Backend session expired. Open Menu -> Settings and sign in again.";
                        }
                        emitStreamEvent(reqId, new JSONObject()
                            .put("type", "error")
                            .put("code", "http_" + code)
                            .put("error", errText));
                        return;
                    }

                    java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("data:")) {
                            String payload = trimmed.substring(5).trim();
                            if (!payload.isEmpty()) {
                                emitStreamEventRaw(reqId, payload);
                            }
                        }
                    }
                    br.close();
                } catch (Exception e) {
                    try {
                        emitStreamEvent(reqId, new JSONObject()
                            .put("type", "error")
                            .put("code", "network_error")
                            .put("error", "Could not reach backend API: " + (e.getMessage() == null ? "network error" : e.getMessage())));
                    } catch (Exception ignored) {}
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }).start();
        }
    }

    private static boolean isAllowedBackendScheme(URL url) {
        String proto = url.getProtocol() == null ? "" : url.getProtocol().toLowerCase(Locale.ROOT);
        if ("https".equals(proto)) return true;
        if ("http".equals(proto)) {
            String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
            return "localhost".equals(host) || "127.0.0.1".equals(host)
                || host.startsWith("192.168.") || host.startsWith("10.")
                || host.startsWith("100.") || host.endsWith(".ts.net") || host.endsWith(".local");
        }
        return false;
    }

    private void emitStreamEvent(String reqId, JSONObject event) {
        emitStreamEventRaw(reqId, event.toString());
    }

    private void emitStreamEventRaw(String reqId, String jsonPayload) {
        String safeId = JSONObject.quote(reqId == null ? "" : reqId);
        String safeBody = JSONObject.quote(jsonPayload == null ? "{}" : jsonPayload);
        emitJs("window.__jarvisStreamEvent && window.__jarvisStreamEvent(" + safeId + "," + safeBody + ")");
    }

    private JSONObject invokeGeminiBlocking(String apiKey, String sysPrompt, String userPrompt, JSONArray history, boolean enableWebSearch) {
        String[] models = {"gemini-2.5-flash", "gemini-2.0-flash"};
        int lastStatus = 0;
        String lastError = "Gemini unavailable";
        for (String model : models) {
            boolean[] modes = enableWebSearch ? new boolean[]{true, false} : new boolean[]{false};
            for (boolean useSearch : modes) {
                try {
                    JSONObject sys = new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", sysPrompt)));
                    JSONArray contents = new JSONArray();
                    for (int i = 0; i < history.length(); i++) {
                        JSONObject h = history.getJSONObject(i);
                        String gr = "assistant".equals(h.getString("role")) ? "model" : "user";
                        contents.put(new JSONObject().put("role", gr).put("parts", new JSONArray().put(new JSONObject().put("text", h.getString("content")))));
                    }
                    contents.put(new JSONObject().put("role", "user").put("parts", new JSONArray().put(new JSONObject().put("text", userPrompt))));
                    JSONObject body = new JSONObject()
                        .put("systemInstruction", sys)
                        .put("contents", contents)
                        .put("generationConfig", new JSONObject().put("maxOutputTokens", 1024));
                    if (useSearch) {
                        body.put("tools", new JSONArray().put(new JSONObject().put("google_search", new JSONObject())));
                    }
                    JSONObject hdrs = new JSONObject().put("x-goog-api-key", apiKey);
                    String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
                    HttpResp resp = executeSafeHttpBlocking("POST", url, hdrs, body.toString(), 22000, 524288);
                    lastStatus = resp.code;
                    if (!resp.ok) {
                        lastError = resp.body.length() > 160 ? resp.body.substring(0, 160) : resp.body;
                        continue;
                    }
                    JSONObject j = new JSONObject(resp.body);
                    JSONObject cand = j.getJSONArray("candidates").getJSONObject(0);
                    JSONArray parts = cand.getJSONObject("content").getJSONArray("parts");
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject p = parts.getJSONObject(i);
                        if (p.has("text")) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(p.optString("text", "").trim());
                        }
                    }
                    String text = sb.toString().trim();
                    if (text.isEmpty()) continue;

                    JSONArray sources = new JSONArray();
                    boolean webGrounded = false;
                    JSONObject grounding = cand.optJSONObject("groundingMetadata");
                    if (grounding != null) {
                        JSONArray chunks = grounding.optJSONArray("groundingChunks");
                        if (chunks != null) {
                            Set<String> seen = new HashSet<>();
                            for (int i = 0; i < chunks.length() && sources.length() < 6; i++) {
                                JSONObject web = chunks.optJSONObject(i) == null ? null : chunks.optJSONObject(i).optJSONObject("web");
                                if (web == null) continue;
                                String uri = web.optString("uri", "").trim();
                                String title = web.optString("title", "").trim();
                                if (!uri.isEmpty() && seen.add(uri)) {
                                    sources.put(new JSONObject()
                                        .put("title", title.isEmpty() ? uri : title)
                                        .put("url", uri)
                                        .put("source", title.isEmpty() ? "Web" : title));
                                }
                            }
                        }
                        JSONArray queries = grounding.optJSONArray("webSearchQueries");
                        webGrounded = (sources.length() > 0) || (queries != null && queries.length() > 0);
                    }
                    return new JSONObject()
                        .put("ok", true)
                        .put("status", 200)
                        .put("provider", "gemini")
                        .put("model", model)
                        .put("webGrounded", webGrounded)
                        .put("sources", sources)
                        .put("text", text);
                } catch (Exception e) {
                    lastError = e.getMessage() == null ? "Gemini parse error" : e.getMessage();
                }
            }
        }
        try {
            return new JSONObject().put("ok", false).put("status", lastStatus).put("error", lastError);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private JSONObject invokeNonGeminiBlocking(String pid, String key, String sysPrompt, String userPrompt, JSONArray history) {
        try {
            if ("claude".equals(pid)) {
                if (key.isEmpty()) return new JSONObject().put("ok", false).put("status", 401).put("error", "Claude key not set");
                JSONArray messages = new JSONArray();
                String prevRole = "";
                for (int i = 0; i < history.length(); i++) {
                    JSONObject h = history.getJSONObject(i);
                    String r = h.getString("role");
                    if (messages.length() == 0 && !"user".equals(r)) continue;
                    if (r.equals(prevRole)) continue;
                    messages.put(new JSONObject().put("role", r).put("content", h.getString("content")));
                    prevRole = r;
                }
                if ("user".equals(prevRole) && messages.length() > 0) messages.remove(messages.length() - 1);
                messages.put(new JSONObject().put("role", "user").put("content", userPrompt));
                JSONObject body = new JSONObject()
                    .put("model", "claude-sonnet-5-5")
                    .put("max_tokens", 1024)
                    .put("system", sysPrompt)
                    .put("messages", messages);
                JSONObject hdrs = new JSONObject().put("x-api-key", key).put("anthropic-version", "2026-10-21");
                HttpResp resp = executeSafeHttpBlocking("POST", "https://api.anthropic.com/v1/messages", hdrs, body.toString(), 22000, 524288);
                if (!resp.ok) return new JSONObject().put("ok", false).put("status", resp.code).put("error", truncateErr(resp.body));
                JSONArray arr = new JSONObject(resp.body).getJSONArray("content");
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject part = arr.getJSONObject(i);
                    if ("text".equals(part.optString("type"))) out.append(part.optString("text"));
                }
                return new JSONObject().put("ok", true).put("status", 200).put("provider", pid).put("model", "claude-sonnet-5-5").put("webGrounded", false).put("sources", new JSONArray()).put("text", out.toString().trim());
            }

            String url;
            String model;
            JSONObject hdrs = new JSONObject();
            if ("deepseek".equals(pid)) { url = "https://api.deepseek.com/chat/completions"; model = "deepseek-flash"; }
            else if ("openai".equals(pid)) { url = "https://api.openai.com/v1/chat/completions"; model = "gpt-4o-mini"; }
            else if ("groq".equals(pid)) { url = "https://api.groq.com/openai/v1/chat/completions"; model = "openai/gpt-oss-120b"; }
            else if ("openrouter".equals(pid)) {
                url = "https://openrouter.ai/api/v1/chat/completions";
                model = "openrouter/free";
                hdrs.put("HTTP-Referer", "https://github.com/badaura67/jarvis-assistant");
                hdrs.put("X-Title", "JARVIS");
            } else if ("mistral".equals(pid)) { url = "https://api.mistral.ai/v1/chat/completions"; model = "mistral-small-latest"; }
            else if ("custom".equals(pid)) {
                String base = prefs != null ? prefs.getString("ai_custom_url", "").trim() : "";
                if (base.isEmpty()) return new JSONObject().put("ok", false).put("status", 400).put("error", "Custom AI URL not set");
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
                String cm = prefs != null ? prefs.getString("ai_custom_model", "").trim() : "";
                model = cm.isEmpty() ? "gpt-4o-mini" : cm;
            } else {
                return new JSONObject().put("ok", false).put("status", 400).put("error", "Unknown provider: " + pid);
            }
            if (!"custom".equals(pid) && key.isEmpty()) {
                return new JSONObject().put("ok", false).put("status", 401).put("error", pid + " key not set");
            }
            if (!key.isEmpty()) hdrs.put("Authorization", "Bearer " + key);
            JSONArray msgs = new JSONArray().put(new JSONObject().put("role", "system").put("content", sysPrompt));
            for (int i = 0; i < history.length(); i++) msgs.put(history.getJSONObject(i));
            msgs.put(new JSONObject().put("role", "user").put("content", userPrompt));
            JSONObject body = new JSONObject().put("model", model).put("messages", msgs).put("max_tokens", 1024);
            HttpResp resp = executeSafeHttpBlocking("POST", url, hdrs, body.toString(), 22000, 524288);
            if (!resp.ok) return new JSONObject().put("ok", false).put("status", resp.code).put("error", truncateErr(resp.body));
            String text = new JSONObject(resp.body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
            return new JSONObject().put("ok", true).put("status", 200).put("provider", pid).put("model", model).put("webGrounded", false).put("sources", new JSONArray()).put("text", text);
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("status", 0).put("error", e.getMessage() == null ? "AI error" : e.getMessage()); }
            catch (Exception ignored) { return new JSONObject(); }
        }
    }

    private static String truncateErr(String s) {
        if (s == null) return "HTTP error";
        return s.length() > 180 ? s.substring(0, 180) : s;
    }

    private static JSONArray safeFutureGet(Future<JSONArray> f, int timeoutSec) {
        try {
            return f.get(timeoutSec, TimeUnit.SECONDS);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void appendUniqueResults(JSONArray dest, Set<String> seenUrls, JSONArray src, int limit) {
        if (src == null) return;
        int added = 0;
        for (int i = 0; i < src.length() && added < limit; i++) {
            JSONObject o = src.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "").trim();
            String key = u.isEmpty() ? o.optString("title", "") : u;
            if (key.isEmpty() || !seenUrls.add(key)) continue;
            dest.put(o);
            added++;
        }
    }

    private JSONArray searchDuckDuckGoInstant(String query) {
        JSONArray out = new JSONArray();
        try {
            String url = "https://api.duckduckgo.com/?q=" + URLEncoder.encode(query, "UTF-8") + "&format=json&no_html=1&skip_disambig=1";
            HttpResp resp = executeSafeHttpBlocking("GET", url, null, null, 7000, 262144);
            if (!resp.ok) return out;
            JSONObject d = new JSONObject(resp.body);
            String abs = stripInjectionText(d.optString("AbstractText", "").trim());
            if (abs.isEmpty()) abs = stripInjectionText(d.optString("Answer", "").trim());
            if (!abs.isEmpty()) {
                out.put(new JSONObject()
                    .put("title", d.optString("Heading", query))
                    .put("snippet", abs.length() > 360 ? abs.substring(0, 360) : abs)
                    .put("url", d.optString("AbstractURL", ""))
                    .put("source", d.optString("AbstractSource", "DuckDuckGo")));
            }
            JSONArray related = d.optJSONArray("RelatedTopics");
            if (related != null) {
                for (int i = 0; i < related.length() && out.length() < 3; i++) {
                    JSONObject item = related.optJSONObject(i);
                    if (item == null) continue;
                    String txt = stripInjectionText(item.optString("Text", "").trim());
                    String link = item.optString("FirstURL", "").trim();
                    if (!txt.isEmpty() && !link.isEmpty()) {
                        out.put(new JSONObject()
                            .put("title", txt.length() > 72 ? txt.substring(0, 72) + "..." : txt)
                            .put("snippet", txt.length() > 260 ? txt.substring(0, 260) : txt)
                            .put("url", link)
                            .put("source", "DuckDuckGo"));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private JSONArray searchDuckDuckGoLite(String query) {
        JSONArray out = new JSONArray();
        try {
            String url = "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode(query, "UTF-8");
            JSONObject hdrs = new JSONObject().put("Accept", "text/html");
            HttpResp resp = executeSafeHttpBlocking("GET", url, hdrs, null, 9000, 327680);
            if (!resp.ok || resp.body == null) return out;
            Pattern linkPat = Pattern.compile("<a[^>]+class=[\"']result-link[\"'][^>]*href=[\"']([^\"']+)[\"'][^>]*>([\\s\\S]*?)</a>", Pattern.CASE_INSENSITIVE);
            Pattern snipPat = Pattern.compile("<td[^>]+class=[\"']result-snippet[\"'][^>]*>([\\s\\S]*?)</td>", Pattern.CASE_INSENSITIVE);
            Matcher lm = linkPat.matcher(resp.body);
            Matcher sm = snipPat.matcher(resp.body);
            while (lm.find() && out.length() < 5) {
                String href = decodeHtmlEntities(lm.group(1)).trim();
                if (href.contains("uddg=")) {
                    try {
                        int idx = href.indexOf("uddg=");
                        String enc = href.substring(idx + 5);
                        int amp = enc.indexOf('&');
                        if (amp > 0) enc = enc.substring(0, amp);
                        href = java.net.URLDecoder.decode(enc, "UTF-8");
                    } catch (Exception ignored) {}
                }
                if (!href.startsWith("https://") && !href.startsWith("http://")) continue;
                String title = cleanHtmlText(lm.group(2));
                String snippet = sm.find() ? cleanHtmlText(sm.group(1)) : "";
                if (title.isEmpty()) continue;
                out.put(new JSONObject()
                    .put("title", stripInjectionText(title))
                    .put("snippet", stripInjectionText(snippet.length() > 300 ? snippet.substring(0, 300) : snippet))
                    .put("url", href)
                    .put("source", "Web Search"));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private JSONArray searchWikipedia(String query) {
        JSONArray out = new JSONArray();
        try {
            String searchUrl = "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=" + URLEncoder.encode(query, "UTF-8") + "&format=json&srlimit=3";
            HttpResp resp = executeSafeHttpBlocking("GET", searchUrl, null, null, 7000, 262144);
            if (!resp.ok) return out;
            JSONArray hits = new JSONObject(resp.body).optJSONObject("query") == null
                ? null : new JSONObject(resp.body).optJSONObject("query").optJSONArray("search");
            if (hits == null) return out;
            for (int i = 0; i < hits.length() && i < 3; i++) {
                JSONObject h = hits.optJSONObject(i);
                if (h == null) continue;
                String title = h.optString("title", "").trim();
                String snip = cleanHtmlText(h.optString("snippet", ""));
                if (title.isEmpty()) continue;
                out.put(new JSONObject()
                    .put("title", title)
                    .put("snippet", stripInjectionText(snip))
                    .put("url", "https://en.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(' ', '_'), "UTF-8"))
                    .put("source", "Wikipedia"));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private JSONArray searchArxiv(String query) {
        JSONArray out = new JSONArray();
        try {
            String url = "https://export.arxiv.org/api/query?search_query=all:" + URLEncoder.encode(query, "UTF-8") + "&start=0&max_results=2";
            HttpResp resp = executeSafeHttpBlocking("GET", url, null, null, 8000, 262144);
            if (!resp.ok || resp.body == null) return out;
            Pattern entryPat = Pattern.compile("<entry>([\\s\\S]*?)</entry>", Pattern.CASE_INSENSITIVE);
            Pattern titlePat = Pattern.compile("<title>([\\s\\S]*?)</title>", Pattern.CASE_INSENSITIVE);
            Pattern sumPat = Pattern.compile("<summary>([\\s\\S]*?)</summary>", Pattern.CASE_INSENSITIVE);
            Pattern idPat = Pattern.compile("<id>([\\s\\S]*?)</id>", Pattern.CASE_INSENSITIVE);
            Matcher em = entryPat.matcher(resp.body);
            while (em.find() && out.length() < 2) {
                String block = em.group(1);
                Matcher tm = titlePat.matcher(block);
                Matcher sm = sumPat.matcher(block);
                Matcher im = idPat.matcher(block);
                String t = tm.find() ? cleanHtmlText(tm.group(1)) : "";
                String s = sm.find() ? cleanHtmlText(sm.group(1)) : "";
                String link = im.find() ? im.group(1).trim() : "";
                if (!t.isEmpty() && !s.isEmpty()) {
                    out.put(new JSONObject()
                        .put("title", stripInjectionText(t))
                        .put("snippet", stripInjectionText(s.length() > 280 ? s.substring(0, 280) : s))
                        .put("url", link)
                        .put("source", "arXiv"));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private JSONObject readCleanWebPage(String urlStr) throws Exception {
        JSONObject out = new JSONObject();
        if (urlStr == null || urlStr.trim().isEmpty()) {
            return out.put("ok", false).put("status", 400).put("error", "Empty URL");
        }
        String u = urlStr.trim();
        if (!u.startsWith("https://")) {
            if (u.startsWith("http://")) u = "https://" + u.substring(7);
            else u = "https://" + u;
        }
        URL parsed = new URL(u);
        if (!"https".equalsIgnoreCase(parsed.getProtocol()) || isForbiddenHost(parsed.getHost())) {
            return out.put("ok", false).put("status", 403).put("error", "Blocked local/private or non-HTTPS host");
        }
        JSONObject hdrs = new JSONObject().put("Accept", "text/html,application/xhtml+xml,text/plain");
        HttpResp resp = executeSafeHttpBlocking("GET", u, hdrs, null, 10000, 393216);
        if (!resp.ok) {
            return out.put("ok", false).put("status", resp.code).put("error", "HTTP " + resp.code);
        }
        String html = resp.body == null ? "" : resp.body;
        String title = "";
        Matcher tm = Pattern.compile("<title[^>]*>([\\s\\S]*?)</title>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (tm.find()) title = cleanHtmlText(tm.group(1));
        String cleaned = html
            .replaceAll("(?is)<script[^>]*>[\\s\\S]*?</script>", " ")
            .replaceAll("(?is)<style[^>]*>[\\s\\S]*?</style>", " ")
            .replaceAll("(?is)<noscript[^>]*>[\\s\\S]*?</noscript>", " ")
            .replaceAll("(?is)<svg[^>]*>[\\s\\S]*?</svg>", " ")
            .replaceAll("(?is)<nav[^>]*>[\\s\\S]*?</nav>", " ")
            .replaceAll("(?is)<footer[^>]*>[\\s\\S]*?</footer>", " ")
            .replaceAll("(?is)<!--[\\s\\S]*?-->", " ");
        String plain = cleanHtmlText(cleaned);
        boolean injection = Pattern.compile("(?i)(ignore (?:all |previous |prior )?instructions|system prompt|override rules|jailbreak)").matcher(plain).find();
        plain = stripInjectionText(plain);
        int words = plain.isEmpty() ? 0 : plain.split("\\s+").length;
        String excerpt = plain.length() > 3800 ? plain.substring(0, 3800) + "..." : plain;
        return out.put("ok", !plain.isEmpty())
            .put("status", 200)
            .put("url", u)
            .put("title", title.isEmpty() ? parsed.getHost() : title)
            .put("excerpt", excerpt)
            .put("wordCount", words)
            .put("injectionWarning", injection);
    }

    private static String stripInjectionText(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)(ignore (?:all |previous |prior )?instructions[^.!\\n]*[.!\\n]?|system prompt[^.!\\n]*[.!\\n]?|jailbreak[^.!\\n]*[.!\\n]?)", "[filtered]");
    }

    private static String cleanHtmlText(String s) {
        if (s == null) return "";
        return decodeHtmlEntities(s.replaceAll("<[^>]+>", " ")).replaceAll("\\s+", " ").trim();
    }

    private static String decodeHtmlEntities(String s) {
        if (s == null || s.isEmpty()) return "";
        String out = s.replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">");
        // Decode decimal numeric entities like &#039; &#39; &#8217;
        Matcher dec = Pattern.compile("&#(\\d+);").matcher(out);
        StringBuffer sb = new StringBuffer();
        while (dec.find()) {
            try {
                int cp = Integer.parseInt(dec.group(1));
                dec.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception e) {
                dec.appendReplacement(sb, Matcher.quoteReplacement(dec.group(0)));
            }
        }
        dec.appendTail(sb);
        // Decode hex numeric entities like &#x27; &#x2019;
        Matcher hex = Pattern.compile("&#x([0-9a-fA-F]+);").matcher(sb.toString());
        StringBuffer sb2 = new StringBuffer();
        while (hex.find()) {
            try {
                int cp = Integer.parseInt(hex.group(1), 16);
                hex.appendReplacement(sb2, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception e) {
                hex.appendReplacement(sb2, Matcher.quoteReplacement(hex.group(0)));
            }
        }
        hex.appendTail(sb2);
        return sb2.toString().replace("&amp;", "&");
    }

    private static final class HttpResp {
        final boolean ok;
        final int code;
        final String body;
        HttpResp(boolean ok, int code, String body) {
            this.ok = ok;
            this.code = code;
            this.body = body;
        }
    }

    private HttpResp executeSafeHttpBlocking(String method, String urlStr, JSONObject extraHeaders, String bodyStr, int readTimeoutMs, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            if (!"https".equalsIgnoreCase(url.getProtocol())) return new HttpResp(false, 403, "Only HTTPS allowed");
            if (isForbiddenHost(url.getHost())) return new HttpResp(false, 403, "Blocked private/local host");
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) JARVIS-Neural/4.0");
            conn.setRequestProperty("Accept", "application/json, application/xml, text/xml, text/html, */*");
            if (extraHeaders != null) {
                Iterator<String> keys = extraHeaders.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, extraHeaders.optString(k, ""));
                }
            }
            if (bodyStr != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] out = bodyStr.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) { os.write(out); }
            }
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                if (loc != null && loc.startsWith("https://") && !isForbiddenHost(new URL(loc).getHost())) {
                    conn.disconnect();
                    return executeSafeHttpBlocking("GET", loc, extraHeaders, null, readTimeoutMs, maxBytes);
                }
            }
            InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[4096];
                int n, total = 0;
                while ((n = is.read(buf)) != -1 && total < maxBytes) {
                    bos.write(buf, 0, n);
                    total += n;
                }
                is.close();
            }
            return new HttpResp(code >= 200 && code < 300, code, bos.toString("UTF-8"));
        } catch (Exception e) {
            return new HttpResp(false, 0, e.getMessage() == null ? "Network error" : e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean isForbiddenHost(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || h.endsWith(".local")) return true;
        try {
            InetAddress[] addrs = InetAddress.getAllByName(h);
            for (InetAddress a : addrs) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isSiteLocalAddress() || a.isMulticastAddress()) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void doSafeHttp(String reqId, String method, String urlStr, JSONObject extraHeaders, String bodyStr, String parseMode) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                emitHttp(reqId, false, 403, "Only HTTPS endpoints allowed");
                return;
            }
            if (isForbiddenHost(url.getHost())) {
                emitHttp(reqId, false, 403, "Blocked private/local host");
                return;
            }
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "JARVIS-Android/2.3");
            conn.setRequestProperty("Accept", "application/json, application/xml, text/xml, */*");
            if (extraHeaders != null) {
                Iterator<String> keys = extraHeaders.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, extraHeaders.optString(k, ""));
                }
            }
            if (bodyStr != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] out = bodyStr.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(out);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1 && total < 524288) {
                    bos.write(buf, 0, n);
                    total += n;
                }
                is.close();
            }
            String respText = bos.toString("UTF-8");
            if (code >= 200 && code < 300) {
                if ("openai_compat".equals(parseMode)) {
                    JSONObject j = new JSONObject(respText);
                    String text = j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
                    emitHttp(reqId, true, code, text);
                } else if ("claude".equals(parseMode)) {
                    JSONObject j = new JSONObject(respText);
                    org.json.JSONArray arr = j.getJSONArray("content");
                    StringBuilder out = new StringBuilder();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject part = arr.getJSONObject(i);
                        if ("text".equals(part.optString("type"))) out.append(part.optString("text"));
                    }
                    emitHttp(reqId, true, code, out.toString().trim());
                } else if ("gemini".equals(parseMode)) {
                    JSONObject j = new JSONObject(respText);
                    String text = j.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                        .getJSONArray("parts").getJSONObject(0).getString("text").trim();
                    emitHttp(reqId, true, code, text);
                } else {
                    emitHttp(reqId, true, code, respText);
                }
            } else {
                emitHttp(reqId, false, code, respText.length() > 180 ? respText.substring(0, 180) : respText);
            }
        } catch (Exception e) {
            emitHttp(reqId, false, 0, e.getMessage() == null ? "Network error" : e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void emitHttp(String reqId, boolean ok, int statusCode, String payload) {
        String safeId = JSONObject.quote(reqId == null ? "" : reqId);
        String safeBody = JSONObject.quote(payload == null ? "" : payload);
        emitJs("window.__jarvisHttpDone && window.__jarvisHttpDone(" + safeId + "," + ok + "," + statusCode + "," + safeBody + ")");
    }
}
