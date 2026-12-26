package com.jarvis.assistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Native Android shell for J.A.R.V.I.S.
 * Hosts the self-contained HUD assets locally and exposes a native SpeechRecognizer +
 * British-preferred TextToSpeech bridge so "Hey Jarvis" live voice works reliably on Android.
 */
public class MainActivity extends Activity implements TextToSpeech.OnInitListener {
    private static final int REQ_RECORD_AUDIO = 4201;

    private WebView webView;
    private TextToSpeech tts;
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Initialize native Android TTS (prefer UK English voice for J.A.R.V.I.S.)
        tts = new TextToSpeech(this, this);

        // Configure WebView safely
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF050911);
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
                if ("https".equals(scheme) || "http".equals(scheme) || "tel".equals(scheme)) {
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

    @Override
    public void onInit(int status) {
        if (status == TextToSpeech.SUCCESS) {
            int res = tts.setLanguage(Locale.UK);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
            tts.setSpeechRate(0.96f);
            tts.setPitch(0.90f);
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
        public void speak(String text, float rate, float pitch) {
            mainHandler.post(() -> {
                if (ttsReady && tts != null) {
                    tts.setSpeechRate(Math.max(0.5f, Math.min(1.6f, rate)));
                    tts.setPitch(Math.max(0.6f, Math.min(1.4f, pitch)));
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_" + System.currentTimeMillis());
                } else {
                    emitJs("window.__jarvisNativeEvent && window.__jarvisNativeEvent('tts_end', '')");
                }
            });
        }

        @JavascriptInterface
        public void stopSpeaking() {
            mainHandler.post(() -> {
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
    }
}
