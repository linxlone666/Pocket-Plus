package app.pocketoverlay;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.os.Build;
import android.view.View;

final class OverlayView extends View {
    // Dimensions measured in landscape at the Pocket 6's default display density.
    static final int REFERENCE_DENSITY_DPI = 369;
    static final float HEIGHT = 100f;
    static final float TOP_INSET = 36f;
    private static final float SEGMENT_PITCH = 20f;
    private static final float GAP = 12f;
    private static final float STATUS_WIDTH = 290f;
    private static final float CLOCK_INSET = 20f;
    // Reserve room for both charging bolts even when the battery is full.
    private static final float BATTERY_INSET = 118f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path symbol = new Path();
    private boolean brightness;
    private float level;
    private float meterFill;
    private ValueAnimator meterMotion;
    private int segments;
    private String time;
    private String levelLabel;
    private int batteryPercent;
    private ChargeSpeed chargeSpeed = ChargeSpeed.OFF;

    enum ChargeSpeed {
        OFF, UNKNOWN, SLOW, NORMAL, FAST;

        static ChargeSpeed fromWatts(float watts) {
            if (!Float.isFinite(watts) || watts <= 0) return UNKNOWN;
            if (watts < 5f) return SLOW;
            return watts >= 12f ? FAST : NORMAL;
        }
    }
    private boolean showBatteryFill;
    private String batteryLabel;
    private int panelColor;
    private int trackColor;
    private int brightnessColor;
    private int volumeColor;
    private int statusColor;
    private int batteryColor;

    OverlayView(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextSize(33f);
    }

    void applyTheme(int theme) {
        Context context = getContext();
        boolean dark = OverlaySettings.usesDarkColors(context, theme);
        statusColor = statusColor(context, theme, dark);
        if (theme == OverlaySettings.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            trackColor = context.getColor(dark
                    ? android.R.color.system_neutral2_600 : android.R.color.system_neutral2_200);
            brightnessColor = context.getColor(dark
                    ? android.R.color.system_accent3_200 : android.R.color.system_accent3_700);
            volumeColor = context.getColor(dark
                    ? android.R.color.system_accent1_200 : android.R.color.system_accent1_700);
            batteryColor = context.getColor(dark
                    ? android.R.color.system_accent1_500 : android.R.color.system_accent1_300);
        } else {
            if (dark) statusColor = 0xfff1f5fb;
            trackColor = dark ? 0xff485565 : 0xffc9d6e4;
            brightnessColor = dark ? 0xffffd197 : 0xff92531b;
            volumeColor = dark ? 0xff9ecbff : 0xff175da2;
            batteryColor = dark ? 0xff7494b6 : 0xff9ab8d6;
        }
        // Keep small figures readable over bright game scenes.
        panelColor = (panelColor(context, theme, dark) & 0x00ffffff) | 0xf2000000;
    }

    static int panelColor(Context context, int theme, boolean dark) {
        if (theme == OverlaySettings.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            int surface = context.getColor(dark
                    ? android.R.color.system_neutral1_800 : android.R.color.system_neutral1_50);
            return 0xde000000 | (surface & 0x00ffffff);
        }
        return dark ? 0xde1e242d : 0xdef8fbff;
    }

    static int statusColor(Context context, int theme, boolean dark) {
        if (theme == OverlaySettings.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return context.getColor(dark
                    ? android.R.color.system_neutral1_100 : android.R.color.system_neutral1_900);
        }
        return dark ? 0xffc5cfde : 0xff142133;
    }

    void update(boolean brightness, float level, int segments, String time,
            int batteryPercent, ChargeSpeed charging, SharedPreferences settings) {
        boolean sameMeter = this.brightness == brightness && this.segments == segments;
        float nextLevel = Math.max(0f, Math.min(1f, level));
        if (!sameMeter || nextLevel != this.level) {
            if (meterMotion != null) meterMotion.cancel();
            int filled = Math.round(nextLevel * segments);
            if (sameMeter && isAttachedToWindow() && UiMotion.enabled(getContext())
                    && settings.getBoolean(OverlaySettings.SLIDE, true)) {
                meterMotion = ValueAnimator.ofFloat(meterFill, filled);
                meterMotion.setDuration(110);
                meterMotion.setInterpolator(UiMotion.ENTER);
                meterMotion.addUpdateListener(animation -> {
                    meterFill = (float) animation.getAnimatedValue();
                    invalidate();
                });
                meterMotion.start();
            } else {
                meterFill = filled;
            }
        }
        this.brightness = brightness;
        this.level = nextLevel;
        int percent = nextLevel == 0f ? 0 : Math.max(1, Math.round(nextLevel * 100));
        levelLabel = getContext().getString(R.string.performance_percent, percent);
        this.segments = segments;
        this.time = time;
        this.batteryPercent = batteryPercent;
        chargeSpeed = settings.getBoolean(OverlaySettings.OVERLAY_CHARGING_INDICATOR, true)
                ? charging : ChargeSpeed.OFF;
        showBatteryFill = settings.getBoolean(OverlaySettings.OVERLAY_BATTERY_FILL, true);
        boolean showBatteryPercent = settings.getBoolean(OverlaySettings.OVERLAY_BATTERY_PERCENT, false);
        batteryLabel = showBatteryPercent && batteryPercent >= 0 && batteryPercent <= 100
                ? getContext().getString(R.string.battery_percentage_value, batteryPercent) : null;
        invalidate();
    }

    float designWidth() {
        return meterWidth() + GAP + STATUS_WIDTH;
    }

    private float meterWidth() {
        // Fixed label slot prevents horizontal jumps at 9%, 10% and 100%.
        return 196f + SEGMENT_PITCH * segments;
    }

    @Override
    protected void onDetachedFromWindow() {
        if (meterMotion != null) {
            meterMotion.cancel();
            meterMotion = null;
        }
        meterFill = Math.round(level * segments);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.save();
        float scale = getWidth() / designWidth();
        canvas.scale(scale, scale);

        float statusLeft = meterWidth() + GAP;
        paint.setColor(panelColor);
        canvas.drawRoundRect(0, 0, meterWidth(), HEIGHT, 26, 26, paint);
        canvas.drawRoundRect(statusLeft, 0, designWidth(), HEIGHT, 26, 26, paint);

        int meterColor = brightness ? brightnessColor : volumeColor;
        paint.setColor(meterColor);
        drawMeterIcon(canvas);
        for (int index = 0; index < segments; index++) {
            float fill = meterFill - index;
            float x = 92f + SEGMENT_PITCH * index;
            if (fill < 1f) {
                paint.setColor(trackColor);
                canvas.drawRoundRect(x, 28, x + 16, 72, 5, 5, paint);
            }
            if (fill > 0f) {
                paint.setColor(meterColor);
                paint.setAlpha(Math.round(Color.alpha(meterColor) * Math.min(fill, 1f)));
                canvas.drawRoundRect(x, 28, x + 16, 72, 5, 5, paint);
            }
        }

        float baseline = HEIGHT / 2f - (paint.ascent() + paint.descent()) / 2f;
        paint.setColor(meterColor);
        drawCenteredValue(canvas, levelLabel, meterWidth() - 96, 80, baseline);
        paint.setColor(statusColor);
        float clockWidth = STATUS_WIDTH - CLOCK_INSET - BATTERY_INSET - 16;
        drawCenteredValue(canvas, time, statusLeft + CLOCK_INSET, clockWidth, baseline);
        drawBattery(canvas, designWidth() - BATTERY_INSET);
        canvas.restore();
    }

    private void drawCenteredValue(Canvas canvas, String value, float left, float width, float baseline) {
        float measured = paint.measureText(value);
        paint.setTextScaleX(Math.min(1f, width / measured));
        canvas.drawText(value, left + Math.max(0f, width - measured) / 2f, baseline, paint);
        paint.setTextScaleX(1f);
    }

    private void drawMeterIcon(Canvas canvas) {
        if (brightness) {
            drawSun(canvas);
            return;
        }

        symbol.reset();
        symbol.moveTo(38, 43);
        symbol.lineTo(45, 43);
        symbol.lineTo(56, 33);
        symbol.lineTo(56, 67);
        symbol.lineTo(45, 57);
        symbol.lineTo(38, 57);
        symbol.close();
        canvas.drawPath(symbol, paint);

        paint.setStrokeWidth(3f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        if (level == 0f) {
            canvas.drawLine(64, 45, 74, 55, paint);
            canvas.drawLine(64, 55, 74, 45, paint);
        } else {
            paint.setStyle(Paint.Style.STROKE);
            int waves = (int) Math.ceil(level * 3);
            for (int wave = 0; wave < waves; wave++) {
                float radius = 10f + 7f * wave;
                canvas.drawArc(55 - radius, 50 - radius, 55 + radius, 50 + radius,
                        -47, 94, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawSun(Canvas canvas) {
        float radius = 8f + 4f * level;
        canvas.drawCircle(59, 50, radius, paint);
        paint.setStrokeWidth(3f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.save();
        for (int ray = 0; ray < 8; ray++) {
            canvas.drawLine(59, 50 - radius - 4, 59, 50 - radius - 7 - 4 * level, paint);
            canvas.rotate(45, 59, 50);
        }
        canvas.restore();
        paint.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawBattery(Canvas canvas, float left) {
        canvas.save();
        canvas.translate(left, 0);
        paint.setColor(statusColor);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3f);
        canvas.drawRoundRect(0, 31, 68, 69, 7, 7, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawRoundRect(70, 43, 75, 57, 2, 2, paint);

        boolean filled = showBatteryFill && batteryPercent > 0 && batteryPercent <= 100;
        if (filled) {
            paint.setColor(batteryColor);
            canvas.drawRoundRect(5, 35, 5 + 58f * batteryPercent / 100f, 65, 4, 4, paint);
        }
        if (batteryLabel != null) {
            drawBatteryLabel(canvas, filled);
        }
        if (chargeSpeed != ChargeSpeed.OFF) {
            paint.setColor(volumeColor);
            if (chargeSpeed == ChargeSpeed.FAST) {
                drawChargeBolt(canvas, 77f, 34f, .92f);
                drawChargeBolt(canvas, 89f, 46f, .66f);
            } else {
                if (chargeSpeed == ChargeSpeed.SLOW) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setStrokeJoin(Paint.Join.ROUND);
                }
                drawChargeBolt(canvas, 81f, 37f, 1f);
                paint.setStyle(Paint.Style.FILL);
            }
        }
        canvas.restore();
    }

    private void drawChargeBolt(Canvas canvas, float x, float y, float scale) {
        symbol.reset();
        symbol.moveTo(x + 13f * scale, y);
        symbol.lineTo(x, y + 15f * scale);
        symbol.lineTo(x + 7f * scale, y + 15f * scale);
        symbol.lineTo(x + 4f * scale, y + 26f * scale);
        symbol.lineTo(x + 18f * scale, y + 10f * scale);
        symbol.lineTo(x + 11f * scale, y + 10f * scale);
        symbol.close();
        canvas.drawPath(symbol, paint);
    }

    private void drawBatteryLabel(Canvas canvas, boolean filled) {
        paint.setTextSize(24f);
        float textWidth = paint.measureText(batteryLabel);
        float textScale = Math.min(1f, 58f / textWidth);
        paint.setTextScaleX(textScale);
        float left = (68f - textWidth * textScale) / 2f;
        float baseline = HEIGHT / 2f - (paint.ascent() + paint.descent()) / 2f;
        if (filled) {
            // Keep the text legible where it crosses the boundary of the colored fill.
            paint.setColor(panelColor | 0xff000000);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            canvas.drawText(batteryLabel, left, baseline, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setColor(statusColor);
        canvas.drawText(batteryLabel, left, baseline, paint);
        paint.setTextScaleX(1f);
        paint.setTextSize(33f);
    }
}
