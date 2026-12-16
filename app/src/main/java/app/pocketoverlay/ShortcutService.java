package app.pocketoverlay;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import app.pocketoverlay.OverlaySettings.Binding;

public final class ShortcutService extends AccessibilityService {
    private static final int MAX_BRIGHTNESS = 255;
    private static final int BRIGHTNESS_STEPS = 20;
    private static final int VOLUME = AudioManager.STREAM_MUSIC;

    private OverlayView.ChargeSpeed readChargeSpeed() {
        if (!settings.getBoolean(OverlaySettings.OVERLAY_CHARGING_INDICATOR, true) || !battery.isCharging()) {
            nextChargeSpeedRead = 0;
            return OverlayView.ChargeSpeed.OFF;
        }
        long now = SystemClock.uptimeMillis();
        if (now >= nextChargeSpeedRead) {
            Intent state = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            chargeSpeed = OverlayView.ChargeSpeed.fromWatts(PerformanceReadings.batteryWatts(battery, state));
            nextChargeSpeedRead = now + 1000;
        }
        return chargeSpeed;
    }

    private static final class PressedKey {
        final int device;
        final int key;
        boolean consumed;
        Binding pending;
        Runnable repeat;

        PressedKey(KeyEvent event) {
            device = event.getDeviceId();
            key = event.getKeyCode();
        }
    }

    private final List<PressedKey> pressed = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable dismiss = this::slideOut;
    private AudioManager audio;
    private WindowManager windows;
    private BatteryManager battery;
    private long nextChargeSpeedRead;
    private OverlayView.ChargeSpeed chargeSpeed = OverlayView.ChargeSpeed.OFF;
    private PowerManager power;
    private KeyguardManager keyguard;
    private KeyEvent controllerHomePress;
    private SharedPreferences settings;
    private PerformanceOverlay performanceOverlay;
    private final java.util.concurrent.ScheduledThreadPoolExecutor profileWorker =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1);
    private final RetroidFirmware profileFirmware = new RetroidFirmware();
    private PerformanceProfiles performanceProfiles;
    private AppDisplayDensity appDensity;
    private final BroadcastReceiver profileScreenChanges = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (appDensity != null) appDensity.refresh();
        }
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener profileChanges = (preferences, key) -> {
        if (PerformanceProfiles.isProfileKey(key)) performanceProfiles.profilesChanged();
        if (key != null && key.startsWith(AppDisplayDensity.PREFIX) && appDensity != null) appDensity.updateProfiles();
    };
    private NavigationShortcuts navigation;
    private ControllerRemap controllerRemap;
    private FrameLayout overlayWindow;
    private OverlayView panel;
    private boolean slidingOut;

    @Override
    protected void onServiceConnected() {
        audio = getSystemService(AudioManager.class);
        windows = getSystemService(WindowManager.class);
        battery = getSystemService(BatteryManager.class);
        power = getSystemService(PowerManager.class);
        keyguard = getSystemService(KeyguardManager.class);
        settings = OverlaySettings.open(this);
        if (performanceProfiles == null) {
            profileWorker.setRemoveOnCancelPolicy(true);
            profileWorker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            performanceProfiles = new PerformanceProfiles(this, settings, profileWorker, profileFirmware);
            settings.registerOnSharedPreferenceChangeListener(profileChanges);
            performanceProfiles.refresh();
        }
        if (appDensity == null && PerformanceProfiles.supported()) {
            AppDisplayDensity.migrate(this, settings);
            appDensity = new AppDisplayDensity(this, settings, profileWorker, profileFirmware);
            IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            screen.addAction(Intent.ACTION_SCREEN_ON);
            screen.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(profileScreenChanges, screen);
            appDensity.refresh();
        }
        if (controllerRemap == null) controllerRemap = ControllerRemap.acquire(this, settings);
        if (navigation != null) {
            navigation.clear();
        }
        navigation = new NavigationShortcuts(this, settings, handler);
        if (performanceOverlay != null) {
            performanceOverlay.close();
        }
        performanceOverlay = new PerformanceOverlay(this, settings, windows);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (GamepadTestView.captureKey(event)) return true;
        if (handleControllerHome(event)) return true;
        PressedKey existing = findPressed(event);
        if (existing == null && navigation != null) {
            if (navigation.onKeyEvent(event)) {
                return true;
            }
            if (navigation.passesBackToDroidDeck(event)) {
                return false;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (existing == null) {
                return false;
            }
            pressed.remove(existing);
            if (existing.repeat != null) {
                handler.removeCallbacks(existing.repeat);
            }
            if (existing.pending != null && !event.isCanceled() && !OverlaySettings.recordingButton
                    && Binding.forKeys(settings, KeyEvent.KEYCODE_UNKNOWN, existing.key) == existing.pending) {
                applyShortcut(existing.pending);
            }
            return existing.consumed;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0) {
            return existing != null && existing.consumed;
        }
        if (existing != null) {
            return existing.consumed;
        }
        if (OverlaySettings.recordingButton || settings == null) {
            return false;
        }

        int key = event.getKeyCode();
        PressedKey first = null;
        Binding action = null;
        // If several combo starters are held, use the most recently pressed matching one.
        for (int i = pressed.size() - 1; i >= 0; i--) {
            PressedKey candidate = pressed.get(i);
            if (candidate.key != key) {
                action = Binding.forKeys(settings, candidate.key, key);
                if (action != null) {
                    first = candidate;
                    break;
                }
            }
        }
        if (action == null) {
            action = Binding.forKeys(settings, KeyEvent.KEYCODE_UNKNOWN, key);
        }
        boolean startsCombo = Binding.startsCombo(settings, key);
        if (action == null && !startsCombo) {
            return false;
        }

        PressedKey current = new PressedKey(event);
        pressed.add(current);
        if (action == null) {
            current.consumed = settings.getBoolean(OverlaySettings.BLOCK_METER_STARTER, true)
                    && Binding.startsMeterCombo(settings, key);
            return current.consumed;
        }
        if (first == null && startsCombo) {
            // Wait for release so a single press does not fire when used to start a combo.
            current.pending = action;
            current.consumed = true;
        } else {
            if (first != null) {
                first.pending = null;
            }
            current.consumed = !action.isPerformanceShortcut();
            if (applyShortcut(action)) {
                current.consumed = true;
                startRepeat(action, first, current);
            }
        }
        return current.consumed;
    }

    private PressedKey findPressed(KeyEvent event) {
        for (PressedKey key : pressed) {
            if (key.device == event.getDeviceId() && key.key == event.getKeyCode()) {
                return key;
            }
        }
        return null;
    }

    private void startRepeat(Binding action, PressedKey first, PressedKey current) {
        if (action.isPerformanceShortcut() || !settings.getBoolean(OverlaySettings.REPEAT, true)) {
            return;
        }
        int firstKey = first == null ? KeyEvent.KEYCODE_UNKNOWN : first.key;
        current.repeat = new Runnable() {
            @Override
            public void run() {
                if (settings.getBoolean(OverlaySettings.REPEAT, true) && !OverlaySettings.recordingButton
                        && (first == null || (pressed.contains(first) && InputDevice.getDevice(first.device) != null))
                        && Binding.forKeys(settings, firstKey, current.key) == action
                        && power.isInteractive() && InputDevice.getDevice(current.device) != null
                        && applyShortcut(action)) {
                    handler.postDelayed(this, settings.getInt(
                            OverlaySettings.REPEAT_INTERVAL, OverlaySettings.DEFAULT_INTERVAL));
                }
            }
        };
        handler.postDelayed(current.repeat, settings.getInt(
                OverlaySettings.REPEAT_DELAY, OverlaySettings.DEFAULT_DELAY));
    }

    private boolean applyShortcut(Binding action) {
        boolean brightness;
        switch (action) {
            case PERFORMANCE:
                settings.edit().putBoolean(OverlaySettings.PERFORMANCE_ENABLED,
                        !settings.getBoolean(OverlaySettings.PERFORMANCE_ENABLED, false)).apply();
                return true;
            case PERFORMANCE_CYCLE:
                OverlaySettings.cyclePerformanceLayout(settings);
                return true;
            case VOLUME_UP:
                audio.adjustStreamVolume(VOLUME, AudioManager.ADJUST_RAISE, 0);
                brightness = false;
                break;
            case VOLUME_DOWN:
                audio.adjustStreamVolume(VOLUME, AudioManager.ADJUST_LOWER, 0);
                brightness = false;
                break;
            case BRIGHTNESS_UP:
            case BRIGHTNESS_DOWN:
                if (!changeBrightness(action == Binding.BRIGHTNESS_UP ? 1 : -1)) {
                    return false;
                }
                brightness = true;
                break;
            default:
                return false;
        }
        showOverlay(brightness);
        return true;
    }

    private boolean changeBrightness(int direction) {
        if (!Settings.System.canWrite(this)) {
            Toast.makeText(this, R.string.brightness_permission_needed, Toast.LENGTH_SHORT).show();
            return false;
        }
        int currentStep = Math.round((float) getBrightness() * BRIGHTNESS_STEPS / MAX_BRIGHTNESS);
        int nextStep = Math.max(0, Math.min(BRIGHTNESS_STEPS, currentStep + direction));
        int brightness = Math.max(1, Math.round((float) nextStep * MAX_BRIGHTNESS / BRIGHTNESS_STEPS));
        return Settings.System.putInt(
                getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, brightness);
    }

    private int getBrightness() {
        return Settings.System.getInt(
                getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
    }

    private void showOverlay(boolean brightness) {
        int minVolume = audio.getStreamMinVolume(VOLUME);
        int volumeSteps = Math.max(1, audio.getStreamMaxVolume(VOLUME) - minVolume);
        int segments = brightness ? BRIGHTNESS_STEPS : Math.min(20, volumeSteps);
        float level = brightness ? (float) getBrightness() / MAX_BRIGHTNESS
                : audio.isStreamMute(VOLUME) ? 0f
                : (float) (audio.getStreamVolume(VOLUME) - minVolume) / volumeSteps;
        String time = DateFormat.getTimeFormat(this).format(new Date());
        int batteryPercent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        boolean alreadyVisible = panel != null;
        if (!alreadyVisible) {
            overlayWindow = new FrameLayout(this);
            panel = new OverlayView(this);
        } else if (slidingOut) {
            panel.animate().cancel();
        }
        panel.applyTheme(settings.getInt(OverlaySettings.THEME, OverlaySettings.DARK));
        panel.update(brightness, level, segments, time, batteryPercent, readChargeSpeed(), settings);

        DisplayMetrics metrics = getResources().getDisplayMetrics();
        float scale = (float) metrics.densityDpi / OverlayView.REFERENCE_DENSITY_DPI;
        int margin = Math.round(OverlayView.TOP_INSET * scale);
        int available = Math.max(1, metrics.widthPixels - 2 * margin);
        int size = settings.getInt(OverlaySettings.SIZE, OverlaySettings.DEFAULT_SIZE);
        int width = Math.max(1, Math.min(available, Math.round(panel.designWidth() * scale * size / 100f)));
        int height = Math.max(1, Math.round(width * OverlayView.HEIGHT / panel.designWidth()));
        FrameLayout.LayoutParams panelLayout = new FrameLayout.LayoutParams(width, height);
        panelLayout.topMargin = margin;
        WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                width, height + margin,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        boolean animate = shouldAnimateOverlay();
        if (alreadyVisible) {
            panel.setLayoutParams(panelLayout);
            windows.updateViewLayout(overlayWindow, layout);
        } else {
            if (animate) {
                panel.setTranslationY(-layout.height);
            }
            overlayWindow.addView(panel, panelLayout);
            windows.addView(overlayWindow, layout);
        }
        int slideInTime = 0;
        if (!animate) {
            panel.animate().cancel();
            panel.setTranslationY(0);
        } else if (!alreadyVisible || slidingOut) {
            slideInTime = settings.getInt(OverlaySettings.SLIDE_IN, OverlaySettings.DEFAULT_SLIDE_IN);
            panel.animate().translationY(0).setDuration(slideInTime)
                    .setInterpolator(UiMotion.ENTER).start();
        }
        slidingOut = false;
        handler.removeCallbacks(dismiss);
        handler.postDelayed(dismiss, slideInTime + settings.getInt(
                OverlaySettings.DISPLAY_TIME, OverlaySettings.DEFAULT_DISPLAY_TIME));
    }

    private boolean shouldAnimateOverlay() {
        return settings.getBoolean(OverlaySettings.SLIDE, true) && UiMotion.enabled(this);
    }

    private void slideOut() {
        if (!shouldAnimateOverlay()) {
            hideOverlay();
            return;
        }
        slidingOut = true;
        panel.animate().translationY(-overlayWindow.getHeight()).setDuration(settings.getInt(
                        OverlaySettings.SLIDE_OUT, OverlaySettings.DEFAULT_SLIDE_OUT))
                .setInterpolator(UiMotion.EXIT).withEndAction(this::hideOverlay).start();
    }

    private void hideOverlay() {
        if (panel != null) {
            panel.animate().cancel();
            windows.removeViewImmediate(overlayWindow);
            overlayWindow = null;
            panel = null;
            slidingOut = false;
        }
    }

    private boolean handleControllerHome(KeyEvent event) {
        if (settings == null) return false;
        boolean available = power.isInteractive() && !keyguard.isKeyguardLocked()
                && !OverlaySettings.recordingButton;
        if (controllerHomePress != null && event.getDeviceId() == controllerHomePress.getDeviceId()
                && event.getKeyCode() == controllerHomePress.getKeyCode()
                && event.getScanCode() == controllerHomePress.getScanCode()) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                controllerHomePress = null;
                if (available && !event.isCanceled() && ControllerHomeShortcut.matches(settings, event)) {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
                return true;
            }
            if (event.getRepeatCount() > 0) return true;
            controllerHomePress = null;
        }
        if (!available || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0
                || !ControllerHomeShortcut.matches(settings, event)) return false;
        controllerHomePress = new KeyEvent(event);
        return true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (navigation != null && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getContentChangeTypes() == AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED) {
            navigation.onWindowChanged(event.getPackageName(), event.getClassName());
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (performanceProfiles != null) performanceProfiles.refresh();
            if (appDensity != null) appDensity.refresh();
            if (performanceOverlay != null && !android.text.TextUtils.equals(getPackageName(), event.getPackageName())) {
                performanceOverlay.onWindowChanged();
            }
        }
    }

    @Override
    public void onInterrupt() {
        handler.removeCallbacksAndMessages(null);
        pressed.clear();
        controllerHomePress = null;
        if (navigation != null) {
            navigation.clear();
        }
        hideOverlay();
    }

    @Override
    public void onDestroy() {
        if (appDensity != null) {
            unregisterReceiver(profileScreenChanges);
            appDensity.close();
            appDensity = null;
        }
        if (performanceProfiles != null) {
            settings.unregisterOnSharedPreferenceChangeListener(profileChanges);
            performanceProfiles.close();
        }
        profileWorker.shutdown();
        if (controllerRemap != null) {
            controllerRemap.release();
            controllerRemap = null;
        }
        onInterrupt();
        if (performanceOverlay != null) {
            performanceOverlay.close();
        }
        super.onDestroy();
    }
}
