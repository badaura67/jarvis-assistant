package com.jarvis.assistant.vision;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Shared deep British male JARVIS voice speaker for Vision alerts and voice commands.
 * Reuses the owner's ElevenLabs settings from SharedPreferences with automatic offline fallback.
 */
public final class VisionVoice implements TextToSpeech.OnInitListener {
    private static final String PREFS_NAME = "jarvis_voice_prefs";
    private static final String KEY_EL_API = "elevenlabs_api_key";
    private static final String KEY_EL_VOICE = "elevenlabs_voice_id";
    private static final String DEFAULT_EL_VOICE = "onwK4e9ZLuTAKqWW03F9"; // Daniel

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private MediaPlayer player;
    private boolean ttsReady = false;

    public VisionVoice(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.tts = new TextToSpeech(this.context, this);
    }

    @Override
    public void onInit(int status) {
        if (status == TextToSpeech.SUCCESS && tts != null) {
            int res = tts.setLanguage(Locale.UK);
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
            selectDeepMaleVoice();
            tts.setSpeechRate(0.92f);
            tts.setPitch(0.76f);
            ttsReady = true;
        }
    }

    private void selectDeepMaleVoice() {
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null) return;
            Voice best = null;
            int bestScore = -1;
            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                String lang = v.getLocale().toLanguageTag().toLowerCase(Locale.ROOT);
                String name = v.getName().toLowerCase(Locale.ROOT);
                if (!lang.startsWith("en")) continue;
                int score = lang.startsWith("en-gb") ? 40 : 15;
                if (name.contains("rjs") || name.contains("gbd") || name.contains("male")
                    || name.contains("daniel") || name.contains("george") || name.contains("adam")) {
                    score += 50;
                }
                if (name.contains("female") || name.contains("gba") || name.contains("sfg")
                    || name.contains("samantha") || name.contains("kate")) {
                    score -= 60;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
            if (best != null && bestScore > 0) tts.setVoice(best);
        } catch (Exception ignored) {
        }
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String apiKey = prefs.getString(KEY_EL_API, "").trim();
        final String voiceId = prefs.getString(KEY_EL_VOICE, DEFAULT_EL_VOICE);
        if (!apiKey.isEmpty()) {
            new Thread(() -> {
                if (!playElevenLabs(text, apiKey, voiceId)) {
                    mainHandler.post(() -> speakLocal(text));
                }
            }).start();
        } else {
            mainHandler.post(() -> speakLocal(text));
        }
    }

    private void speakLocal(String text) {
        stopPlayer();
        if (ttsReady && tts != null) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "vision_" + System.currentTimeMillis());
        }
    }

    private boolean playElevenLabs(String text, String apiKey, String voiceId) {
        HttpURLConnection conn = null;
        try {
            String safeVoice = voiceId == null || voiceId.trim().isEmpty() ? DEFAULT_EL_VOICE : voiceId.trim();
            if (!safeVoice.matches("^[A-Za-z0-9]{10,40}$")) return false;
            URL url = new URL("https://api.elevenlabs.io/v1/text-to-speech/" + safeVoice + "?output_format=mp3_44100_128");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(16000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "audio/mpeg");
            conn.setRequestProperty("xi-api-key", apiKey);

            JSONObject body = new JSONObject()
                .put("text", text.length() > 450 ? text.substring(0, 450) : text)
                .put("model_id", "eleven_turbo_v2_5")
                .put("voice_settings", new JSONObject()
                    .put("stability", 0.62)
                    .put("similarity_boost", 0.82)
                    .put("style", 0.16)
                    .put("use_speaker_boost", true));

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (conn.getResponseCode() != 200) return false;
            File out = new File(context.getCacheDir(), "jarvis_vision_tts.mp3");
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
            }
            mainHandler.post(() -> {
                try {
                    stopPlayer();
                    player = new MediaPlayer();
                    player.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                    player.setDataSource(out.getAbsolutePath());
                    player.setOnPreparedListener(MediaPlayer::start);
                    player.setOnCompletionListener(mp -> stopPlayer());
                    player.setOnErrorListener((mp, what, extra) -> {
                        stopPlayer();
                        return true;
                    });
                    player.prepareAsync();
                } catch (Exception e) {
                    stopPlayer();
                }
            });
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public void stop() {
        mainHandler.post(() -> {
            stopPlayer();
            if (tts != null) tts.stop();
        });
    }

    private void stopPlayer() {
        if (player != null) {
            try {
                if (player.isPlaying()) player.stop();
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    public void shutdown() {
        stopPlayer();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
    }
}
