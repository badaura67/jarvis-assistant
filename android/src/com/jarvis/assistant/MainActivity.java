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

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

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
        webView.setBackgroundColor(0xFF06070B);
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
        recognizerIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);

        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('asr_start', '')");
            }

            @Override
            public void onBeginningOfSpeech() {}

            @Override
            public void onRmsChanged(float rmsdB) {}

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
                        JSONObject sys = new JSONObject().put("parts", new org.json.JSONArray().put(new JSONObject().put("text", systemPrompt)));
                        org.json.JSONArray contents = new org.json.JSONArray();
                        for (int i = 0; i < history.length(); i++) {
                            JSONObject h = history.getJSONObject(i);
                            String gr = "assistant".equals(h.getString("role")) ? "model" : "user";
                            contents.put(new JSONObject().put("role", gr).put("parts", new org.json.JSONArray().put(new JSONObject().put("text", h.getString("content")))));
                        }
                        contents.put(new JSONObject().put("role", "user").put("parts", new org.json.JSONArray().put(new JSONObject().put("text", userPrompt))));
                        JSONObject body = new JSONObject()
                            .put("systemInstruction", sys)
                            .put("contents", contents)
                            .put("generationConfig", new JSONObject().put("maxOutputTokens", 768));
                        JSONObject hdrs = new JSONObject().put("x-goog-api-key", key);
                        doSafeHttp(reqId, "POST", "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent", hdrs, body.toString(), "gemini");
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
                            .put("max_tokens", 768)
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
                    JSONObject body = new JSONObject().put("model", model).put("messages", msgs).put("max_tokens", 768);
                    doSafeHttp(reqId, "POST", url, hdrs, body.toString(), "openai_compat");
                } catch (Exception e) {
                    emitHttp(reqId, false, 0, e.getMessage() == null ? "AI error" : e.getMessage());
                }
            }).start();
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
