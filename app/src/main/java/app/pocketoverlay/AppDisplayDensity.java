package app.pocketoverlay;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class AppDisplayDensity {
    static final String PREFIX = "app_display_density_";
    static final int MIN_DPI = 200;
    static final int MAX_DPI = 600;
    static final int TABLET_DPI = 275;
    private static final String PREVIOUS = "profile_density_previous";
    private static final String APPLIED = "profile_density_applied";
    private static final String FORCED_DENSITY = "display_density_forced";
    private static final long PICTURE_IN_PICTURE_TRANSITION_MS = 1_200;

    private final Context context;
    private final SharedPreferences settings;
    private final RetroidFirmware firmware = new RetroidFirmware();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> pending;
    private volatile boolean configured;
    private String pendingForeground;
    private long densityChangeAfter;

    AppDisplayDensity(Context context, SharedPreferences settings) {
        this.context = context;
        this.settings = settings;
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        updateProfiles();
    }

    static synchronized void migrate(Context context, SharedPreferences settings) {
        String oldToggle = "youtube_tablet_layout";
        String oldPrevious = "youtube_previous_display_density";
        if (!settings.contains(oldToggle) && !settings.contains(oldPrevious)) return;
        SharedPreferences.Editor edit = settings.edit();
        if (settings.getBoolean(oldToggle, false)) {
            for (String app : new String[]{"app.revanced.android.youtube", "com.google.android.youtube"}) {
                if (!settings.contains(PREFIX + app)
                        && context.getPackageManager().getLaunchIntentForPackage(app) != null) {
                    edit.putInt(PREFIX + app, TABLET_DPI);
                }
            }
        }
        if (settings.contains(oldPrevious) && !settings.contains(PREVIOUS)) {
            edit.putInt(PREVIOUS, settings.getInt(oldPrevious, 0)).putInt(APPLIED, TABLET_DPI);
        }
        edit.remove(oldToggle).remove(oldPrevious).commit();
    }

    static int get(SharedPreferences settings, String app) {
        return settings.getInt(PREFIX + app, 0);
    }

    static void save(SharedPreferences settings, String app, int dpi) {
        PerformanceProfiles.add(settings, app);
        SharedPreferences.Editor edit = settings.edit();
        if (dpi >= MIN_DPI && dpi <= MAX_DPI) edit.putInt(PREFIX + app, dpi);
        else edit.remove(PREFIX + app);
        edit.apply();
    }

    void updateProfiles() {
        configured = settings.getAll().keySet().stream().anyMatch(key -> key.startsWith(PREFIX));
        refresh();
    }

    void refresh() {
        if (worker.isShutdown() || (!configured && !settings.contains(PREVIOUS))) return;
        if (pending != null) pending.cancel(false);
        pending = worker.schedule(this::update, 180, TimeUnit.MILLISECONDS);
    }

    private void update() {
        if (!configured || !context.getSystemService(PowerManager.class).isInteractive()
                || context.getSystemService(KeyguardManager.class).isKeyguardLocked()) {
            pendingForeground = null;
            restore();
            return;
        }
        String activity = firmware.foregroundActivity();
        int separator = activity.indexOf('/');
        if (separator <= 0) return;
        String foreground = activity.substring(0, separator);
        int target = get(settings, foreground);
        int current = currentDensity();
        if (target != current && current == settings.getInt(APPLIED, -1)) {
            long now = SystemClock.uptimeMillis();
            if (!foreground.equals(pendingForeground)) {
                pendingForeground = foreground;
                densityChangeAfter = now + PICTURE_IN_PICTURE_TRANSITION_MS;
                // Let Android finish pinning the previous activity before changing display metrics.
                worker.schedule(this::update, PICTURE_IN_PICTURE_TRANSITION_MS, TimeUnit.MILLISECONDS);
                return;
            }
            if (now < densityChangeAfter) return;
        }
        pendingForeground = null;
        if (target <= 0) {
            restore();
            return;
        }

        if (current == target) return;
        int previous = current == settings.getInt(APPLIED, -1)
                ? settings.getInt(PREVIOUS, current) : current;
        if (settings.edit().putInt(PREVIOUS, previous).putInt(APPLIED, target).commit()
                && !writeDensity(target)) {
            // The write failed. Keep tracking any previous override that is still active.
            if (current == previous) settings.edit().remove(PREVIOUS).remove(APPLIED).commit();
            else settings.edit().putInt(APPLIED, current).commit();
        }
    }

    void close() {
        if (pending != null) pending.cancel(false);
        worker.execute(this::restore);
        worker.shutdown();
    }

    private void restore() {
        if (!settings.contains(PREVIOUS)) return;
        int previous = settings.getInt(PREVIOUS, 0);
        int current = currentDensity();
        if (current == settings.getInt(APPLIED, -1) && previous != current
                && !writeDensity(previous)) return;
        settings.edit().remove(PREVIOUS).remove(APPLIED).commit();
    }

    private boolean writeDensity(int density) {
        firmware.query(density > 0 ? "wm density " + density : "wm density reset");
        boolean applied = currentDensity() == density;
        if (!applied) Log.w("PocketAppDensity", "Could not apply display density " + density);
        return applied;
    }

    private int currentDensity() {
        return Settings.Secure.getInt(context.getContentResolver(), FORCED_DENSITY, 0);
    }
}
