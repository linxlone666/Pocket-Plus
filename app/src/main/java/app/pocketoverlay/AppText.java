package app.pocketoverlay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.text.Layout;
import android.text.TextPaint;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;

final class AppText {
    private static final Paint DARK_OUTLINE = outlinePaint(0xe6000000);
    private static final Paint LIGHT_OUTLINE = outlinePaint(0xe6ffffff);

    private AppText() {}

    private static Paint outlinePaint(int color) {
        Paint paint = new Paint();
        paint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        return paint;
    }

    private static void drawOutline(TextView view, Canvas canvas) {
        Layout layout = view.getLayout();
        if (layout == null || layout.getText().length() == 0 || view.getBaseline() < 0) return;

        int scrollX = view.getScrollX();
        int scrollY = view.getScrollY();
        float width = view.getResources().getDisplayMetrics().density * 1.15f;
        int left = view.getCompoundPaddingLeft();
        int right = view.getWidth() - view.getCompoundPaddingRight();
        if (right <= left) return;

        Paint outline = Color.luminance(view.getCurrentTextColor()) > .35f ? DARK_OUTLINE : LIGHT_OUTLINE;
        int layer = canvas.saveLayer(scrollX + left - width, scrollY,
                scrollX + right + width, scrollY + view.getHeight(), outline);
        TextPaint paint = layout.getPaint();
        Paint.Style previousStyle = paint.getStyle();
        float previousWidth = paint.getStrokeWidth();
        try {
            canvas.translate(left, view.getBaseline() - layout.getLineBaseline(0));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(width);
            layout.draw(canvas);
        } finally {
            paint.setStyle(previousStyle);
            paint.setStrokeWidth(previousWidth);
            canvas.restoreToCount(layer);
        }
    }

    static final class Label extends TextView {
        Label(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            drawOutline(this, canvas);
            super.onDraw(canvas);
        }
    }

    static final class Action extends Button {
        Action(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            drawOutline(this, canvas);
            super.onDraw(canvas);
        }
    }

    static final class Check extends CheckBox {
        Check(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            drawOutline(this, canvas);
            super.onDraw(canvas);
        }
    }

    static final class Toggle extends Switch {
        Toggle(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            drawOutline(this, canvas);
            super.onDraw(canvas);
        }
    }

    static final class Field extends EditText {
        Field(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            drawOutline(this, canvas);
            super.onDraw(canvas);
        }
    }
}
