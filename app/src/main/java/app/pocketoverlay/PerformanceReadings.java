package app.pocketoverlay;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;

import java.util.EnumMap;

final class PerformanceReadings {
    private final EnumMap<PerformanceMetric, String> displayedValues = new EnumMap<>(PerformanceMetric.class);
    private boolean usingSnapshot;
    private final Context context;
    private final SharedPreferences settings;
    private final ActivityManager activity;
    private final DisplayManager displays;
    private final BatteryManager batteryManager;
    private static final int BATTERY_SAMPLE_INTERVAL_MS = 1_000;
    private static final int MIN_ESTIMATE_MICROAMPS = 50_000;
    private static final long CURRENT_SMOOTHING_MS = 30_000;
    private long batterySampleAt = -1;
    private int sampledStatus, sampledPlugged, sampledCurrent;
    private float sampledWatts;
    private String sampledBatteryTime;
    private double averageCurrent;
    private long lastCurrentSample;
    private int lastBatteryStatus;
    private final ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();

    PerformanceReadings(Context context) {
        this.context = context;
        settings = OverlaySettings.open(context);
        activity = context.getSystemService(ActivityManager.class);
        displays = context.getSystemService(DisplayManager.class);
        batteryManager = context.getSystemService(BatteryManager.class);
    }

    void snapshot(int metrics, Intent battery, Bundle sample) {
        clearSnapshot();
        for (PerformanceMetric metric : PerformanceMetric.values()) {
            if (metric.selected(metrics)) displayedValues.put(metric, readValue(metric, battery, sample));
        }
    }

    void clearSnapshot() {
        displayedValues.clear();
        usingSnapshot = true;
    }

    String value(PerformanceMetric metric, Intent battery, Bundle sample) {
        return usingSnapshot ? displayedValues.getOrDefault(metric, "—") : readValue(metric, battery, sample);
    }

    private String readValue(PerformanceMetric metric, Intent battery, Bundle sample) {
        if (metric == PerformanceMetric.MEMORY) {
            activity.getMemoryInfo(memory);
            if (memory.totalMem <= 0) {
                return "—";
            }
            long used = Math.max(0, memory.totalMem - memory.availMem);
            double gib = 1024.0 * 1024 * 1024;
            return ramValue(100.0 * used / memory.totalMem, used / gib, memory.totalMem / gib);
        }
        if (metric == PerformanceMetric.BATTERY_TIME) {
            updateBatterySample(battery);
            if (sampledBatteryTime == null) sampledBatteryTime = estimateBatteryTime(battery);
            return sampledBatteryTime;
        }
        if (metric == PerformanceMetric.FAN) {
            return fanValue(sample);
        }
        float value = reading(metric, battery, sample);
        if (!Float.isFinite(value)) {
            return "—";
        }
        switch (metric) {
            case POWER:
                int wattsFormat = sampledStatus == BatteryManager.BATTERY_STATUS_CHARGING
                        ? R.string.performance_charging_watts : R.string.performance_watts;
                return context.getString(wattsFormat, Math.abs(value));
            case CPU_TEMPERATURE:
            case GPU_TEMPERATURE:
            case BATTERY_TEMPERATURE:
                return temperatureValue(value);
            case REFRESH_RATE:
                return context.getString(R.string.performance_hertz, Math.round(value));
            case FPS:
                return Integer.toString(Math.round(value));
            default:
                return context.getString(R.string.performance_percent, Math.round(value));
        }
    }

    String ramTemplate() {
        return ramValue(100, 99, 99);
    }

    String temperatureTemplate() {
        return temperatureValue(99);
    }

    private String ramValue(double percent, double used, double total) {
        int decimals = OverlaySettings.ramDecimals(settings);
        switch (OverlaySettings.ramFormat(settings)) {
            case OverlaySettings.RAM_USED_ONLY:
                return context.getString(R.string.performance_ram_used_gib, decimal(used, decimals));
            case OverlaySettings.RAM_USED_TOTAL:
                return context.getString(R.string.performance_ram_gib, decimal(used, decimals), decimal(total, decimals));
            default:
                return context.getString(R.string.performance_ram_percent, decimal(percent, decimals));
        }
    }

    private String temperatureValue(double temperature) {
        return context.getString(R.string.performance_degrees,
                decimal(temperature, OverlaySettings.temperatureDecimals(settings)));
    }

    private String decimal(double value, int decimals) {
        return String.format(context.getResources().getConfiguration().getLocales().get(0),
                "%." + decimals + "f", value);
    }

    private String fanValue(Bundle sample) {
        float duty = sample.getFloat(Integer.toString(PerformanceMetric.FAN.bit), Float.NaN);
        float rpm = sample.getFloat(PerformanceStats.FAN_RPM, Float.NaN);
        String percentage = Float.isFinite(duty)
                ? context.getString(R.string.performance_percent, Math.round(duty)) : "—";
        String speed = Float.isFinite(rpm)
                ? context.getString(R.string.performance_rpm, Math.round(rpm)) : "—";
        switch (OverlaySettings.fanFormat(settings)) {
            case OverlaySettings.FAN_RPM_ONLY:
                return speed;
            case OverlaySettings.FAN_PERCENTAGE_AND_RPM:
                return Float.isFinite(duty) || Float.isFinite(rpm)
                        ? context.getString(R.string.performance_fan_combined, percentage, speed) : "—";
            default:
                return percentage;
        }
    }

    private float reading(PerformanceMetric metric, Intent battery, Bundle sample) {
        switch (metric) {
            case REFRESH_RATE:
                Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
                return display == null ? Float.NaN : display.getMode().getRefreshRate();
            case BATTERY:
                int level = extra(battery, BatteryManager.EXTRA_LEVEL);
                int scale = extra(battery, BatteryManager.EXTRA_SCALE);
                return level >= 0 && scale > 0 ? 100f * level / scale : Float.NaN;
            case BATTERY_TEMPERATURE:
                int temperature = extra(battery, BatteryManager.EXTRA_TEMPERATURE);
                return temperature == Integer.MIN_VALUE ? Float.NaN : temperature / 10f;
            case POWER:
                updateBatterySample(battery);
                return sampledWatts;
            default:
                return sample.getFloat(Integer.toString(metric.bit), Float.NaN);
        }
    }

    private void updateBatterySample(Intent battery) {
        long now = SystemClock.elapsedRealtime();
        int status = extra(battery, BatteryManager.EXTRA_STATUS);
        int plugged = extra(battery, BatteryManager.EXTRA_PLUGGED);
        if (batterySampleAt >= 0 && now - batterySampleAt < BATTERY_SAMPLE_INTERVAL_MS
                && status == sampledStatus && plugged == sampledPlugged) {
            return;
        }
        if (plugged != sampledPlugged) lastCurrentSample = 0;
        batterySampleAt = now;
        sampledStatus = status;
        sampledPlugged = plugged;
        sampledCurrent = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        sampledWatts = batteryWatts(battery, sampledCurrent);
        sampledBatteryTime = null;
    }

    static float batteryWatts(BatteryManager manager, Intent battery) {
        return batteryWatts(battery, manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW));
    }

    private static float batteryWatts(Intent battery, int current) {
        int voltage = extra(battery, BatteryManager.EXTRA_VOLTAGE);
        return voltage > 0 && current != Integer.MIN_VALUE ? voltage * (current / 1_000_000_000f) : Float.NaN;
    }

    static boolean externallyPowered(Intent battery) {
        return extra(battery, BatteryManager.EXTRA_PLUGGED) > 0;
    }

    static boolean poweredWithoutCharging(Intent battery) {
        int state = extra(battery, BatteryManager.EXTRA_STATUS);
        return externallyPowered(battery)
                && (state == BatteryManager.BATTERY_STATUS_NOT_CHARGING
                        || state == BatteryManager.BATTERY_STATUS_DISCHARGING
                        || state == BatteryManager.BATTERY_STATUS_FULL);
    }

    private String estimateBatteryTime(Intent battery) {
        int status = sampledStatus;
        if (status == BatteryManager.BATTERY_STATUS_FULL) {
            lastCurrentSample = 0;
            return context.getString(R.string.performance_battery_full);
        }

        if (poweredWithoutCharging(battery)) {
            lastCurrentSample = 0;
            return "—";
        }
        int current = sampledCurrent;
        int charge = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
        if (current == Integer.MIN_VALUE || charge <= 0) {
            lastCurrentSample = 0;
            return "—";
        }
        long now = batterySampleAt;
        long elapsed = now - lastCurrentSample;
        if (lastCurrentSample == 0 || elapsed >= CURRENT_SMOOTHING_MS || status != lastBatteryStatus) {
            averageCurrent = current;
        } else {
            double weight = 1 - Math.exp(-elapsed / (double) CURRENT_SMOOTHING_MS);
            averageCurrent += weight * (current - averageCurrent);
        }
        lastCurrentSample = now;
        lastBatteryStatus = status;
        double rate = Math.abs(averageCurrent);
        if (rate < MIN_ESTIMATE_MICROAMPS) {
            return "—";
        }

        boolean charging = averageCurrent > 0;
        double capacity = charge;
        if (charging) {
            int level = extra(battery, BatteryManager.EXTRA_LEVEL);
            int scale = extra(battery, BatteryManager.EXTRA_SCALE);
            if (level <= 0 || scale <= 0 || level > scale) {
                return "—";
            }
            if (level == scale) {
                return context.getString(R.string.performance_battery_full);
            }
            boolean limitAt80 = Settings.System.getInt(context.getContentResolver(),
                    "percent_80_charge_limit", 0) == 1;
            int targetLevel = limitAt80 ? Math.round(scale * 0.8f) : scale;
            if (level >= targetLevel) {
                return limitAt80 ? context.getString(R.string.performance_charge_limit_reached)
                        : context.getString(R.string.performance_battery_full);
            }
            capacity = charge * ((targetLevel - level) / (double) level);
            if (limitAt80) {
                return formatBatteryTime(Math.max(1, Math.round(60 * capacity / rate)), true, true);
            }
        }
        return formatBatteryTime(Math.max(1, Math.round(60 * capacity / rate)), charging);
    }

    private String formatBatteryTime(long minutes, boolean charging) {
        return formatBatteryTime(minutes, charging, false);
    }

    private String formatBatteryTime(long minutes, boolean charging, boolean limitedTo80) {
        int format = !charging ? R.string.performance_runtime
                : limitedTo80 ? R.string.performance_charge_time_to_80 : R.string.performance_charge_time;
        return context.getString(format, minutes / 60, minutes % 60);
    }

    private static int extra(Intent battery, String name) {
        return battery == null ? Integer.MIN_VALUE : battery.getIntExtra(name, Integer.MIN_VALUE);
    }
}
