package com.jarvis.assistant.vision;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;
import com.jarvis.assistant.vision.ObjectTracker.UpdateResult;
import com.jarvis.assistant.vision.VisionModels.DetectionBox;
import com.jarvis.assistant.vision.VisionModels.MonitoringZone;
import com.jarvis.assistant.vision.VisionModels.TrackedObject;
import com.jarvis.assistant.vision.VisionModels.VisionConfig;
import com.jarvis.assistant.vision.VisionModels.VisionEvent;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JARVIS VISION — Real on-device CameraX + MediaPipe ObjectDetector (EfficientDet-Lite0)
 * live camera intelligence screen with multi-object tracking, virtual monitoring zones,
 * neutral unusual-activity detection, encrypted event history, and voice control.
 */
public final class VisionActivity extends AppCompatActivity {
    public static final String EXTRA_VISION_COMMAND = "vision_command";
    private static final String MODEL_ASSET = "efficientdet_lite0.tflite";
    private static final int REQ_CAMERA = 5101;
    private static final int REQ_AUDIO = 5102;

    private final VisionConfig config = new VisionConfig();
    private final ObjectTracker tracker = new ObjectTracker();
    private final ActivityEngine activityEngine = new ActivityEngine();
    private final List<MonitoringZone> zones = new ArrayList<>();
    private final List<VisionEvent> recentTimeline = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean cameraBound = new AtomicBoolean(false);
    private final AtomicBoolean emergencyStopped = new AtomicBoolean(false);

    private VisionEventStore eventStore;
    private VisionVoice voice;
    private ExecutorService analysisExecutor;
    private ProcessCameraProvider cameraProvider;
    private ObjectDetector objectDetector;
    private SpeechRecognizer speechRecognizer;

    private PreviewView previewView;
    private VisionOverlayView overlayView;
    private TextView statusDotView;
    private TextView statusTextView;
    private TextView telemetryTextView;
    private TextView alertBannerView;
    private TextView objectsPanelView;
    private TextView timelinePanelView;
    private Button pauseBtn;
    private Button zoneBtn;
    private Button trailsBtn;
    private Button heatBtn;
    private Button micBtn;

    private List<TrackedObject> latestTracks = new ArrayList<>();
    private int lockedTrackId = -1;
    private boolean drawZoneMode = false;
    private int zoneCounter = 1;
    private long lastInferenceMs = 0L;
    private float measuredFps = 0f;
    private String delegateLabel = "CPU";
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        eventStore = new VisionEventStore(this);
        voice = new VisionVoice(this);
        analysisExecutor = Executors.newSingleThreadExecutor();

        buildHudUi();
        initObjectDetector();

        if (hasCameraPermission()) {
            startCamera();
        } else {
            updateStatusBadge("PERMISSION", "#F59E0B", "Camera permission required");
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }

        String incoming = getIntent() != null ? getIntent().getStringExtra(EXTRA_VISION_COMMAND) : null;
        if (incoming != null && !incoming.trim().isEmpty()) {
            mainHandler.postDelayed(() -> executeVoiceCommand(incoming), 900);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String incoming = intent != null ? intent.getStringExtra(EXTRA_VISION_COMMAND) : null;
        if (incoming != null && !incoming.trim().isEmpty()) {
            executeVoiceCommand(incoming);
        }
    }

    private void buildHudUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#040811"));

        // --- TOP STATUS BAR ---
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        topBar.setBackgroundColor(Color.parseColor("#071020"));

        Button backBtn = makeHudBtn("← HUD", "#1E293B", "#7DD3FC");
        backBtn.setOnClickListener(v -> {
            stopCameraImmediately();
            finish();
        });
        topBar.addView(backBtn);

        LinearLayout statusWrap = new LinearLayout(this);
        statusWrap.setOrientation(LinearLayout.HORIZONTAL);
        statusWrap.setGravity(Gravity.CENTER_VERTICAL);
        statusWrap.setPadding(dp(10), 0, dp(8), 0);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusWrap.setLayoutParams(swLp);

        statusDotView = new TextView(this);
        statusDotView.setText("● ");
        statusDotView.setTextSize(13f);
        statusDotView.setTextColor(Color.parseColor("#22C55E"));
        statusWrap.addView(statusDotView);

        LinearLayout titleStack = new LinearLayout(this);
        titleStack.setOrientation(LinearLayout.VERTICAL);
        statusTextView = new TextView(this);
        statusTextView.setText("JARVIS VISION · INITIALIZING");
        statusTextView.setTextColor(Color.parseColor("#E0F2FE"));
        statusTextView.setTextSize(12.5f);
        statusTextView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        telemetryTextView = new TextView(this);
        telemetryTextView.setText("On-device EfficientDet-Lite0 · Private local inference");
        telemetryTextView.setTextColor(Color.parseColor("#64748B"));
        telemetryTextView.setTextSize(10f);
        telemetryTextView.setTypeface(Typeface.MONOSPACE);
        titleStack.addView(statusTextView);
        titleStack.addView(telemetryTextView);
        statusWrap.addView(titleStack);
        topBar.addView(statusWrap);

        Button stopBtn = makeHudBtn("STOP CAM", "#7F1D1D", "#FECACA");
        stopBtn.setOnClickListener(v -> emergencyShutdown());
        topBar.addView(stopBtn);
        root.addView(topBar);

        // --- ALERT BANNER ---
        alertBannerView = new TextView(this);
        alertBannerView.setVisibility(View.GONE);
        alertBannerView.setBackgroundColor(Color.parseColor("#450A0A"));
        alertBannerView.setTextColor(Color.parseColor("#FECACA"));
        alertBannerView.setTextSize(12f);
        alertBannerView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        alertBannerView.setPadding(dp(12), dp(6), dp(12), dp(6));
        root.addView(alertBannerView);

        // --- MAIN SPLIT: LIVE CAMERA (CENTER) + OBJECT INFO PANEL (RIGHT) ---
        LinearLayout mainRow = new LinearLayout(this);
        mainRow.setOrientation(LinearLayout.HORIZONTAL);
        mainRow.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout cameraFrame = new FrameLayout(this);
        cameraFrame.setBackgroundColor(Color.BLACK);
        cameraFrame.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1.65f));

        previewView = new PreviewView(this);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        cameraFrame.addView(previewView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlayView = new VisionOverlayView(this);
        overlayView.setZoneDrawListener(rect -> {
            String name = "Zone " + (char) ('A' + ((zoneCounter - 1) % 26));
            String id = "z_" + (zoneCounter++);
            zones.add(new MonitoringZone(id, name, rect, true));
            drawZoneMode = false;
            overlayView.setDrawZoneMode(false);
            zoneBtn.setText("Zone+");
            pushAlert(new VisionEvent(id, System.currentTimeMillis(), "zone_created",
                name + " monitoring boundary armed.", 1f, name, "", rect, ""), false);
        });
        cameraFrame.addView(overlayView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mainRow.addView(cameraFrame);

        // Right-side spatial info panel
        ScrollView sideScroll = new ScrollView(this);
        sideScroll.setBackgroundColor(Color.parseColor("#060D1B"));
        sideScroll.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 0.95f));

        LinearLayout sidePanel = new LinearLayout(this);
        sidePanel.setOrientation(LinearLayout.VERTICAL);
        sidePanel.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView objHeader = new TextView(this);
        objHeader.setText("TRACKED OBJECTS");
        objHeader.setTextColor(Color.parseColor("#38BDF8"));
        objHeader.setTextSize(10.5f);
        objHeader.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sidePanel.addView(objHeader);

        objectsPanelView = new TextView(this);
        objectsPanelView.setText("No objects in view.");
        objectsPanelView.setTextColor(Color.parseColor("#CBD5E1"));
        objectsPanelView.setTextSize(10.5f);
        objectsPanelView.setTypeface(Typeface.MONOSPACE);
        objectsPanelView.setPadding(0, dp(4), 0, dp(12));
        sidePanel.addView(objectsPanelView);

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#1E293B"));
        divider.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        sidePanel.addView(divider);

        TextView tlHeader = new TextView(this);
        tlHeader.setText("EVENT TIMELINE");
        tlHeader.setTextColor(Color.parseColor("#38BDF8"));
        tlHeader.setTextSize(10.5f);
        tlHeader.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tlHeader.setPadding(0, dp(10), 0, dp(4));
        sidePanel.addView(tlHeader);

        timelinePanelView = new TextView(this);
        timelinePanelView.setText("Monitoring armed. Events appear here.");
        timelinePanelView.setTextColor(Color.parseColor("#94A3B8"));
        timelinePanelView.setTextSize(10f);
        timelinePanelView.setTypeface(Typeface.MONOSPACE);
        sidePanel.addView(timelinePanelView);

        sideScroll.addView(sidePanel);
        mainRow.addView(sideScroll);
        root.addView(mainRow);

        // --- BOTTOM CONTROL STRIP ---
        android.widget.HorizontalScrollView ctrlScroll = new android.widget.HorizontalScrollView(this);
        ctrlScroll.setHorizontalScrollBarEnabled(false);
        ctrlScroll.setBackgroundColor(Color.parseColor("#071020"));

        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setPadding(dp(8), dp(8), dp(8), dp(10));

        Button flipBtn = makeHudBtn("Flip Cam", "#0F172A", "#E0F2FE");
        flipBtn.setOnClickListener(v -> {
            config.useFrontCamera = !config.useFrontCamera;
            tracker.reset();
            if (hasCameraPermission() && !emergencyStopped.get()) startCamera();
        });
        ctrlRow.addView(flipBtn);

        pauseBtn = makeHudBtn("Pause", "#0F172A", "#E0F2FE");
        pauseBtn.setOnClickListener(v -> togglePause());
        ctrlRow.addView(pauseBtn);

        zoneBtn = makeHudBtn("Zone+", "#0F172A", "#38BDF8");
        zoneBtn.setOnClickListener(v -> {
            drawZoneMode = !drawZoneMode;
            overlayView.setDrawZoneMode(drawZoneMode);
            zoneBtn.setText(drawZoneMode ? "Draw..." : "Zone+");
            if (drawZoneMode) Toast.makeText(this, "Drag on camera feed to create a restricted zone.", Toast.LENGTH_SHORT).show();
        });
        ctrlRow.addView(zoneBtn);

        Button clearZoneBtn = makeHudBtn("Clear Zones", "#0F172A", "#FCA5A5");
        clearZoneBtn.setOnClickListener(v -> {
            zones.clear();
            overlayView.invalidate();
            Toast.makeText(this, "Zones cleared.", Toast.LENGTH_SHORT).show();
        });
        ctrlRow.addView(clearZoneBtn);

        trailsBtn = makeHudBtn("Trails: ON", "#083344", "#22D3EE");
        trailsBtn.setOnClickListener(v -> {
            config.showTrails = !config.showTrails;
            trailsBtn.setText(config.showTrails ? "Trails: ON" : "Trails: OFF");
        });
        ctrlRow.addView(trailsBtn);

        heatBtn = makeHudBtn("Heatmap: OFF", "#0F172A", "#CBD5E1");
        heatBtn.setOnClickListener(v -> {
            config.showHeatmap = !config.showHeatmap;
            heatBtn.setText(config.showHeatmap ? "Heatmap: ON" : "Heatmap: OFF");
        });
        ctrlRow.addView(heatBtn);

        micBtn = makeHudBtn("Voice Cmd", "#0C4A6E", "#7DD3FC");
        micBtn.setOnClickListener(v -> listenForVoiceCommand());
        ctrlRow.addView(micBtn);

        Button histBtn = makeHudBtn("History", "#0F172A", "#E0F2FE");
        histBtn.setOnClickListener(v -> showHistoryDialog());
        ctrlRow.addView(histBtn);

        Button cfgBtn = makeHudBtn("Settings", "#0F172A", "#E0F2FE");
        cfgBtn.setOnClickListener(v -> showSettingsDialog());
        ctrlRow.addView(cfgBtn);

        ctrlScroll.addView(ctrlRow);
        root.addView(ctrlScroll);

        setContentView(root);
    }

    private Button makeHudBtn(String label, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(11f);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setTextColor(Color.parseColor(fgHex));
        b.setPadding(dp(11), dp(6), dp(11), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), Color.parseColor("#1E3A5F"));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void initObjectDetector() {
        try {
            if (objectDetector != null) {
                objectDetector.close();
                objectDetector = null;
            }
            Delegate delegate = config.useGpu ? Delegate.GPU : Delegate.CPU;
            BaseOptions baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .setDelegate(delegate)
                .build();
            ObjectDetector.ObjectDetectorOptions options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setScoreThreshold(config.confidenceThreshold())
                .setMaxResults(12)
                .build();
            objectDetector = ObjectDetector.createFromOptions(this, options);
            delegateLabel = config.useGpu ? "GPU" : "CPU";
        } catch (Throwable gpuOrInitErr) {
            if (config.useGpu) {
                config.useGpu = false;
                initObjectDetector();
                return;
            }
            updateStatusBadge("MODEL ERR", "#EF4444", "Detector unavailable: " + gpuOrInitErr.getMessage());
        }
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void startCamera() {
        emergencyStopped.set(false);
        try {
            ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
            future.addListener(() -> {
                try {
                    cameraProvider = future.get();
                    bindCameraUseCases();
                } catch (Throwable e) {
                    updateStatusBadge("CAM ERR", "#EF4444", "Camera init failed: " + e.getMessage());
                }
            }, ContextCompat.getMainExecutor(this));
        } catch (Throwable e) {
            updateStatusBadge("CAM ERR", "#EF4444", "Camera error: " + e.getMessage());
        }
    }

    private void bindCameraUseCases() {
        if (cameraProvider == null || !hasCameraPermission() || emergencyStopped.get()) return;
        try {
            cameraProvider.unbindAll();
        } catch (Throwable ignored) {
        }

        Preview preview = new Preview.Builder().build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());

        Size targetSize = config.resolutionMode == 0 ? new Size(640, 480)
            : config.resolutionMode == 2 ? new Size(1920, 1080) : new Size(1280, 720);

        ImageAnalysis analysis = new ImageAnalysis.Builder()
            .setTargetResolution(targetSize)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build();

        analysis.setAnalyzer(analysisExecutor, this::analyzeFrame);

        CameraSelector selector = config.useFrontCamera
            ? CameraSelector.DEFAULT_FRONT_CAMERA
            : CameraSelector.DEFAULT_BACK_CAMERA;

        try {
            cameraProvider.bindToLifecycle(this, selector, preview, analysis);
            cameraBound.set(true);
            paused.set(false);
            pauseBtn.setText("Pause");
            updateStatusBadge("CAMERA ACTIVE", "#22C55E",
                (config.useFrontCamera ? "Front" : "Rear") + " · On-device · " + delegateLabel);
        } catch (Throwable e) {
            cameraBound.set(false);
            updateStatusBadge("BIND ERR", "#EF4444", e.getMessage());
        }
    }

    private void analyzeFrame(@NonNull ImageProxy imageProxy) {
        try {
            if (paused.get() || emergencyStopped.get() || objectDetector == null) {
                return;
            }
            long now = System.currentTimeMillis();
            int effectiveFps = computeThrottledFps();
            long minIntervalMs = 1000L / Math.max(1, effectiveFps);
            if ((now - lastInferenceMs) < minIntervalMs) {
                return;
            }
            long dt = lastInferenceMs > 0 ? (now - lastInferenceMs) : minIntervalMs;
            lastInferenceMs = now;
            measuredFps = measuredFps == 0f ? (1000f / Math.max(1, dt)) : (measuredFps * 0.7f + (1000f / Math.max(1, dt)) * 0.3f);

            Bitmap rawBmp = imageProxy.toBitmap();
            int rot = imageProxy.getImageInfo().getRotationDegrees();
            Bitmap frameBmp = rotateAndMirror(rawBmp, rot, config.useFrontCamera);
            if (frameBmp != rawBmp) rawBmp.recycle();

            // Real frame obstruction check (luminance mean + variance)
            VisionEvent obsEvent = activityEngine.checkObstruction(frameBmp, now, config);
            if (obsEvent != null) {
                handleVisionEvent(obsEvent, frameBmp);
            }

            // Real MediaPipe EfficientDet-Lite0 inference
            MPImage mpImage = new BitmapImageBuilder(frameBmp).build();
            ObjectDetectorResult result = objectDetector.detect(mpImage);

            List<DetectionBox> dets = new ArrayList<>();
            float fw = Math.max(1f, frameBmp.getWidth());
            float fh = Math.max(1f, frameBmp.getHeight());
            float certainTh = config.certainThreshold();

            if (result != null && result.detections() != null) {
                for (Detection d : result.detections()) {
                    if (d.categories().isEmpty()) continue;
                    Category top = d.categories().get(0);
                    RectF b = d.boundingBox();
                    RectF norm = new RectF(
                        Math.max(0f, Math.min(1f, b.left / fw)),
                        Math.max(0f, Math.min(1f, b.top / fh)),
                        Math.max(0f, Math.min(1f, b.right / fw)),
                        Math.max(0f, Math.min(1f, b.bottom / fh))
                    );
                    dets.add(new DetectionBox(top.categoryName(), top.score(), norm, certainTh));
                }
            }

            UpdateResult upd = tracker.update(dets, zones, now);
            List<VisionEvent> events = activityEngine.evaluate(upd, zones, now, config);
            for (VisionEvent ev : events) {
                handleVisionEvent(ev, frameBmp);
            }

            final List<TrackedObject> tracksSnap = new ArrayList<>(upd.activeTracks);
            final float[][] heatSnap = config.showHeatmap ? tracker.getHeatmapSnapshot() : null;
            final int bat = getBatteryPercent();
            final String thermal = getThermalLabel();
            frameBmp.recycle();

            mainHandler.post(() -> {
                if (emergencyStopped.get()) return;
                latestTracks = tracksSnap;
                overlayView.updateState(tracksSnap, zones, heatSnap, config.showTrails, config.showHeatmap, !paused.get());
                telemetryTextView.setText(String.format(Locale.ROOT,
                    "%.1f/%dfps · %s · %d obj · Bat %d%% · %s",
                    measuredFps, effectiveFps, delegateLabel, tracksSnap.size(), bat, thermal));
                renderObjectsPanel(tracksSnap, now);
            });
        } catch (Exception ignored) {
        } finally {
            imageProxy.close();
        }
    }

    private void handleVisionEvent(VisionEvent ev, Bitmap frameBmp) {
        String snapName = "";
        if (config.saveSnapshots && frameBmp != null && !frameBmp.isRecycled()
            && ("zone_entry".equals(ev.category) || "camera_obstruction".equals(ev.category) || "prolonged_presence".equals(ev.category))) {
            snapName = eventStore.saveEncryptedSnapshot(frameBmp, ev.id);
        }
        VisionEvent stored = snapName.isEmpty() ? ev : new VisionEvent(
            ev.id, ev.timestampMs, ev.category, ev.message, ev.confidence, ev.zoneName, ev.trackTag, ev.box, snapName);
        eventStore.append(stored, config.retentionDays);

        boolean speakIt = config.voiceAlerts
            && ("zone_entry".equals(ev.category) || "camera_obstruction".equals(ev.category) || "prolonged_presence".equals(ev.category));
        mainHandler.post(() -> pushAlert(stored, speakIt));
    }

    private void pushAlert(VisionEvent ev, boolean speakIt) {
        recentTimeline.add(0, ev);
        while (recentTimeline.size() > 14) recentTimeline.remove(recentTimeline.size() - 1);

        if ("zone_entry".equals(ev.category) || "camera_obstruction".equals(ev.category) || "prolonged_presence".equals(ev.category)) {
            alertBannerView.setText("⚠ " + ev.message);
            alertBannerView.setVisibility(View.VISIBLE);
            overlayView.triggerAlertFlash();
            mainHandler.postDelayed(() -> {
                if (alertBannerView != null) alertBannerView.setVisibility(View.GONE);
            }, 4500);
        }
        if (speakIt) {
            voice.speak(ev.message);
        }
        renderTimelinePanel();
    }

    private void renderObjectsPanel(List<TrackedObject> tracks, long nowMs) {
        if (tracks.isEmpty()) {
            objectsPanelView.setText("No objects in view.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (TrackedObject t : tracks) {
            long dwell = Math.max(0L, (nowMs - t.firstSeenMs) / 1000L);
            sb.append(t.id == lockedTrackId ? "▸ " : "• ")
              .append(t.tag()).append(" ").append(t.label.toUpperCase(Locale.ROOT)).append("\n")
              .append(String.format(Locale.ROOT, "  %.0f%%%s · %s · %.2fu/s · %ds\n",
                  t.score * 100f, t.uncertain ? " (uncertain)" : "", t.direction, t.speedPerSec, dwell));
        }
        objectsPanelView.setText(sb.toString().trim());
    }

    private void renderTimelinePanel() {
        if (recentTimeline.isEmpty()) {
            timelinePanelView.setText("No events recorded yet.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (VisionEvent ev : recentTimeline) {
            sb.append("[").append(timeFmt.format(new Date(ev.timestampMs))).append("] ")
              .append(ev.message).append("\n");
        }
        timelinePanelView.setText(sb.toString().trim());
    }

    private void togglePause() {
        boolean next = !paused.get();
        paused.set(next);
        pauseBtn.setText(next ? "Resume" : "Pause");
        overlayView.updateState(latestTracks, zones, null, config.showTrails, config.showHeatmap, !next);
        updateStatusBadge(next ? "PAUSED" : "CAMERA ACTIVE", next ? "#F59E0B" : "#22C55E",
            next ? "Inference paused (camera preview live)" : (config.useFrontCamera ? "Front" : "Rear") + " · On-device · " + delegateLabel);
    }

    private void stopCameraImmediately() {
        cameraBound.set(false);
        paused.set(true);
        if (cameraProvider != null) {
            try {
                cameraProvider.unbindAll();
            } catch (Exception ignored) {
            }
        }
        overlayView.updateState(new ArrayList<>(), zones, null, false, false, false);
        voice.stop();
    }

    private void emergencyShutdown() {
        emergencyStopped.set(true);
        stopCameraImmediately();
        tracker.reset();
        activityEngine.reset();
        updateStatusBadge("EMERGENCY STOP", "#EF4444", "Camera disconnected & monitoring halted");
        Toast.makeText(this, "Emergency camera shutdown executed.", Toast.LENGTH_LONG).show();
        voice.speak("Camera monitoring terminated immediately, sir.");
    }

    private void updateStatusBadge(String title, String hexColor, String sub) {
        statusTextView.setText("JARVIS VISION · " + title);
        statusDotView.setTextColor(Color.parseColor(hexColor));
        if (sub != null) telemetryTextView.setText(sub);
    }

    private int computeThrottledFps() {
        int fps = config.targetFps;
        int bat = getBatteryPercent();
        if (bat > 0 && bat <= 15) fps = Math.min(fps, 3);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE) {
                    fps = Math.min(fps, 3);
                }
            } catch (Exception ignored) {
            }
        }
        return fps;
    }

    private int getBatteryPercent() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            return bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private String getThermalLabel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "Therm OK";
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return "Therm OK";
            int st = pm.getCurrentThermalStatus();
            if (st >= PowerManager.THERMAL_STATUS_SEVERE) return "THERM HOT";
            if (st >= PowerManager.THERMAL_STATUS_MODERATE) return "THERM WARM";
            return "Therm OK";
        } catch (Exception e) {
            return "Therm OK";
        }
    }

    private static Bitmap rotateAndMirror(Bitmap src, int degrees, boolean mirrorX) {
        if (degrees == 0 && !mirrorX) return src;
        Matrix m = new Matrix();
        if (degrees != 0) m.postRotate(degrees);
        if (mirrorX) m.postScale(-1f, 1f);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }

    // --- Voice Command Integration ---
    private void listenForVoiceCommand() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition unavailable.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle p) { micBtn.setText("Listening..."); }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float r) {}
                @Override public void onBufferReceived(byte[] b) {}
                @Override public void onEndOfSpeech() { micBtn.setText("Voice Cmd"); }
                @Override public void onError(int e) { micBtn.setText("Voice Cmd"); }
                @Override public void onResults(Bundle results) {
                    micBtn.setText("Voice Cmd");
                    ArrayList<String> m = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (m != null && !m.isEmpty()) executeVoiceCommand(m.get(0));
                }
                @Override public void onPartialResults(Bundle b) {}
                @Override public void onEvent(int t, Bundle b) {}
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
        speechRecognizer.startListening(i);
    }

    public void executeVoiceCommand(String raw) {
        String cmd = raw == null ? "" : raw.toLowerCase(Locale.ROOT).trim();
        if (cmd.contains("stop camera") || cmd.contains("stop monitoring") || cmd.contains("shutdown camera") || cmd.contains("close vision")) {
            emergencyShutdown();
            return;
        }
        if (cmd.contains("track") && (cmd.contains("vehicle") || cmd.contains("car") || cmd.contains("truck") || cmd.contains("bike") || cmd.contains("motorcycle"))) {
            for (TrackedObject t : latestTracks) {
                if (t.isVehicle()) {
                    lockedTrackId = t.id;
                    overlayView.setLockedTrackId(lockedTrackId);
                    String msg = String.format(Locale.ROOT, "Tracking %s %s, moving %s, sir.", t.label, t.tag(), t.direction);
                    voice.speak(msg);
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            voice.speak("No moving vehicle is currently detected in view, sir.");
            return;
        }
        if (cmd.contains("alert") && cmd.contains("zone")) {
            if (zones.isEmpty()) {
                zones.add(new MonitoringZone("z_auto", "Zone A", new RectF(0.22f, 0.25f, 0.78f, 0.78f), true));
            }
            config.voiceAlerts = true;
            voice.speak("Zone monitoring alert is armed, sir. I will inform you when an object enters Zone A.");
            return;
        }
        if (cmd.contains("analyze") || cmd.contains("what do you see") || cmd.contains("what is happening") || cmd.contains("explain")) {
            if (latestTracks.isEmpty()) {
                voice.speak("The camera view is currently clear with no confirmed objects detected, sir.");
                return;
            }
            StringBuilder summary = new StringBuilder("Currently visible, sir: ");
            int limit = Math.min(4, latestTracks.size());
            for (int i = 0; i < limit; i++) {
                TrackedObject t = latestTracks.get(i);
                summary.append(t.label).append(t.uncertain ? " (uncertain)" : "")
                    .append(" heading ").append(t.direction.toLowerCase(Locale.ROOT));
                if (i < limit - 1) summary.append(", ");
            }
            summary.append(".");
            if (!recentTimeline.isEmpty()) {
                summary.append(" Most recent event: ").append(recentTimeline.get(0).message);
            }
            voice.speak(summary.toString());
            Toast.makeText(this, summary.toString(), Toast.LENGTH_LONG).show();
            return;
        }
        if (cmd.contains("activate") || cmd.contains("resume") || cmd.contains("start camera")) {
            if (hasCameraPermission()) startCamera();
            else requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            voice.speak("Vision monitoring active, sir.");
        }
    }

    // --- Encrypted Event History Dialog ---
    private void showHistoryDialog() {
        List<VisionEvent> all = eventStore.loadAll(config.retentionDays);
        SimpleDateFormat fullFmt = new SimpleDateFormat("MMM dd HH:mm:ss", Locale.US);
        String[] rows = new String[Math.max(1, all.size())];
        if (all.isEmpty()) {
            rows[0] = "No encrypted events recorded yet.";
        } else {
            for (int i = 0; i < all.size(); i++) {
                VisionEvent ev = all.get(i);
                rows[i] = String.format(Locale.ROOT, "[%s] %s\n%s (%.0f%%)%s",
                    fullFmt.format(new Date(ev.timestampMs)),
                    ev.category,
                    ev.message,
                    ev.confidence * 100f,
                    ev.snapshotFile.isEmpty() ? "" : " · [encrypted snap]");
            }
        }
        new AlertDialog.Builder(this)
            .setTitle("Encrypted Vision History (" + all.size() + ")")
            .setItems(rows, (dialog, which) -> {
                if (all.isEmpty()) return;
                VisionEvent target = all.get(which);
                new AlertDialog.Builder(this)
                    .setTitle(target.category)
                    .setMessage(target.message + "\nConfidence: " + Math.round(target.confidence * 100) + "%")
                    .setPositiveButton("Delete", (d2, w2) -> {
                        eventStore.deleteEvent(target.id, config.retentionDays);
                        Toast.makeText(this, "Event deleted.", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Close", null)
                    .show();
            })
            .setNeutralButton("Export JSON", (d, w) -> {
                String json = eventStore.exportJson(config.retentionDays);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("application/json");
                send.putExtra(Intent.EXTRA_SUBJECT, "JARVIS Vision Event History");
                send.putExtra(Intent.EXTRA_TEXT, json);
                startActivity(Intent.createChooser(send, "Export Vision History"));
            })
            .setNegativeButton("Clear All", (d, w) -> {
                eventStore.clearAll();
                recentTimeline.clear();
                renderTimelinePanel();
                Toast.makeText(this, "Encrypted vault cleared.", Toast.LENGTH_SHORT).show();
            })
            .setPositiveButton("Done", null)
            .show();
    }

    // --- Settings Dialog ---
    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView sensLbl = new TextView(this);
        sensLbl.setText("Alert Sensitivity (Low / Med / High): " + (config.sensitivity == 0 ? "Low" : config.sensitivity == 2 ? "High" : "Medium"));
        box.addView(sensLbl);
        SeekBar sensSeek = new SeekBar(this);
        sensSeek.setMax(2);
        sensSeek.setProgress(config.sensitivity);
        sensSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean f) {
                sensLbl.setText("Alert Sensitivity: " + (p == 0 ? "Low" : p == 2 ? "High" : "Medium"));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        box.addView(sensSeek);

        TextView fpsLbl = new TextView(this);
        fpsLbl.setText("Target Analysis FPS: " + config.targetFps);
        box.addView(fpsLbl);
        SeekBar fpsSeek = new SeekBar(this);
        fpsSeek.setMax(12);
        fpsSeek.setProgress(Math.max(0, config.targetFps - 3));
        fpsSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean f) {
                fpsLbl.setText("Target Analysis FPS: " + (p + 3));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        box.addView(fpsSeek);

        Spinner resSpinner = new Spinner(this);
        resSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
            new String[]{"480p (Battery Saver)", "720p (Balanced)", "1080p (Sharpest)"}));
        resSpinner.setSelection(config.resolutionMode);
        box.addView(resSpinner);

        Spinner retSpinner = new Spinner(this);
        retSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Retention: 1 day", "Retention: 7 days", "Retention: 30 days"}));
        retSpinner.setSelection(config.retentionDays == 1 ? 0 : config.retentionDays == 30 ? 2 : 1);
        box.addView(retSpinner);

        CheckBox voiceCb = new CheckBox(this);
        voiceCb.setText("Voice announcements (British JARVIS)");
        voiceCb.setChecked(config.voiceAlerts);
        box.addView(voiceCb);

        CheckBox gpuCb = new CheckBox(this);
        gpuCb.setText("Prefer GPU acceleration (auto CPU fallback)");
        gpuCb.setChecked(config.useGpu);
        box.addView(gpuCb);

        CheckBox snapCb = new CheckBox(this);
        snapCb.setText("Save encrypted event snapshots locally (OFF by default)");
        snapCb.setChecked(config.saveSnapshots);
        box.addView(snapCb);

        new AlertDialog.Builder(this)
            .setTitle("JARVIS Vision Settings")
            .setView(box)
            .setPositiveButton("Apply", (d, w) -> {
                config.sensitivity = sensSeek.getProgress();
                config.targetFps = fpsSeek.getProgress() + 3;
                config.resolutionMode = resSpinner.getSelectedItemPosition();
                int rPos = retSpinner.getSelectedItemPosition();
                config.retentionDays = rPos == 0 ? 1 : rPos == 2 ? 30 : 7;
                config.voiceAlerts = voiceCb.isChecked();
                config.useGpu = gpuCb.isChecked();
                config.saveSnapshots = snapCb.isChecked();
                initObjectDetector();
                if (hasCameraPermission() && !emergencyStopped.get()) bindCameraUseCases();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                updateStatusBadge("DENIED", "#EF4444", "Camera permission denied — vision remains off");
                Toast.makeText(this, "Camera permission is required for JARVIS Vision.", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_AUDIO && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            listenForVoiceCommand();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!cameraBound.get() && hasCameraPermission() && !emergencyStopped.get()) {
            startCamera();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Privacy guarantee: release camera immediately whenever screen leaves foreground
        if (!paused.get()) {
            stopCameraImmediately();
        }
    }

    @Override
    protected void onDestroy() {
        stopCameraImmediately();
        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
        if (objectDetector != null) {
            objectDetector.close();
            objectDetector = null;
        }
        if (analysisExecutor != null) {
            analysisExecutor.shutdownNow();
        }
        if (voice != null) {
            voice.shutdown();
        }
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
