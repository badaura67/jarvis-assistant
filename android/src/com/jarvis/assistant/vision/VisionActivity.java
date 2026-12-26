package com.jarvis.assistant.vision;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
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
import android.text.TextUtils;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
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
import com.jarvis.assistant.vision.VisionHudDrawables.ArcReactorView;
import com.jarvis.assistant.vision.VisionHudDrawables.ShieldStatusIconView;
import com.jarvis.assistant.vision.VisionHudDrawables.WaveformView;
import com.jarvis.assistant.vision.VisionModels.DetectionBox;
import com.jarvis.assistant.vision.VisionModels.MonitoringZone;
import com.jarvis.assistant.vision.VisionModels.TrackedObject;
import com.jarvis.assistant.vision.VisionModels.VisionConfig;
import com.jarvis.assistant.vision.VisionModels.VisionEvent;
import com.jarvis.assistant.vision.VisionSceneQA.QaResult;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JARVIS VISION v2.5 — Immersive Fullscreen Floating HUD + ASK JARVIS Live Frame Intelligence.
 *
 * - 100% fullscreen CameraX live preview (aspect-ratio preserved, zero split-screen).
 * - Real on-device MediaPipe ObjectDetector (EfficientDet-Lite0) with FILL_CENTER box alignment.
 * - Floating translucent dark-glass HUD panels (independently collapsible + hideable):
 *   * Right: TRACKED OBJECTS (real live thumbnails, IDs, confidence %, status, speed, arrow) & RECENT EVENTS
 *   * Left: OBJECTS DETECTED breakdown & live scanning indicator
 * - Floating bottom dock: Cam Settings, HUD Toggle, Stop Vision, glowing ASK JARVIS pill + Mic, Status Shield.
 * - Floating ASK JARVIS conversation panel right over the live camera (type or speak, live frame QA).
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
    private final AtomicBoolean isListeningVoice = new AtomicBoolean(false);
    private final AtomicBoolean isAnalyzingQuestion = new AtomicBoolean(false);
    private final Object frameLock = new Object();

    private Bitmap latestFrameForQa = null;
    private final Map<Integer, Bitmap> thumbCache = new HashMap<>();

    private VisionEventStore eventStore;
    private VisionVoice voice;
    private VisionSceneQA sceneQA;
    private ExecutorService analysisExecutor;
    private ExecutorService qaExecutor;
    private ProcessCameraProvider cameraProvider;
    private ObjectDetector objectDetector;
    private SpeechRecognizer speechRecognizer;

    // Layer views
    private PreviewView previewView;
    private VisionOverlayView overlayView;
    private View hudChromeContainer;
    private View topBar;
    private LinearLayout leftDock;
    private LinearLayout rightDock;
    private LinearLayout bottomDock;

    // Top bar telemetry
    private ArcReactorView reactorView;
    private TextView liveDotView;
    private TextView liveStatusView;
    private TextView clockBatteryView;

    // Left glass cards
    private LinearLayout countBody;
    private TextView totalCountView;
    private TextView categoryBreakdownView;
    private View scanBarCard;
    private ProgressBar scanProgress;

    // Right glass cards
    private LinearLayout trackedBody;
    private LinearLayout trackedItemsList;
    private LinearLayout eventsBody;
    private LinearLayout eventsItemsList;

    // Bottom dock & shield
    private TextView hudToggleLabel;
    private WaveformView dockWaveform;
    private TextView askPillSubtitle;
    private LinearLayout shieldCard;
    private ShieldStatusIconView shieldIcon;
    private TextView shieldTextView;
    private TextView alertBannerView;

    // Floating ASK JARVIS chat panel
    private LinearLayout askPanel;
    private TextView askStatusPill;
    private ScrollView askChatScroll;
    private LinearLayout askChatMessages;
    private EditText askInput;
    private TextView askMicBtn;

    // State
    private List<TrackedObject> latestTracks = new ArrayList<>();
    private int lockedTrackId = -1;
    private boolean drawZoneMode = false;
    private boolean hudVisible = true;
    private boolean askPanelOpen = false;
    private boolean countCollapsed = false;
    private boolean trackedCollapsed = false;
    private boolean eventsCollapsed = false;
    private boolean routeMicToAsk = false;
    private boolean hasActiveAlert = false;
    private int zoneCounter = 1;
    private long lastInferenceMs = 0L;
    private float measuredFps = 0f;
    private String delegateLabel = "CPU";
    private int activeFrameW = 0;
    private int activeFrameH = 0;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("hh:mm a", Locale.US);

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateClockAndBattery();
            mainHandler.postDelayed(this, 15_000L);
        }
    };

    private final Runnable clearAlertBanner = () -> {
        if (alertBannerView != null) {
            alertBannerView.animate().alpha(0f).setDuration(250).withEndAction(() -> alertBannerView.setVisibility(View.GONE)).start();
        }
        hasActiveAlert = false;
        updateShieldBadge(false, "NO UNUSUAL\nACTIVITY");
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        applyImmersiveBars();

        eventStore = new VisionEventStore(this);
        voice = new VisionVoice(this);
        sceneQA = new VisionSceneQA(this);
        analysisExecutor = Executors.newSingleThreadExecutor();
        qaExecutor = Executors.newSingleThreadExecutor();

        buildFullscreenHud();
        initObjectDetector();
        mainHandler.post(clockTicker);

        if (hasCameraPermission()) {
            startCamera();
        } else {
            updateLivePill("PERMISSION", "#F59E0B", "Camera permission required");
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }

        String incoming = getIntent() != null ? getIntent().getStringExtra(EXTRA_VISION_COMMAND) : null;
        if (incoming != null && !incoming.trim().isEmpty()) {
            mainHandler.postDelayed(() -> executeVoiceCommand(incoming), 850);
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

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveSizing();
    }

    private void applyImmersiveBars() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.argb(110, 4, 8, 17));
    }

    // ---------------------------------------------------------------------------------------------
    // UI CONSTRUCTION — 100% FULLSCREEN CAMERA + FLOATING GLASS HUD
    // ---------------------------------------------------------------------------------------------
    private void buildFullscreenHud() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // LAYER 0: Fullscreen live CameraX preview (aspect ratio preserved via FILL_CENTER)
        previewView = new PreviewView(this);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        root.addView(previewView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // LAYER 0.5: Subtle dark top & bottom readability gradients
        View topScrim = new View(this);
        topScrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.argb(175, 2, 6, 16), Color.argb(70, 2, 6, 16), Color.TRANSPARENT}));
        FrameLayout.LayoutParams topScrimLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(115), Gravity.TOP);
        root.addView(topScrim, topScrimLp);

        View botScrim = new View(this);
        botScrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            new int[]{Color.argb(200, 2, 6, 16), Color.argb(90, 2, 6, 16), Color.TRANSPARENT}));
        FrameLayout.LayoutParams botScrimLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(135), Gravity.BOTTOM);
        root.addView(botScrim, botScrimLp);

        // LAYER 1: Fullscreen detection bounding boxes, tracking lines, zones & heatmap
        overlayView = new VisionOverlayView(this);
        overlayView.setZoneDrawListener(rect -> {
            String name = "Zone " + (char) ('A' + ((zoneCounter - 1) % 26));
            String id = "z_" + (zoneCounter++);
            zones.add(new MonitoringZone(id, name, rect, true));
            drawZoneMode = false;
            overlayView.setDrawZoneMode(false);
            pushAlert(new VisionEvent(id, System.currentTimeMillis(), "zone_created",
                name + " restricted boundary armed.", 1f, name, "", rect, ""), false);
        });
        root.addView(overlayView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // LAYER 2: Hideable floating HUD chrome (top bar, left counters, right tracked & events)
        FrameLayout hudLayer = new FrameLayout(this);
        hudChromeContainer = hudLayer;
        hudLayer.setFitsSystemWindows(true);

        topBar = buildTopFloatingBar();
        hudLayer.addView(topBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        alertBannerView = new TextView(this);
        alertBannerView.setVisibility(View.GONE);
        alertBannerView.setBackground(glassBg(Color.argb(215, 69, 10, 10), Color.parseColor("#EF4444"), 10, 1.5f));
        alertBannerView.setTextColor(Color.parseColor("#FECACA"));
        alertBannerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        alertBannerView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        alertBannerView.setPadding(dp(12), dp(6), dp(12), dp(6));
        alertBannerView.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams abLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        abLp.topMargin = dp(58);
        hudLayer.addView(alertBannerView, abLp);

        leftDock = buildLeftFloatingCards();
        FrameLayout.LayoutParams ldLp = new FrameLayout.LayoutParams(
            dp(138), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.TOP);
        ldLp.setMargins(dp(10), dp(64), 0, dp(88));
        hudLayer.addView(leftDock, ldLp);

        rightDock = buildRightFloatingPanels();
        FrameLayout.LayoutParams rdLp = new FrameLayout.LayoutParams(
            dp(186), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.TOP);
        rdLp.setMargins(0, dp(64), dp(10), dp(88));
        hudLayer.addView(rightDock, rdLp);

        root.addView(hudLayer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // LAYER 3: Bottom floating controls dock (always reachable even when info HUD is hidden)
        bottomDock = buildBottomFloatingDock();
        FrameLayout.LayoutParams bdLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        bdLp.setMargins(dp(10), 0, dp(10), dp(12));
        root.addView(bottomDock, bdLp);

        // LAYER 4: Floating ASK JARVIS conversation panel (smooth animated overlay above bottom dock)
        askPanel = buildAskJarvisPanel();
        askPanel.setVisibility(View.GONE);
        askPanel.setAlpha(0f);
        FrameLayout.LayoutParams apLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        apLp.setMargins(dp(12), dp(64), dp(12), dp(112));
        root.addView(askPanel, apLp);

        setContentView(root);
        applyResponsiveSizing();
        updateClockAndBattery();
        seedInitialAskMessage();
    }

    private View buildTopFloatingBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(8), dp(10), dp(6));

        // Left: Arc Reactor + Back + Branding
        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setBackground(glassBg(Color.argb(155, 10, 12, 18), Color.argb(120, 16, 185, 129), 18, 1f));
        brand.setPadding(dp(6), dp(4), dp(10), dp(4));
        brand.setOnClickListener(v -> {
            stopCameraImmediately();
            finish();
        });

        reactorView = new ArcReactorView(this);
        brand.addView(reactorView, new LinearLayout.LayoutParams(dp(28), dp(28)));

        LinearLayout brandText = new LinearLayout(this);
        brandText.setOrientation(LinearLayout.VERTICAL);
        brandText.setPadding(dp(7), 0, 0, 0);
        TextView title = new TextView(this);
        title.setText("J.A.R.V.I.S.");
        title.setTextColor(Color.parseColor("#F4F4F5"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        TextView sub = new TextView(this);
        sub.setText("VISION v2.5 · ← HUD");
        sub.setTextColor(Color.parseColor("#34D399"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.2f);
        sub.setTypeface(Typeface.MONOSPACE);
        brandText.addView(title);
        brandText.addView(sub);
        brand.addView(brandText);
        bar.addView(brand);

        // Center spacer + LIVE pill
        FrameLayout mid = new FrameLayout(this);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mid.setLayoutParams(midLp);

        LinearLayout livePill = new LinearLayout(this);
        livePill.setOrientation(LinearLayout.HORIZONTAL);
        livePill.setGravity(Gravity.CENTER_VERTICAL);
        livePill.setBackground(glassBg(Color.argb(175, 10, 12, 18), Color.argb(130, 16, 185, 129), 20, 1f));
        livePill.setPadding(dp(10), dp(4), dp(10), dp(4));

        liveDotView = new TextView(this);
        liveDotView.setText("● ");
        liveDotView.setTextColor(Color.parseColor("#22C55E"));
        liveDotView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        livePill.addView(liveDotView);

        liveStatusView = new TextView(this);
        liveStatusView.setText("INIT · ON-DEVICE");
        liveStatusView.setTextColor(Color.parseColor("#F4F4F5"));
        liveStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        liveStatusView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        liveStatusView.setSingleLine(true);
        liveStatusView.setEllipsize(TextUtils.TruncateAt.END);
        livePill.addView(liveStatusView);

        mid.addView(livePill, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        bar.addView(mid);

        // Right: Battery + Clock pill
        clockBatteryView = new TextView(this);
        clockBatteryView.setText("--% · --:--");
        clockBatteryView.setTextColor(Color.parseColor("#A7F3D0"));
        clockBatteryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        clockBatteryView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        clockBatteryView.setBackground(glassBg(Color.argb(155, 10, 12, 18), Color.argb(110, 52, 211, 153), 16, 1f));
        clockBatteryView.setPadding(dp(9), dp(5), dp(9), dp(5));
        bar.addView(clockBatteryView);

        return bar;
    }

    private LinearLayout buildLeftFloatingCards() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        // Card 1: Compact Scanning pulse
        scanBarCard = new LinearLayout(this);
        LinearLayout scanCard = (LinearLayout) scanBarCard;
        scanCard.setOrientation(LinearLayout.VERTICAL);
        scanCard.setBackground(glassBg(Color.argb(145, 10, 12, 18), Color.argb(120, 16, 185, 129), 12, 1f));
        scanCard.setPadding(dp(8), dp(6), dp(8), dp(7));
        TextView scanTitle = new TextView(this);
        scanTitle.setText("SCANNING...");
        scanTitle.setTextColor(Color.parseColor("#6EE7B7"));
        scanTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f);
        scanTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        scanCard.addView(scanTitle);
        scanProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        scanProgress.setIndeterminate(true);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        spLp.topMargin = dp(2);
        if (scanProgress.getIndeterminateDrawable() != null) {
            scanProgress.getIndeterminateDrawable().setColorFilter(Color.parseColor("#10B981"), android.graphics.PorterDuff.Mode.SRC_IN);
        }
        scanCard.addView(scanProgress, spLp);
        col.addView(scanCard, marginBottom(dp(7)));

        // Card 2: Collapsible OBJECTS DETECTED counter
        LinearLayout countCard = new LinearLayout(this);
        countCard.setOrientation(LinearLayout.VERTICAL);
        countCard.setBackground(glassBg(Color.argb(150, 10, 12, 18), Color.argb(135, 16, 185, 129), 12, 1.1f));
        countCard.setPadding(dp(8), dp(6), dp(8), dp(7));

        TextView header = makeCardHeader("OBJECTS ▾");
        countCard.addView(header);

        countBody = new LinearLayout(this);
        countBody.setOrientation(LinearLayout.HORIZONTAL);
        countBody.setGravity(Gravity.CENTER_VERTICAL);
        countBody.setPadding(0, dp(3), 0, 0);

        totalCountView = new TextView(this);
        totalCountView.setText("0");
        totalCountView.setTextColor(Color.parseColor("#10B981"));
        totalCountView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        totalCountView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        totalCountView.setPadding(0, 0, dp(8), 0);
        countBody.addView(totalCountView);

        categoryBreakdownView = new TextView(this);
        categoryBreakdownView.setText("Scanning...");
        categoryBreakdownView.setTextColor(Color.parseColor("#CBD5E1"));
        categoryBreakdownView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f);
        categoryBreakdownView.setTypeface(Typeface.MONOSPACE);
        countBody.addView(categoryBreakdownView);

        countCard.addView(countBody);
        header.setOnClickListener(v -> {
            countCollapsed = !countCollapsed;
            countBody.setVisibility(countCollapsed ? View.GONE : View.VISIBLE);
            header.setText(countCollapsed ? "OBJECTS ▸" : "OBJECTS ▾");
        });
        col.addView(countCard);

        return col;
    }

    private LinearLayout buildRightFloatingPanels() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        // Panel 1: Collapsible TRACKED OBJECTS with live cropped thumbnails
        LinearLayout trackedCard = new LinearLayout(this);
        trackedCard.setOrientation(LinearLayout.VERTICAL);
        trackedCard.setBackground(glassBg(Color.argb(155, 10, 12, 18), Color.argb(145, 16, 185, 129), 14, 1.2f));
        trackedCard.setPadding(dp(9), dp(7), dp(9), dp(8));

        TextView tHead = makeCardHeader("TRACKED OBJECTS ▾");
        trackedCard.addView(tHead);

        trackedBody = new LinearLayout(this);
        trackedBody.setOrientation(LinearLayout.VERTICAL);
        ScrollView tScroll = new ScrollView(this);
        tScroll.setVerticalScrollBarEnabled(false);
        trackedItemsList = new LinearLayout(this);
        trackedItemsList.setOrientation(LinearLayout.VERTICAL);
        trackedItemsList.setPadding(0, dp(4), 0, 0);
        TextView emptyObj = makeMutedText("No objects in view.");
        trackedItemsList.addView(emptyObj);
        tScroll.addView(trackedItemsList);
        trackedBody.addView(tScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        trackedCard.addView(trackedBody);

        tHead.setOnClickListener(v -> {
            trackedCollapsed = !trackedCollapsed;
            trackedBody.setVisibility(trackedCollapsed ? View.GONE : View.VISIBLE);
            tHead.setText(trackedCollapsed ? "TRACKED OBJECTS ▸" : "TRACKED OBJECTS ▾");
        });
        col.addView(trackedCard, marginBottom(dp(8)));

        // Panel 2: Collapsible RECENT EVENTS with color-coded timeline dots
        LinearLayout eventsCard = new LinearLayout(this);
        eventsCard.setOrientation(LinearLayout.VERTICAL);
        eventsCard.setBackground(glassBg(Color.argb(155, 10, 12, 18), Color.argb(135, 52, 211, 153), 14, 1.2f));
        eventsCard.setPadding(dp(9), dp(7), dp(9), dp(8));

        TextView eHead = makeCardHeader("RECENT EVENTS ▾");
        eventsCard.addView(eHead);

        eventsBody = new LinearLayout(this);
        eventsBody.setOrientation(LinearLayout.VERTICAL);
        eventsItemsList = new LinearLayout(this);
        eventsItemsList.setOrientation(LinearLayout.VERTICAL);
        eventsItemsList.setPadding(0, dp(4), 0, 0);
        eventsItemsList.addView(makeMutedText("Monitoring armed."));
        eventsBody.addView(eventsItemsList);
        eventsBody.setOnClickListener(v -> showHistoryDialog());
        eventsCard.addView(eventsBody);

        eHead.setOnClickListener(v -> {
            eventsCollapsed = !eventsCollapsed;
            eventsBody.setVisibility(eventsCollapsed ? View.GONE : View.VISIBLE);
            eHead.setText(eventsCollapsed ? "RECENT EVENTS ▸" : "RECENT EVENTS ▾");
        });
        col.addView(eventsCard);

        return col;
    }

    private LinearLayout buildBottomFloatingDock() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);

        // Always-visible compact options strip so no Vision control is hidden inside menus
        HorizontalScrollView optScroll = new HorizontalScrollView(this);
        optScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setPadding(dp(2), 0, dp(2), dp(6));

        optRow.addView(makeQuickOptionPill("Flip", v -> {
            config.useFrontCamera = !config.useFrontCamera;
            tracker.reset();
            if (hasCameraPermission() && !emergencyStopped.get()) startCamera();
        }));
        TextView pausePill = makeQuickOptionPill("Pause", v -> {
            togglePause();
            ((TextView) v).setText(paused.get() ? "Resume" : "Pause");
        });
        optRow.addView(pausePill);
        optRow.addView(makeQuickOptionPill("Zone+", v -> {
            drawZoneMode = !drawZoneMode;
            overlayView.setDrawZoneMode(drawZoneMode);
            ((TextView) v).setText(drawZoneMode ? "Drawing..." : "Zone+");
            if (drawZoneMode) Toast.makeText(this, "Drag on camera feed to draw a restricted zone.", Toast.LENGTH_SHORT).show();
        }));
        optRow.addView(makeQuickOptionPill("Clear Zones", v -> {
            zones.clear();
            overlayView.invalidate();
            Toast.makeText(this, "Zones cleared.", Toast.LENGTH_SHORT).show();
        }));
        optRow.addView(makeQuickOptionPill("Trails", v -> {
            config.showTrails = !config.showTrails;
            ((TextView) v).setText(config.showTrails ? "Trails: ON" : "Trails: OFF");
        }));
        optRow.addView(makeQuickOptionPill("Heatmap", v -> {
            config.showHeatmap = !config.showHeatmap;
            ((TextView) v).setText(config.showHeatmap ? "Heat: ON" : "Heat: OFF");
        }));
        optRow.addView(makeQuickOptionPill("History", v -> showHistoryDialog()));
        optRow.addView(makeQuickOptionPill("Settings", v -> showSettingsDialog()));
        optScroll.addView(optRow);
        outer.addView(optScroll);

        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);

        // Left corner minimal circular buttons: Settings, HUD Toggle, Stop Camera
        LinearLayout leftGroup = new LinearLayout(this);
        leftGroup.setOrientation(LinearLayout.HORIZONTAL);
        leftGroup.setGravity(Gravity.CENTER_VERTICAL);

        leftGroup.addView(makeRoundControl("⚙", "CAM", "#064E3B", "#6EE7B7", v -> showSettingsDialog()));
        View hudBtn = makeRoundControl("◉", "HUD", "#022C22", "#10B981", v -> toggleHudVisibility());
        hudToggleLabel = (TextView) ((LinearLayout) hudBtn).getChildAt(1);
        leftGroup.addView(hudBtn);
        leftGroup.addView(makeRoundControl("■", "STOP", "#450A0A", "#FCA5A5", v -> emergencyShutdown()));
        dock.addView(leftGroup);
        outer.addView(dock);

        // Center glowing ASK JARVIS pill + Mic button
        LinearLayout askPill = new LinearLayout(this);
        askPill.setOrientation(LinearLayout.HORIZONTAL);
        askPill.setGravity(Gravity.CENTER_VERTICAL);
        askPill.setBackground(glassBg(Color.argb(190, 14, 18, 22), Color.parseColor("#10B981"), 28, 1.8f));
        askPill.setPadding(dp(10), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        pillLp.setMargins(dp(8), 0, dp(8), 0);
        askPill.setLayoutParams(pillLp);

        dockWaveform = new WaveformView(this);
        askPill.addView(dockWaveform, new LinearLayout.LayoutParams(dp(34), dp(26)));

        LinearLayout askLabels = new LinearLayout(this);
        askLabels.setOrientation(LinearLayout.VERTICAL);
        askLabels.setGravity(Gravity.CENTER_VERTICAL);
        askLabels.setPadding(dp(6), 0, dp(4), 0);
        askLabels.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView askTitle = new TextView(this);
        askTitle.setText("ASK JARVIS");
        askTitle.setTextColor(Color.parseColor("#6EE7B7"));
        askTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        askTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        askTitle.setSingleLine(true);
        askPillSubtitle = new TextView(this);
        askPillSubtitle.setText("Ask about what you see...");
        askPillSubtitle.setTextColor(Color.parseColor("#A7F3D0"));
        askPillSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        askPillSubtitle.setSingleLine(true);
        askPillSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        askLabels.addView(askTitle);
        askLabels.addView(askPillSubtitle);
        askPill.addView(askLabels);
        askPill.setOnClickListener(v -> toggleAskPanel(!askPanelOpen));

        // Integrated circular Mic button inside ASK JARVIS pill
        TextView dockMic = new TextView(this);
        dockMic.setText("🎙");
        dockMic.setGravity(Gravity.CENTER);
        dockMic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        dockMic.setBackground(glassBg(Color.argb(215, 6, 78, 59), Color.parseColor("#34D399"), 22, 1.5f));
        dockMic.setOnClickListener(v -> {
            if (!askPanelOpen) toggleAskPanel(true);
            listenForVoiceCommand(true);
        });
        askPill.addView(dockMic, new LinearLayout.LayoutParams(dp(40), dp(40)));
        dock.addView(askPill);

        // Right corner status shield badge
        shieldCard = new LinearLayout(this);
        shieldCard.setOrientation(LinearLayout.HORIZONTAL);
        shieldCard.setGravity(Gravity.CENTER_VERTICAL);
        shieldCard.setBackground(glassBg(Color.argb(175, 5, 28, 20), Color.parseColor("#22C55E"), 12, 1.2f));
        shieldCard.setPadding(dp(8), dp(6), dp(8), dp(6));
        shieldCard.setOnClickListener(v -> showHistoryDialog());

        shieldIcon = new ShieldStatusIconView(this);
        shieldCard.addView(shieldIcon, new LinearLayout.LayoutParams(dp(22), dp(22)));

        shieldTextView = new TextView(this);
        shieldTextView.setText("NO UNUSUAL\nACTIVITY");
        shieldTextView.setTextColor(Color.parseColor("#86EFAC"));
        shieldTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.6f);
        shieldTextView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        shieldTextView.setPadding(dp(5), 0, 0, 0);
        shieldCard.addView(shieldTextView);
        dock.addView(shieldCard);

        return outer;
    }

    private TextView makeQuickOptionPill(String text, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#F4F4F5"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setBackground(glassBg(Color.argb(175, 14, 18, 22), Color.argb(135, 16, 185, 129), 14, 1f));
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(5);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout buildAskJarvisPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(glassBg(Color.argb(218, 10, 12, 18), Color.parseColor("#10B981"), 18, 1.5f));
        panel.setPadding(dp(12), dp(10), dp(12), dp(10));

        // Header row
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("ASK JARVIS · LIVE VISION");
        title.setTextColor(Color.parseColor("#6EE7B7"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(title);

        askStatusPill = new TextView(this);
        askStatusPill.setText(sceneQA.hasCloudVisionKey() ? "AI VISION READY" : "ON-DEVICE READY");
        askStatusPill.setTextColor(Color.parseColor("#4ADE80"));
        askStatusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f);
        askStatusPill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        askStatusPill.setBackground(glassBg(Color.argb(140, 6, 30, 24), Color.argb(140, 34, 197, 94), 10, 1f));
        askStatusPill.setPadding(dp(7), dp(2), dp(7), dp(2));
        hdr.addView(askStatusPill);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("  ✕");
        closeBtn.setTextColor(Color.parseColor("#94A3B8"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        closeBtn.setOnClickListener(v -> toggleAskPanel(false));
        hdr.addView(closeBtn);
        panel.addView(hdr);

        // Quick question chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, dp(7), 0, dp(6));
        String[] suggestions = {
            "What objects can you see?",
            "Is anyone moving?",
            "Which objects changed position?",
            "Did anything enter or leave?",
            "Is the television switched on?",
            "Describe everything happening"
        };
        for (String s : suggestions) {
            TextView c = new TextView(this);
            c.setText(s);
            c.setTextColor(Color.parseColor("#A7F3D0"));
            c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
            c.setBackground(glassBg(Color.argb(160, 14, 18, 22), Color.argb(120, 52, 211, 153), 14, 1f));
            c.setPadding(dp(9), dp(4), dp(9), dp(4));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(6);
            c.setLayoutParams(clp);
            c.setOnClickListener(v -> submitVisionQuestion(s));
            chips.addView(c);
        }
        chipScroll.addView(chips);
        panel.addView(chipScroll);

        // Scrollable floating chat messages
        askChatScroll = new ScrollView(this);
        askChatScroll.setVerticalScrollBarEnabled(true);
        askChatMessages = new LinearLayout(this);
        askChatMessages.setOrientation(LinearLayout.VERTICAL);
        askChatScroll.addView(askChatMessages);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(155));
        panel.addView(askChatScroll, scLp);

        // Input row (type + mic + send)
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.topMargin = dp(8);
        inputRow.setLayoutParams(irLp);

        askInput = new EditText(this);
        askInput.setHint("Ask about the live scene...");
        askInput.setHintTextColor(Color.parseColor("#64748B"));
        askInput.setTextColor(Color.parseColor("#F1F5F9"));
        askInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        askInput.setSingleLine(true);
        askInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        askInput.setBackground(glassBg(Color.argb(190, 10, 12, 18), Color.argb(120, 52, 211, 153), 14, 1f));
        askInput.setPadding(dp(11), dp(8), dp(11), dp(8));
        askInput.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        askInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                submitVisionQuestion(askInput.getText().toString());
                return true;
            }
            return false;
        });
        inputRow.addView(askInput);

        askMicBtn = new TextView(this);
        askMicBtn.setText("🎙");
        askMicBtn.setGravity(Gravity.CENTER);
        askMicBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        askMicBtn.setBackground(glassBg(Color.argb(200, 6, 78, 59), Color.parseColor("#34D399"), 14, 1f));
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(40), dp(38));
        mLp.leftMargin = dp(6);
        askMicBtn.setOnClickListener(v -> listenForVoiceCommand(true));
        inputRow.addView(askMicBtn, mLp);

        Button sendBtn = new Button(this);
        sendBtn.setText("SEND");
        sendBtn.setAllCaps(false);
        sendBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        sendBtn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sendBtn.setTextColor(Color.parseColor("#04101C"));
        sendBtn.setBackground(glassBg(Color.parseColor("#10B981"), Color.parseColor("#6EE7B7"), 14, 1f));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(dp(58), dp(38));
        sLp.leftMargin = dp(6);
        sendBtn.setOnClickListener(v -> submitVisionQuestion(askInput.getText().toString()));
        inputRow.addView(sendBtn, sLp);

        panel.addView(inputRow);
        return panel;
    }

    private void applyResponsiveSizing() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;

        if (leftDock != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) leftDock.getLayoutParams();
            lp.width = landscape ? dp(152) : Math.min(dp(122), (int) (screenW * 0.34f));
            lp.topMargin = landscape ? dp(54) : dp(62);
            leftDock.setLayoutParams(lp);
        }
        if (rightDock != null) {
            FrameLayout.LayoutParams rp = (FrameLayout.LayoutParams) rightDock.getLayoutParams();
            rp.width = landscape ? dp(215) : Math.min(dp(178), (int) (screenW * 0.48f));
            rp.topMargin = landscape ? dp(54) : dp(62);
            rightDock.setLayoutParams(rp);
        }
        if (askPanel != null) {
            FrameLayout.LayoutParams ap = (FrameLayout.LayoutParams) askPanel.getLayoutParams();
            ap.width = landscape ? Math.min(dp(540), (int) (screenW * 0.68f)) : ViewGroup.LayoutParams.MATCH_PARENT;
            askPanel.setLayoutParams(ap);
        }
        if (askChatScroll != null) {
            LinearLayout.LayoutParams sc = (LinearLayout.LayoutParams) askChatScroll.getLayoutParams();
            sc.height = landscape ? Math.min(dp(120), (int) (screenH * 0.32f)) : Math.min(dp(190), (int) (screenH * 0.27f));
            askChatScroll.setLayoutParams(sc);
        }
        if (shieldCard != null) {
            shieldCard.setVisibility(View.VISIBLE);
        }
    }

    private View makeRoundControl(String glyph, String caption, String bgHex, String fgHex, View.OnClickListener onClick) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.setPadding(dp(3), 0, dp(3), 0);
        wrap.setOnClickListener(onClick);

        TextView circle = new TextView(this);
        circle.setText(glyph);
        circle.setGravity(Gravity.CENTER);
        circle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        circle.setTextColor(Color.parseColor(fgHex));
        circle.setBackground(glassBg(Color.argb(190, Color.red(Color.parseColor(bgHex)),
            Color.green(Color.parseColor(bgHex)), Color.blue(Color.parseColor(bgHex))),
            Color.argb(180, Color.red(Color.parseColor(fgHex)),
                Color.green(Color.parseColor(fgHex)), Color.blue(Color.parseColor(fgHex))), 20, 1.2f));
        wrap.addView(circle, new LinearLayout.LayoutParams(dp(36), dp(36)));

        TextView lbl = new TextView(this);
        lbl.setText(caption);
        lbl.setTextColor(Color.parseColor("#CBD5E1"));
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.6f);
        lbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        lbl.setPadding(0, dp(2), 0, 0);
        wrap.addView(lbl);
        return wrap;
    }

    private TextView makeCardHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#34D399"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(3));
        return tv;
    }

    private TextView makeMutedText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.4f);
        tv.setTypeface(Typeface.MONOSPACE);
        return tv;
    }

    private GradientDrawable glassBg(int fillColor, int strokeColor, int radiusDp, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(Math.max(1, Math.round(strokeDp * getResources().getDisplayMetrics().density)), strokeColor);
        return d;
    }

    private LinearLayout.LayoutParams marginBottom(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = px;
        return lp;
    }

    // ---------------------------------------------------------------------------------------------
    // HUD TOGGLE & ASK JARVIS PANEL INTERACTION
    // ---------------------------------------------------------------------------------------------
    private void toggleHudVisibility() {
        hudVisible = !hudVisible;
        if (hudToggleLabel != null) hudToggleLabel.setText(hudVisible ? "HUD" : "SHOW");
        overlayView.setHudChromeVisible(hudVisible);
        if (hudVisible) {
            hudChromeContainer.setVisibility(View.VISIBLE);
            hudChromeContainer.animate().alpha(1f).setDuration(200).start();
        } else {
            hudChromeContainer.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> hudChromeContainer.setVisibility(View.GONE)).start();
        }
    }

    private void toggleAskPanel(boolean open) {
        if (askPanelOpen == open) return;
        askPanelOpen = open;
        if (open) {
            askPanel.setVisibility(View.VISIBLE);
            askPanel.setTranslationY(dp(26));
            askPanel.setAlpha(0f);
            askPanel.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220)
                .setInterpolator(new DecelerateInterpolator())
                .setListener(null)
                .start();
            updateAskStatus(sceneQA.hasCloudVisionKey() ? "AI VISION READY" : "ON-DEVICE READY", "#4ADE80", false);
        } else {
            hideKeyboard();
            askPanel.animate()
                .alpha(0f)
                .translationY(dp(26))
                .setDuration(180)
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (!askPanelOpen) askPanel.setVisibility(View.GONE);
                    }
                }).start();
        }
    }

    private void seedInitialAskMessage() {
        String note = sceneQA.hasCloudVisionKey()
            ? "Live camera analysis ready, sir. Ask any question — I will inspect the current frame and real tracking telemetry directly over the feed."
            : "Live on-device analysis ready, sir. I answer using actual MediaPipe detections, motion tracking, and brightness checks. Connect Gemini, OpenAI, or Claude in main JARVIS Settings for deeper visual Q&A.";
        appendAskBubble("JARVIS", note, sceneQA.hasCloudVisionKey() ? "AI VISION" : "ON-DEVICE", false);
    }

    private void submitVisionQuestion(String rawQ) {
        String q = rawQ == null ? "" : rawQ.trim();
        if (q.isEmpty() || isAnalyzingQuestion.get()) return;
        if (!askPanelOpen) toggleAskPanel(true);

        askInput.setText("");
        hideKeyboard();
        appendAskBubble("YOU", q, "", false);

        // Quick camera control commands inside Ask panel
        String lower = q.toLowerCase(Locale.ROOT);
        if (lower.contains("stop camera") || lower.contains("stop monitoring") || lower.contains("shutdown camera")) {
            emergencyShutdown();
            appendAskBubble("JARVIS", "Camera monitoring terminated immediately, sir.", "PRIVACY", false);
            return;
        }
        if (lower.contains("alert") && lower.contains("zone")) {
            if (zones.isEmpty()) {
                zones.add(new MonitoringZone("z_auto", "Zone A", new RectF(0.22f, 0.25f, 0.78f, 0.78f), true));
            }
            config.voiceAlerts = true;
            String reply = "Zone A monitoring alert is now armed, sir.";
            appendAskBubble("JARVIS", reply, "ZONE", false);
            voice.speak(reply);
            return;
        }

        isAnalyzingQuestion.set(true);
        updateAskStatus("ANALYSING FRAME...", "#10B981", true);
        askPillSubtitle.setText("Analysing live frame...");

        // Snapshot current real camera frame safely (non-blocking)
        Bitmap frameSnap = null;
        synchronized (frameLock) {
            if (latestFrameForQa != null && !latestFrameForQa.isRecycled()) {
                frameSnap = latestFrameForQa.copy(Bitmap.Config.ARGB_8888, false);
            }
        }
        final List<TrackedObject> tracksSnap = new ArrayList<>(latestTracks);
        final List<VisionEvent> eventsSnap = new ArrayList<>(recentTimeline);
        final Bitmap finalFrame = frameSnap;

        qaExecutor.execute(() -> {
            QaResult res;
            try {
                res = sceneQA.answer(q, finalFrame, tracksSnap, eventsSnap);
            } catch (Throwable err) {
                res = new QaResult("I encountered a processing error while inspecting this frame, sir.", "ERROR", true, -1);
            } finally {
                if (finalFrame != null && !finalFrame.isRecycled()) {
                    finalFrame.recycle();
                }
            }

            final QaResult out = res;
            mainHandler.post(() -> {
                isAnalyzingQuestion.set(false);
                if (out.lockTrackId >= 0) {
                    lockedTrackId = out.lockTrackId;
                    overlayView.setLockedTrackId(lockedTrackId);
                }
                appendAskBubble("JARVIS", out.answer, out.source, out.uncertain);
                updateAskStatus(sceneQA.hasCloudVisionKey() ? "AI VISION READY" : "ON-DEVICE READY", "#4ADE80", false);
                askPillSubtitle.setText("Ask about what you see...");
                voice.speak(out.answer);
            });
        });
    }

    private void appendAskBubble(String sender, String text, String badge, boolean uncertain) {
        if (askChatMessages == null) return;
        boolean isUser = "YOU".equals(sender);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassBg(
            isUser ? Color.argb(180, 12, 74, 110) : Color.argb(190, 7, 20, 38),
            isUser ? Color.parseColor("#34D399") : (uncertain ? Color.parseColor("#F59E0B") : Color.argb(135, 16, 185, 129)),
            12, 1f));
        card.setPadding(dp(9), dp(6), dp(9), dp(6));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = isUser ? Gravity.END : Gravity.START;
        lp.bottomMargin = dp(6);
        lp.leftMargin = isUser ? dp(36) : 0;
        lp.rightMargin = isUser ? 0 : dp(20);
        card.setLayoutParams(lp);

        TextView meta = new TextView(this);
        meta.setText(badge.isEmpty() ? sender : sender + " · " + badge);
        meta.setTextColor(isUser ? Color.parseColor("#A7F3D0") : (uncertain ? Color.parseColor("#FDE68A") : Color.parseColor("#34D399")));
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.2f);
        meta.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        card.addView(meta);

        TextView body = new TextView(this);
        body.setText(text);
        body.setTextColor(Color.parseColor("#F1F5F9"));
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
        body.setPadding(0, dp(2), 0, 0);
        card.addView(body);

        askChatMessages.addView(card);
        while (askChatMessages.getChildCount() > 18) {
            askChatMessages.removeViewAt(0);
        }
        askChatScroll.post(() -> askChatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void updateAskStatus(String label, String hex, boolean energized) {
        if (askStatusPill != null) {
            askStatusPill.setText(label);
            int c = Color.parseColor(hex);
            askStatusPill.setTextColor(c);
            askStatusPill.setBackground(glassBg(Color.argb(145, 5, 16, 30), c, 10, 1f));
        }
        if (dockWaveform != null) {
            dockWaveform.setState(energized, Color.parseColor(hex));
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && askInput != null) {
                imm.hideSoftInputFromWindow(askInput.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // REAL CAMERAX + MEDIAPIPE ON-DEVICE DETECTION PIPELINE
    // ---------------------------------------------------------------------------------------------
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
            updateLivePill("MODEL ERR", "#EF4444", "Detector error: " + gpuOrInitErr.getMessage());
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
                    updateLivePill("CAM ERR", "#EF4444", "Camera init failed");
                }
            }, ContextCompat.getMainExecutor(this));
        } catch (Throwable e) {
            updateLivePill("CAM ERR", "#EF4444", "Camera error");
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
            if (reactorView != null) reactorView.setAccent(Color.parseColor("#10B981"), true);
            if (scanBarCard != null) scanBarCard.setVisibility(View.VISIBLE);
            updateLivePill("LIVE", "#22C55E", resolutionLabel() + " · " + delegateLabel);
        } catch (Throwable e) {
            cameraBound.set(false);
            updateLivePill("BIND ERR", "#EF4444", e.getMessage());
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

            activeFrameW = frameBmp.getWidth();
            activeFrameH = frameBmp.getHeight();

            // Store latest real frame copy for ASK JARVIS (bounded size for memory safety)
            synchronized (frameLock) {
                if (latestFrameForQa != null && !latestFrameForQa.isRecycled()) {
                    latestFrameForQa.recycle();
                }
                int qaMax = 768;
                float s = Math.min(1f, qaMax / (float) Math.max(activeFrameW, activeFrameH));
                latestFrameForQa = s < 0.99f
                    ? Bitmap.createScaledBitmap(frameBmp, Math.max(1, Math.round(activeFrameW * s)), Math.max(1, Math.round(activeFrameH * s)), true)
                    : frameBmp.copy(Bitmap.Config.ARGB_8888, false);
            }

            // Real frame obstruction check
            VisionEvent obsEvent = activityEngine.checkObstruction(frameBmp, now, config);
            if (obsEvent != null) {
                handleVisionEvent(obsEvent, frameBmp);
            }

            // Real MediaPipe EfficientDet-Lite0 inference
            MPImage mpImage = new BitmapImageBuilder(frameBmp).build();
            ObjectDetectorResult result = objectDetector.detect(mpImage);

            List<DetectionBox> dets = new ArrayList<>();
            float fw = Math.max(1f, activeFrameW);
            float fh = Math.max(1f, activeFrameH);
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

            // Capture real cropped thumbnails (bounded small 80px bitmaps)
            final List<TrackedObject> tracksSnap = new ArrayList<>(upd.activeTracks);
            final Map<Integer, Bitmap> nextThumbs = new HashMap<>();
            int maxThumbs = Math.min(4, tracksSnap.size());
            for (int i = 0; i < maxThumbs; i++) {
                TrackedObject t = tracksSnap.get(i);
                Bitmap crop = cropThumb(frameBmp, t.box, 76);
                if (crop != null) nextThumbs.put(t.id, crop);
            }

            final float[][] heatSnap = config.showHeatmap ? tracker.getHeatmapSnapshot() : null;
            final int fwSnap = activeFrameW;
            final int fhSnap = activeFrameH;
            frameBmp.recycle();

            mainHandler.post(() -> {
                if (emergencyStopped.get()) {
                    recycleThumbMap(nextThumbs);
                    return;
                }
                replaceThumbCache(nextThumbs);
                latestTracks = tracksSnap;
                overlayView.setFrameDimensions(fwSnap, fhSnap);
                overlayView.updateState(tracksSnap, zones, heatSnap, config.showTrails, config.showHeatmap, !paused.get());
                updateLivePill("LIVE", "#22C55E", String.format(Locale.ROOT, "%s · %.0f FPS", resolutionLabel(), measuredFps));
                renderObjectCounts(tracksSnap);
                renderTrackedCards(tracksSnap);
            });
        } catch (Throwable ignored) {
        } finally {
            imageProxy.close();
        }
    }

    private void renderObjectCounts(List<TrackedObject> tracks) {
        totalCountView.setText(String.valueOf(tracks.size()));
        if (tracks.isEmpty()) {
            categoryBreakdownView.setText("No objects\ndetected");
            return;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (TrackedObject t : tracks) {
            String cap = t.label.length() > 0 ? Character.toUpperCase(t.label.charAt(0)) + t.label.substring(1) : "Object";
            counts.put(cap, counts.getOrDefault(cap, 0) + 1);
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (shown > 0) sb.append("\n");
            sb.append(e.getKey()).append("  ").append(e.getValue());
            shown++;
            if (shown >= 5) break;
        }
        categoryBreakdownView.setText(sb.toString());
    }

    private void renderTrackedCards(List<TrackedObject> tracks) {
        trackedItemsList.removeAllViews();
        if (tracks.isEmpty()) {
            trackedItemsList.addView(makeMutedText("No objects in view."));
            return;
        }
        int limit = Math.min(4, tracks.size());
        for (int i = 0; i < limit; i++) {
            TrackedObject t = tracks.get(i);
            boolean locked = t.id == lockedTrackId;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(glassBg(
                locked ? Color.argb(180, 12, 74, 110) : Color.argb(145, 7, 19, 36),
                locked ? Color.parseColor("#34D399") : (t.uncertain ? Color.argb(150, 251, 191, 36) : Color.argb(95, 16, 185, 129)),
                9, 1f));
            row.setPadding(dp(5), dp(5), dp(6), dp(5));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.bottomMargin = dp(5);
            row.setLayoutParams(rLp);
            row.setOnClickListener(v -> {
                lockedTrackId = lockedTrackId == t.id ? -1 : t.id;
                overlayView.setLockedTrackId(lockedTrackId);
                if (lockedTrackId >= 0) {
                    Toast.makeText(this, "Locked tracking on " + t.tag() + " " + t.label, Toast.LENGTH_SHORT).show();
                }
            });

            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(glassBg(Color.parseColor("#06070B"), Color.argb(140, 52, 211, 153), 6, 1f));
            Bitmap thumb = thumbCache.get(t.id);
            if (thumb != null && !thumb.isRecycled()) {
                iv.setImageBitmap(thumb);
            }
            row.addView(iv, new LinearLayout.LayoutParams(dp(34), dp(34)));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setPadding(dp(6), 0, 0, 0);
            info.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView name = new TextView(this);
            name.setText(t.tag() + " " + t.label.toUpperCase(Locale.ROOT));
            name.setTextColor(t.uncertain ? Color.parseColor("#FDE68A") : Color.parseColor("#F4F4F5"));
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
            name.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(name);

            TextView conf = new TextView(this);
            conf.setText(Math.round(t.score * 100) + "% conf" + (t.uncertain ? " ?" : ""));
            conf.setTextColor(t.uncertain ? Color.parseColor("#FBBF24") : Color.parseColor("#6EE7B7"));
            conf.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.2f);
            conf.setTypeface(Typeface.MONOSPACE);
            info.addView(conf);

            TextView move = new TextView(this);
            move.setText(String.format(Locale.ROOT, "%s %s · %.2fu/s", t.directionArrow(), t.movementStatus, t.speedPerSec));
            move.setTextColor(t.isMoving() ? Color.parseColor("#4ADE80") : Color.parseColor("#94A3B8"));
            move.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f);
            move.setTypeface(Typeface.MONOSPACE);
            move.setSingleLine(true);
            move.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(move);

            row.addView(info);
            trackedItemsList.addView(row);
        }
    }

    private void renderEventCards() {
        eventsItemsList.removeAllViews();
        if (recentTimeline.isEmpty()) {
            eventsItemsList.addView(makeMutedText("No events yet."));
            return;
        }
        int limit = Math.min(4, recentTimeline.size());
        for (int i = 0; i < limit; i++) {
            VisionEvent ev = recentTimeline.get(i);
            boolean warn = "zone_entry".equals(ev.category) || "camera_obstruction".equals(ev.category)
                || "prolonged_presence".equals(ev.category) || "rapid_motion".equals(ev.category);
            TextView tv = new TextView(this);
            String dot = warn ? "▲ " : ("object_appeared".equals(ev.category) ? "● " : "◦ ");
            tv.setText(dot + timeFmt.format(new Date(ev.timestampMs)) + "  " + shortEventLabel(ev));
            tv.setTextColor(warn ? Color.parseColor("#FCA5A5") : Color.parseColor("#CBD5E1"));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.4f);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(0, dp(2), 0, dp(2));
            eventsItemsList.addView(tv);
        }
    }

    private static String shortEventLabel(VisionEvent ev) {
        String msg = ev.message.replace("Sir, ", "").replace(".", "");
        return msg.length() > 34 ? msg.substring(0, 33) + "…" : msg;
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
        while (recentTimeline.size() > 16) recentTimeline.remove(recentTimeline.size() - 1);

        boolean important = "zone_entry".equals(ev.category) || "camera_obstruction".equals(ev.category)
            || "prolonged_presence".equals(ev.category) || "rapid_motion".equals(ev.category);
        if (important) {
            hasActiveAlert = true;
            alertBannerView.setText("⚠ " + ev.message);
            alertBannerView.setAlpha(1f);
            alertBannerView.setVisibility(View.VISIBLE);
            overlayView.triggerAlertFlash();
            updateShieldBadge(true, "ALERT\nDETECTED");
            mainHandler.removeCallbacks(clearAlertBanner);
            mainHandler.postDelayed(clearAlertBanner, 4800);
        }
        if (speakIt) {
            voice.speak(ev.message);
        }
        renderEventCards();
    }

    private void updateShieldBadge(boolean alert, String text) {
        if (shieldCard == null || shieldIcon == null || shieldTextView == null) return;
        shieldIcon.setStatus(alert);
        shieldTextView.setText(text);
        if (alert) {
            shieldCard.setBackground(glassBg(Color.argb(190, 69, 10, 10), Color.parseColor("#EF4444"), 12, 1.3f));
            shieldTextView.setTextColor(Color.parseColor("#FCA5A5"));
        } else {
            shieldCard.setBackground(glassBg(Color.argb(175, 5, 28, 20), Color.parseColor("#22C55E"), 12, 1.2f));
            shieldTextView.setTextColor(Color.parseColor("#86EFAC"));
        }
    }

    private void updateLivePill(String state, String hexColor, String detail) {
        int c = Color.parseColor(hexColor);
        if (liveDotView != null) liveDotView.setTextColor(c);
        if (liveStatusView != null) {
            liveStatusView.setText(detail == null || detail.isEmpty() ? state : state + " · " + detail);
        }
    }

    private void updateClockAndBattery() {
        if (clockBatteryView == null) return;
        int bat = getBatteryPercent();
        String batTxt = bat >= 0 ? (bat + "%") : "--%";
        clockBatteryView.setText(batTxt + "  " + clockFmt.format(new Date()));
    }

    private String resolutionLabel() {
        return config.resolutionMode == 0 ? "480p" : config.resolutionMode == 2 ? "1080p" : "720p";
    }

    private void togglePause() {
        boolean next = !paused.get();
        paused.set(next);
        if (scanBarCard != null) scanBarCard.setVisibility(next ? View.GONE : View.VISIBLE);
        if (reactorView != null) reactorView.setAccent(Color.parseColor(next ? "#F59E0B" : "#10B981"), !next);
        overlayView.updateState(latestTracks, zones, null, config.showTrails, config.showHeatmap, !next);
        updateLivePill(next ? "PAUSED" : "LIVE", next ? "#F59E0B" : "#22C55E",
            next ? "Analysis paused" : resolutionLabel() + " · " + delegateLabel);
    }

    private void stopCameraImmediately() {
        cameraBound.set(false);
        paused.set(true);
        if (cameraProvider != null) {
            try {
                cameraProvider.unbindAll();
            } catch (Throwable ignored) {
            }
        }
        if (scanBarCard != null) scanBarCard.setVisibility(View.GONE);
        if (reactorView != null) reactorView.setAccent(Color.parseColor("#EF4444"), false);
        overlayView.updateState(new ArrayList<>(), zones, null, false, false, false);
        voice.stop();
    }

    private void emergencyShutdown() {
        emergencyStopped.set(true);
        stopCameraImmediately();
        tracker.reset();
        activityEngine.reset();
        updateLivePill("STOPPED", "#EF4444", "Camera disconnected");
        updateShieldBadge(true, "CAMERA\nOFFLINE");
        Toast.makeText(this, "Emergency camera shutdown executed.", Toast.LENGTH_LONG).show();
        voice.speak("Camera monitoring terminated immediately, sir.");
    }

    // ---------------------------------------------------------------------------------------------
    // THUMBNAIL & BITMAP UTILITIES
    // ---------------------------------------------------------------------------------------------
    private static Bitmap cropThumb(Bitmap src, RectF normBox, int sizePx) {
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            int l = Math.max(0, Math.min(w - 1, (int) (normBox.left * w)));
            int t = Math.max(0, Math.min(h - 1, (int) (normBox.top * h)));
            int r = Math.max(l + 2, Math.min(w, (int) (normBox.right * w)));
            int b = Math.max(t + 2, Math.min(h, (int) (normBox.bottom * h)));
            Rect rect = new Rect(l, t, r, b);
            Bitmap sub = Bitmap.createBitmap(src, rect.left, rect.top, rect.width(), rect.height());
            Bitmap scaled = Bitmap.createScaledBitmap(sub, sizePx, sizePx, true);
            if (scaled != sub) sub.recycle();
            return scaled;
        } catch (Throwable e) {
            return null;
        }
    }

    private void replaceThumbCache(Map<Integer, Bitmap> next) {
        recycleThumbMap(thumbCache);
        thumbCache.putAll(next);
    }

    private static void recycleThumbMap(Map<Integer, Bitmap> map) {
        Iterator<Bitmap> it = map.values().iterator();
        while (it.hasNext()) {
            Bitmap b = it.next();
            if (b != null && !b.isRecycled()) b.recycle();
            it.remove();
        }
    }

    private static Bitmap rotateAndMirror(Bitmap src, int degrees, boolean mirrorX) {
        if (degrees == 0 && !mirrorX) return src;
        Matrix m = new Matrix();
        if (degrees != 0) m.postRotate(degrees);
        if (mirrorX) m.postScale(-1f, 1f);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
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

    // ---------------------------------------------------------------------------------------------
    // VOICE COMMANDS & MIC
    // ---------------------------------------------------------------------------------------------
    private void listenForVoiceCommand(boolean sendToAskPanel) {
        routeMicToAsk = sendToAskPanel;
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
                @Override public void onReadyForSpeech(Bundle p) {
                    isListeningVoice.set(true);
                    updateAskStatus("LISTENING...", "#F59E0B", true);
                    if (askPillSubtitle != null) askPillSubtitle.setText("Listening... speak now");
                    if (askMicBtn != null) askMicBtn.setText("●");
                }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float r) {}
                @Override public void onBufferReceived(byte[] b) {}
                @Override public void onEndOfSpeech() { resetMicUi(); }
                @Override public void onError(int e) { resetMicUi(); }
                @Override public void onResults(Bundle results) {
                    resetMicUi();
                    ArrayList<String> m = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (m != null && !m.isEmpty()) {
                        String spoken = m.get(0);
                        if (routeMicToAsk || askPanelOpen) submitVisionQuestion(spoken);
                        else executeVoiceCommand(spoken);
                    }
                }
                @Override public void onPartialResults(Bundle b) {
                    ArrayList<String> m = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (m != null && !m.isEmpty() && askPillSubtitle != null) {
                        askPillSubtitle.setText("\"" + m.get(0) + "\"");
                    }
                }
                @Override public void onEvent(int t, Bundle b) {}
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        speechRecognizer.startListening(i);
    }

    private void resetMicUi() {
        isListeningVoice.set(false);
        if (askMicBtn != null) askMicBtn.setText("🎙");
        if (!isAnalyzingQuestion.get()) {
            updateAskStatus(sceneQA.hasCloudVisionKey() ? "AI VISION READY" : "ON-DEVICE READY", "#4ADE80", false);
            if (askPillSubtitle != null) askPillSubtitle.setText("Ask about what you see...");
        }
    }

    public void executeVoiceCommand(String raw) {
        String cmd = raw == null ? "" : raw.toLowerCase(Locale.ROOT).trim();
        if (cmd.contains("stop camera") || cmd.contains("stop monitoring") || cmd.contains("shutdown camera") || cmd.contains("close vision")) {
            emergencyShutdown();
            return;
        }
        if (cmd.contains("activate") || cmd.contains("resume") || cmd.contains("start camera")) {
            if (hasCameraPermission()) startCamera();
            else requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            voice.speak("Vision monitoring active, sir.");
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
        if (cmd.contains("track") || cmd.contains("analyze") || cmd.contains("what do you see")
            || cmd.contains("what is happening") || cmd.contains("explain") || cmd.contains("object") || cmd.contains("tv")) {
            toggleAskPanel(true);
            submitVisionQuestion(raw);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // ENCRYPTED EVENT HISTORY & CAMERA SETTINGS DIALOGS
    // ---------------------------------------------------------------------------------------------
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
                renderEventCards();
                Toast.makeText(this, "Encrypted vault cleared.", Toast.LENGTH_SHORT).show();
            })
            .setPositiveButton("Done", null)
            .show();
    }

    private void showSettingsDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));
        scroll.addView(box);

        // Quick action row inside Settings (keeps live camera screen ultra-clean!)
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setPadding(0, 0, 0, dp(10));

        Button flipB = new Button(this);
        flipB.setText(config.useFrontCamera ? "Use Rear" : "Use Front");
        flipB.setOnClickListener(v -> {
            config.useFrontCamera = !config.useFrontCamera;
            tracker.reset();
            flipB.setText(config.useFrontCamera ? "Use Rear" : "Use Front");
            if (hasCameraPermission() && !emergencyStopped.get()) startCamera();
        });
        quickRow.addView(flipB, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button pauseB = new Button(this);
        pauseB.setText(paused.get() ? "Resume" : "Pause");
        pauseB.setOnClickListener(v -> {
            togglePause();
            pauseB.setText(paused.get() ? "Resume" : "Pause");
        });
        quickRow.addView(pauseB, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(quickRow);

        LinearLayout zoneRow = new LinearLayout(this);
        zoneRow.setOrientation(LinearLayout.HORIZONTAL);
        zoneRow.setPadding(0, 0, 0, dp(10));
        Button drawZoneB = new Button(this);
        drawZoneB.setText("Draw Zone");
        Button clearZoneB = new Button(this);
        clearZoneB.setText("Clear Zones");
        zoneRow.addView(drawZoneB, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        zoneRow.addView(clearZoneB, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(zoneRow);

        TextView sensLbl = new TextView(this);
        sensLbl.setText("Alert Sensitivity: " + (config.sensitivity == 0 ? "Low" : config.sensitivity == 2 ? "High" : "Medium"));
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

        CheckBox trailsCb = new CheckBox(this);
        trailsCb.setText("Show motion trails");
        trailsCb.setChecked(config.showTrails);
        box.addView(trailsCb);

        CheckBox heatCb = new CheckBox(this);
        heatCb.setText("Show movement heatmap");
        heatCb.setChecked(config.showHeatmap);
        box.addView(heatCb);

        CheckBox voiceCb = new CheckBox(this);
        voiceCb.setText("Voice announcements (British JARVIS)");
        voiceCb.setChecked(config.voiceAlerts);
        box.addView(voiceCb);

        CheckBox gpuCb = new CheckBox(this);
        gpuCb.setText("Prefer GPU acceleration (auto CPU fallback)");
        gpuCb.setChecked(config.useGpu);
        box.addView(gpuCb);

        CheckBox snapCb = new CheckBox(this);
        snapCb.setText("Save encrypted snapshots locally (OFF by default)");
        snapCb.setChecked(config.saveSnapshots);
        box.addView(snapCb);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("JARVIS Vision Settings")
            .setView(scroll)
            .setNeutralButton("History", (d, w) -> showHistoryDialog())
            .setPositiveButton("Apply", (d, w) -> {
                config.sensitivity = sensSeek.getProgress();
                config.targetFps = fpsSeek.getProgress() + 3;
                config.resolutionMode = resSpinner.getSelectedItemPosition();
                int rPos = retSpinner.getSelectedItemPosition();
                config.retentionDays = rPos == 0 ? 1 : rPos == 2 ? 30 : 7;
                config.showTrails = trailsCb.isChecked();
                config.showHeatmap = heatCb.isChecked();
                config.voiceAlerts = voiceCb.isChecked();
                config.useGpu = gpuCb.isChecked();
                config.saveSnapshots = snapCb.isChecked();
                initObjectDetector();
                if (hasCameraPermission() && !emergencyStopped.get()) bindCameraUseCases();
            })
            .setNegativeButton("Cancel", null)
            .create();

        drawZoneB.setOnClickListener(v -> {
            drawZoneMode = true;
            overlayView.setDrawZoneMode(true);
            dialog.dismiss();
            Toast.makeText(this, "Drag directly on the camera feed to create a restricted zone.", Toast.LENGTH_LONG).show();
        });
        clearZoneB.setOnClickListener(v -> {
            zones.clear();
            overlayView.invalidate();
            Toast.makeText(this, "Monitoring zones cleared.", Toast.LENGTH_SHORT).show();
        });

        dialog.show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                updateLivePill("DENIED", "#EF4444", "Camera permission needed");
                Toast.makeText(this, "Camera permission is required for JARVIS Vision.", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_AUDIO && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            listenForVoiceCommand(routeMicToAsk);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveBars();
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
        mainHandler.removeCallbacksAndMessages(null);
        stopCameraImmediately();
        recycleThumbMap(thumbCache);
        synchronized (frameLock) {
            if (latestFrameForQa != null && !latestFrameForQa.isRecycled()) {
                latestFrameForQa.recycle();
                latestFrameForQa = null;
            }
        }
        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
        if (objectDetector != null) {
            objectDetector.close();
            objectDetector = null;
        }
        if (analysisExecutor != null) analysisExecutor.shutdownNow();
        if (qaExecutor != null) qaExecutor.shutdownNow();
        if (voice != null) voice.shutdown();
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
