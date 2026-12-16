package app.pocketoverlay;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.Layout;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class PerformanceOverlay implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final int UPDATE_INTERVAL_MS = 1000;
    private static final int GRAPH_INTERVAL_MS = 250;
    private static final int WAKE_RETRY_WINDOW_MS = 4000;

    private final Context context;
    private final SharedPreferences settings;
    private final WindowManager windows;
    private final PowerManager power;
    private final KeyguardManager keyguard;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private final Runnable recoverWindow = this::recoverWindow;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final PerformanceReadings readings;
    private final ScaleGestureDetector pinch;
    private float gestureScale;
    private boolean pinched;
    private final PerformanceStats localStats = new PerformanceStats();
    private final FrameTimeHistory frameHistory = new FrameTimeHistory();
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                battery = intent;
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                wakeRetryUntil = 0;
                handler.removeCallbacks(refresh);
                hide();
            } else {
                // The screen-on broadcast can arrive before the window manager becomes interactive.
                wakeRetryUntil = SystemClock.uptimeMillis() + WAKE_RETRY_WINDOW_MS;
                refresh();
            }
        }
    };
    private Intent battery;
    private Intent displayedBattery;
    private PerformanceHud.Panel panel;
    private WindowManager.LayoutParams placement;
    private boolean dragging;
    private float dragX;
    private float dragY;
    private Bundle sampledReadings = new Bundle();
    private boolean sampling;
    private long nextStatsSample;
    private long wakeRetryUntil;
    private boolean closed;
    private int sampleGeneration;

    PerformanceOverlay(Context context, SharedPreferences settings, WindowManager windows) {
        this.context = context;
        this.settings = settings;
        this.windows = windows;
        readings = new PerformanceReadings(context);
        readings.clearSnapshot();
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                gestureScale = hudScale();
                pinched = true;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                gestureScale = Math.max(OverlaySettings.PERFORMANCE_MIN_SCALE,
                        Math.min(OverlaySettings.PERFORMANCE_MAX_SCALE, gestureScale * detector.getScaleFactor()));
                render(selectedMetrics());
                updateWidth(movementBounds());
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        pinch.setStylusScaleEnabled(false);
        power = context.getSystemService(PowerManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        battery = Build.VERSION.SDK_INT >= 33
                ? context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                : context.registerReceiver(receiver, filter);
        settings.registerOnSharedPreferenceChangeListener(this);
        refresh();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences preferences, String key) {
        if (OverlaySettings.PERFORMANCE_ENABLED.equals(key)
                || OverlaySettings.PERFORMANCE_POSITION.equals(key)
                || OverlaySettings.PERFORMANCE_FPS_GRAPH.equals(key)
                || OverlaySettings.PERFORMANCE_RAM_FORMAT.equals(key)
                || OverlaySettings.PERFORMANCE_RAM_DECIMALS.equals(key)
                || OverlaySettings.PERFORMANCE_TEMPERATURE_DECIMALS.equals(key)
                || OverlaySettings.PERFORMANCE_FAN_FORMAT.equals(key)
                || OverlaySettings.PERFORMANCE_ORDER.equals(key)
                || OverlaySettings.PERFORMANCE_OPACITY.equals(key)
                || OverlaySettings.PERFORMANCE_SCALE.equals(key)
                || OverlaySettings.UI_MOTION.equals(key)
                || OverlaySettings.PERFORMANCE_LAYOUT.equals(key)
                || OverlaySettings.PERFORMANCE_LOCKED.equals(key)
                || OverlaySettings.PERFORMANCE_METRICS.equals(key) || OverlaySettings.THEME.equals(key)) {
            if (panel != null && (OverlaySettings.PERFORMANCE_LOCKED.equals(key)
                    || OverlaySettings.UI_MOTION.equals(key) || OverlaySettings.PERFORMANCE_LAYOUT.equals(key))) {
                setTouchability(placement);
                placement.windowAnimations = UiMotion.enabled(context) ? R.style.PocketHudMotion : 0;
                applyPlacement();
            }
            if (OverlaySettings.PERFORMANCE_METRICS.equals(key)
                    || OverlaySettings.PERFORMANCE_LAYOUT.equals(key)
                    || OverlaySettings.PERFORMANCE_RAM_FORMAT.equals(key)
                    || OverlaySettings.PERFORMANCE_RAM_DECIMALS.equals(key)
                    || OverlaySettings.PERFORMANCE_TEMPERATURE_DECIMALS.equals(key)
                    || OverlaySettings.PERFORMANCE_FAN_FORMAT.equals(key)) {
                sampleGeneration++;
                nextStatsSample = 0;
            }
            PerformanceHud.Panel previous = panel;
            refresh();
            if (panel != null && panel == previous && OverlaySettings.PERFORMANCE_LAYOUT.equals(key)) {
                UiMotion.reveal(panel, 0.82f, 0, 135);
            }
        }
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        if (closed) return;
        int metrics = selectedMetrics();
        if (metrics == 0 || !settings.getBoolean(OverlaySettings.PERFORMANCE_ENABLED, false)) {
            hide();
            return;
        }
        if (!power.isInteractive()) {
            hide();
            if (SystemClock.uptimeMillis() < wakeRetryUntil) handler.postDelayed(refresh, GRAPH_INTERVAL_MS);
            return;
        }
        if (keyguard.isKeyguardLocked() || SetupActivity.visible) {
            hide();
            handler.postDelayed(refresh, UPDATE_INTERVAL_MS);
            return;
        }
        wakeRetryUntil = 0;
        if (panel == null && !attachPanel()) {
            handler.postDelayed(refresh, UPDATE_INTERVAL_MS);
            return;
        }
        boolean fullList = settings.getInt(OverlaySettings.PERFORMANCE_LAYOUT, OverlaySettings.PERFORMANCE_LIST)
                == OverlaySettings.PERFORMANCE_FULL_LIST;
        boolean graph = showsFrameGraph(metrics);
        if (!graph) {
            frameHistory.clear();
            sampledReadings.remove(FrameTimeHistory.KEY);
        }
        sampleStats(metrics, fullList, graph);
        if (!dragging && panel.getText().length() == 0) {
            render(metrics);
            updatePlacement();
        }
        handler.postDelayed(refresh, graph ? GRAPH_INTERVAL_MS : UPDATE_INTERVAL_MS);
    }

    private boolean attachPanel() {
        PerformanceHud.Panel view = new PerformanceHud.Panel(context);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setOnTouchListener(this::drag);
        view.addOnLayoutChangeListener((changed, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (panel == changed && (r - l != oldR - oldL || b - t != oldB - oldT)) {
                handler.post(this::updatePlacement);
            }
        });
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View attached) {}
            @Override public void onViewDetachedFromWindow(View detached) {
                if (panel == detached) requestWindowRecovery();
            }
        });
        WindowManager.LayoutParams layout = windowLayout();
        try {
            windows.addView(view, layout);
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException rejected) {
            return false;
        }
        panel = view;
        placement = layout;
        return true;
    }

    private void applyPlacement() {
        try {
            windows.updateViewLayout(panel, placement);
        } catch (IllegalArgumentException | WindowManager.BadTokenException | WindowManager.InvalidDisplayException lost) {
            requestWindowRecovery();
        }
    }

    private void requestWindowRecovery() {
        handler.removeCallbacks(recoverWindow);
        handler.post(recoverWindow);
    }

    private void recoverWindow() {
        if (closed) return;
        hide();
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, GRAPH_INTERVAL_MS);
    }

    void onWindowChanged() {
        if (!closed && panel == null && power.isInteractive() && !keyguard.isKeyguardLocked()
                && !SetupActivity.visible && settings.getBoolean(OverlaySettings.PERFORMANCE_ENABLED, false)) {
            handler.removeCallbacks(refresh);
            handler.post(refresh);
        }
    }

    private int selectedMetrics() {
        return settings.getInt(OverlaySettings.PERFORMANCE_METRICS, PerformanceMetric.DEFAULT);
    }

    private boolean showsFrameGraph(int metrics) {
        return PerformanceMetric.FPS.selected(metrics)
                && settings.getBoolean(OverlaySettings.PERFORMANCE_FPS_GRAPH, false);
    }

    private void sampleStats(int metrics, boolean fullList, boolean graph) {
        if (sampling) {
            return;
        }
        sampling = true;
        long now = SystemClock.uptimeMillis();
        boolean sampleAll = !graph || now >= nextStatsSample;
        if (sampleAll) nextStatsSample = now + UPDATE_INTERVAL_MS;
        int requestedMetrics = sampleAll ? metrics & PerformanceMetric.SAMPLED : PerformanceStats.FPS;
        int generation = sampleGeneration;
        boolean readFanRpm = OverlaySettings.fanFormat(settings) != OverlaySettings.FAN_PERCENTAGE;
        worker.execute(() -> {
            final Bundle latest;
            try {
                latest = localStats.sample(requestedMetrics, fullList, readFanRpm, graph);
            } catch (RuntimeException error) {
                Log.w("PocketPerformance", "Unable to read HUD samples", error);
                handler.post(() -> sampling = false);
                return;
            }
            handler.post(() -> {
                sampling = false;
                if (generation != sampleGeneration || panel == null) return;
                float[] graphPoints = graph && showsFrameGraph(selectedMetrics())
                        ? frameHistory.update(latest.getString(PerformanceStats.FRAME_SOURCE),
                                latest.getLongArray(PerformanceStats.FRAME_PRESENTATIONS))
                        : null;
                if (sampleAll) {
                    latest.remove(PerformanceStats.FRAME_PRESENTATIONS);
                    latest.remove(PerformanceStats.FRAME_SOURCE);
                    sampledReadings = latest;
                    displayedBattery = battery;
                    readings.snapshot(metrics, displayedBattery, sampledReadings);
                }
                sampledReadings.putFloatArray(FrameTimeHistory.KEY, graphPoints);
                if (!dragging) {
                    if (!sampleAll && panel.updateGraph(graphPoints)) return;
                    render(selectedMetrics());
                    updatePlacement();
                }
            });
        });
    }

    private void render(int metrics) {
        int paddingX = dp(topGrid() ? 5 : 12);
        int paddingY = dp(topGrid() ? 3 : 7);
        if (panel.getPaddingLeft() != paddingX || panel.getPaddingTop() != paddingY) {
            panel.setPadding(paddingX, paddingY, paddingX, paddingY);
        }
        PerformanceHud.render(panel, settings, readings, displayedBattery, sampledReadings, metrics,
                settings.getInt(OverlaySettings.PERFORMANCE_LAYOUT, OverlaySettings.PERFORMANCE_LIST),
                pinched ? gestureScale : hudScale(),
                settings.getInt(OverlaySettings.PERFORMANCE_OPACITY, OverlaySettings.PERFORMANCE_DEFAULT_OPACITY),
                movementBounds().width());
    }

    private WindowManager.LayoutParams windowLayout() {
        WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.TOP | Gravity.LEFT;
        if (UiMotion.enabled(context)) layout.windowAnimations = R.style.PocketHudMotion;
        if (Build.VERSION.SDK_INT >= 30) {
            layout.setFitInsetsTypes(0);
        }
        setTouchability(layout);
        return layout;
    }

    private void setTouchability(WindowManager.LayoutParams layout) {
        if (topGrid() || settings.getBoolean(OverlaySettings.PERFORMANCE_LOCKED, false)) {
            layout.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            layout.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
    }

    @SuppressWarnings("deprecation")
    private Rect movementBounds() {
        Rect area;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = windows.getCurrentWindowMetrics();
            Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.displayCutout());
            // Keep the HUD below a visible Android status bar and flush to the top in fullscreen apps.
            int top = Math.max(insets.top,
                    metrics.getWindowInsets().getInsets(WindowInsets.Type.statusBars()).top);
            area = new Rect(insets.left, top, metrics.getBounds().width() - insets.right,
                    metrics.getBounds().height() - insets.bottom);
        } else {
            Point size = new Point();
            windows.getDefaultDisplay().getRealSize(size);
            area = new Rect(0, 0, size.x, size.y);
        }
        return area;
    }

    private void updatePlacement() {
        if (panel == null || dragging) {
            return;
        }
        Rect area = movementBounds();
        updateWidth(area);
        if (topGrid()) {
            move(area, area.left, area.top);
            return;
        }
        int corner = settings.getInt(OverlaySettings.PERFORMANCE_POSITION,
                OverlaySettings.PERFORMANCE_DEFAULT_POSITION);
        boolean centered = corner == OverlaySettings.PERFORMANCE_TOP_CENTER;
        float x = settings.getFloat(OverlaySettings.PERFORMANCE_X, centered ? .5f : corner % 2);
        float y = settings.getFloat(OverlaySettings.PERFORMANCE_Y, centered ? 0f : corner / 2);
        move(area, area.left + Math.round(x * availableWidth(area)),
                area.top + Math.round(y * availableHeight(area)));
    }

    private boolean topGrid() {
        return settings.getInt(OverlaySettings.PERFORMANCE_LAYOUT, OverlaySettings.PERFORMANCE_LIST)
                == OverlaySettings.PERFORMANCE_TOP_GRID;
    }

    private void updateWidth(Rect area) {
        int maxWidth = Math.max(1, area.width());
        if (panel.getMaxWidth() != maxWidth) {
            panel.setMaxWidth(maxWidth);
        }
        // Android caps the default wrap-content width of floating windows.
        int width = WindowManager.LayoutParams.WRAP_CONTENT;
        if (topGrid()) {
            width = maxWidth;
        } else if (panel.getMaxLines() == 1) {
            int textWidth = (int) Math.ceil(Layout.getDesiredWidth(panel.getText(), panel.getPaint()));
            width = Math.min(maxWidth, textWidth + panel.getPaddingLeft() + panel.getPaddingRight() + 2);
        }
        if (placement.width != width) {
            placement.width = width;
            applyPlacement();
        }
    }

    private int availableWidth(Rect area) {
        return Math.max(0, area.width() - panel.getWidth());
    }

    private int availableHeight(Rect area) {
        return Math.max(0, area.height() - panel.getHeight());
    }

    private void move(Rect area, int x, int y) {
        int nextX = Math.max(area.left, Math.min(x, area.left + availableWidth(area)));
        int nextY = Math.max(area.top, Math.min(y, area.top + availableHeight(area)));
        if (placement.x != nextX || placement.y != nextY) {
            placement.x = nextX;
            placement.y = nextY;
            applyPlacement();
        }
    }

    private int hudScale() {
        return settings.getInt(OverlaySettings.PERFORMANCE_SCALE, 100);
    }

    private boolean drag(View view, MotionEvent event) {
        pinch.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                pinched = false;
                dragX = event.getRawX() - placement.x;
                dragY = event.getRawY() - placement.y;
                break;
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_UP:
                if (dragging && !pinched && event.getPointerCount() == 1) {
                    Rect area = movementBounds();
                    move(area, Math.round(event.getRawX() - dragX), Math.round(event.getRawY() - dragY));
                    if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                        savePosition(area);
                        dragging = false;
                    }
                }
                if (pinched && event.getActionMasked() == MotionEvent.ACTION_UP) {
                    dragging = false;
                    pinched = false;
                    settings.edit().putInt(OverlaySettings.PERFORMANCE_SCALE, Math.round(gestureScale)).apply();
                    refresh();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                pinched = false;
                render(selectedMetrics());
                dragging = false;
                updatePlacement();
                break;
            default:
                break;
        }
        return true;
    }

    private void savePosition(Rect area) {
        int width = availableWidth(area);
        int height = availableHeight(area);
        SharedPreferences.Editor editor = settings.edit();
        if (width > 0) {
            editor.putFloat(OverlaySettings.PERFORMANCE_X, (placement.x - area.left) / (float) width);
        }
        if (height > 0) {
            editor.putFloat(OverlaySettings.PERFORMANCE_Y, (placement.y - area.top) / (float) height);
        }
        editor.apply();
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private void hide() {
        handler.removeCallbacks(recoverWindow);
        PerformanceHud.Panel view = panel;
        if (view != null) {
            panel = null;
            pinched = false;
            dragging = false;
            view.animate().cancel();
            try {
                windows.removeViewImmediate(view);
            } catch (IllegalArgumentException alreadyRemoved) {
                // The system can remove an overlay while changing or disconnecting displays.
            }
        }
        frameHistory.clear();
        sampleGeneration++;
        nextStatsSample = 0;
        sampledReadings.clear();
        displayedBattery = null;
        readings.clearSnapshot();
    }

    void close() {
        closed = true;
        settings.unregisterOnSharedPreferenceChangeListener(this);
        context.unregisterReceiver(receiver);
        handler.removeCallbacks(refresh);
        worker.shutdownNow();
        hide();
    }
}
