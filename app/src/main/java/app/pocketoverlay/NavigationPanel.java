package app.pocketoverlay;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

final class NavigationPanel extends LinearLayout {
    private final int foreground;
    private final int accent;
    private final List<View> actionTiles = new ArrayList<>();
    private LinearLayout menuRow;
    private Typeface inter;
    private Runnable pendingPress;

    private Typeface inter() {
        if (inter == null) inter = getResources().getFont(R.font.inter);
        return inter;
    }

    private void cancelPress() {
        if (pendingPress != null) removeCallbacks(pendingPress);
        pendingPress = null;
        pendingQuickTile = null;
    }
    private boolean compact;
    private final SparseArray<View> shortcutViews = new SparseArray<>();
    private Runnable outside;
    private IntConsumer horizontal;
    private int hat;
    private LinearLayout header;
    private int title;
    private boolean titleChanged;
    private View firstChoice;
    private View currentChoice;
    private View pendingQuickTile;
    private Rect pressedQuickBounds;
    private Rect quickRevealFrom;
    private int quickRevealWindowWidth;
    private int quickActionIndex;
    private ValueAnimator quickReveal;
    private final Rect quickClip = new Rect();

    NavigationPanel(Context context, SharedPreferences settings, int title, int detail) {
        this(context, settings, title, detail, false);
    }

    NavigationPanel(Context context, SharedPreferences settings, int title, int detail, boolean compact) {
        super(context);
        this.compact = compact;
        setOrientation(VERTICAL);
        setPadding(dp(compact ? 7 : 14), dp(compact ? 5 : 9),
                dp(compact ? 7 : 14), dp(compact ? 7 : 10));
        int theme = settings.getInt(OverlaySettings.THEME, OverlaySettings.DARK);
        boolean dark = OverlaySettings.usesDarkColors(context, theme);
        foreground = compact && dark && theme != OverlaySettings.MATERIAL_YOU
                ? 0xfff1f5fb : OverlayView.statusColor(context, theme, dark);
        accent = theme == OverlaySettings.MATERIAL_YOU && android.os.Build.VERSION.SDK_INT >= 31
                ? context.getColor(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_700)
                : dark ? 0xff9ecbff : 0xff175da2;
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(0xff000000 | OverlayView.panelColor(context, theme, dark));
        fill.setCornerRadius(dp(14));
        if (compact) fill.setStroke(dp(1), 0x60000000 | (accent & 0x00ffffff));
        setBackground(fill);
        setClipToOutline(true);
        setContent(title, detail);
    }

    private NavigationPanel(Context context, int foreground, int accent) {
        super(context);
        this.foreground = foreground;
        this.accent = accent;
        setOrientation(VERTICAL);
    }

    NavigationPanel controlColumn() {
        NavigationPanel column = new NavigationPanel(getContext(), foreground, accent);
        column.compact = compact;
        return column;
    }

    boolean isCompact() {
        return compact;
    }

    int foregroundColor() {
        return foreground;
    }

    void setContent(int title, int detail) {
        titleChanged = this.title != 0 && this.title != title;
        if (compact) {
            resetQuickReveal();
            if (titleChanged && pressedQuickBounds != null) {
                quickRevealFrom = pressedQuickBounds;
                quickRevealWindowWidth = getWidth();
            }
        }
        this.title = title;
        if (compact) setPadding(dp(7), dp(4), dp(7), dp(5));
        shortcutViews.clear();
        removeAllViews();
        actionTiles.clear();
        cancelPress();
        firstChoice = null;
        currentChoice = null;
        header = new LinearLayout(getContext());
        header.setGravity(Gravity.CENTER_VERTICAL);
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        TextView heading = label(14);
        if (compact) {
            setAccessibilityPaneTitle(getContext().getString(title));
            heading.setMaxLines(1);
            heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
            heading.setAutoSizeTextTypeUniformWithConfiguration(11, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            heading.setPaddingRelative(dp(5), 0, dp(4), 0);
            header.setMinimumHeight(dp(30));
        }
        heading.setAccessibilityHeading(true);
        heading.setText(title);
        heading.setTypeface(inter(), Typeface.BOLD);
        header.addView(heading, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        if (detail != 0) {
            TextView hint = label(12);
            hint.setText(detail);
            hint.setAlpha(0.8f);
            addView(hint);
        }
    }

    void setParentTitle(int parent) {
        TextView heading = (TextView) header.getChildAt(0);
        String prefix = getContext().getString(parent) + "  ›  ";
        android.text.SpannableString path = new android.text.SpannableString(prefix + heading.getText());
        path.setSpan(new android.text.style.ForegroundColorSpan(accent), 0, prefix.length(), 0);
        path.setSpan(new android.text.style.RelativeSizeSpan(.85f), 0, prefix.length(), 0);
        heading.setText(path);
    }

    // Keep Back visible if the lighting editor or enlarged text exceeds the window.
    void scrollBody() {
        ScrollView scroll = new ScrollView(getContext());
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        while (getChildCount() > 1) {
            View child = getChildAt(1);
            removeViewAt(1);
            body.addView(child);
        }
        scroll.setDefaultFocusHighlightEnabled(false);
        scroll.addView(body);
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    void focusAction(int index) {
        if (index >= 0 && index < actionTiles.size()) actionTiles.get(index).requestFocus();
    }

    int lastQuickAction() {
        return quickActionIndex;
    }

    void animateEntrance() {
        animateContents(true, true);
    }

    void animateContentChange() {
        boolean newPage = titleChanged;
        titleChanged = false;
        if (quickRevealFrom != null) {
            requestLayout();
        }
        animateContents(newPage, false);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        Rect origin = quickRevealFrom;
        quickRevealFrom = null;
        if (origin == null) return;

        int width = right - left;
        // The centered window has moved by half the width change.
        origin.offset((width - quickRevealWindowWidth) / 2, 0);
        int height = bottom - top;
        quickClip.set(origin.left, Math.min(origin.top, height),
                origin.right, Math.min(origin.bottom, height));
        setClipBounds(quickClip);
        int startTop = quickClip.top;
        int startBottom = quickClip.bottom;
        quickReveal = ValueAnimator.ofFloat(0f, 1f);
        quickReveal.setDuration(180);
        quickReveal.setInterpolator(UiMotion.ENTER);
        quickReveal.addUpdateListener(animation -> {
            float progress = (float) animation.getAnimatedValue();
            if (progress >= 1f) {
                setClipBounds(null);
            } else {
                float remaining = 1f - progress;
                quickClip.set(Math.round(origin.left * remaining),
                        Math.round(startTop * remaining),
                        origin.right + Math.round((width - origin.right) * progress),
                        startBottom + Math.round((height - startBottom) * progress));
                setClipBounds(quickClip);
            }
        });
        quickReveal.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelPress();
        menuRow = null;
        resetQuickReveal();
        super.onDetachedFromWindow();
    }

    private void resetQuickReveal() {
        quickRevealFrom = null;
        if (quickReveal != null) {
            quickReveal.cancel();
            quickReveal = null;
        }
        if (getClipBounds() != null) setClipBounds(null);
    }

    private void animateContents(boolean newPage, boolean enteringWindow) {
        if (!UiMotion.enabled(getContext())) return;
        if (compact) {
            if (newPage && !enteringWindow) {
                for (int i = 0; i < getChildCount(); i++) {
                    UiMotion.reveal(getChildAt(i), .58f, 0, 125);
                }
            }
            return;
        }
        if (newPage) {
            UiMotion.reveal(header, enteringWindow ? .35f : 1f, 4, 175);
            for (int i = 1; i < getChildCount(); i++) {
                UiMotion.reveal(getChildAt(i), enteringWindow ? .8f : 1f, 2, 155);
            }
        }
        for (int i = 0; i < actionTiles.size(); i++) {
            View tile = actionTiles.get(i);
            tile.setAlpha(enteringWindow ? .22f : 1f);
            tile.setTranslationY(dp(newPage ? 8 : 2));
            tile.animate().alpha(1f).translationY(0f)
                    .setStartDelay(newPage ? Math.min(i, 5) * 22L : 0L)
                    .setDuration(newPage ? 190 : 120).setInterpolator(UiMotion.ENTER).start();
        }
    }

    void pulseAction(int index) {
        if (index >= 0 && index < actionTiles.size()) pulse(actionTiles.get(index));
    }

    void activateAction(int index) {
        if (index >= 0 && index < actionTiles.size()) actionTiles.get(index).performClick();
    }

    void bindShortcut(int key, View view) {
        shortcutViews.put(key, view);
    }

    boolean activateShortcut(int key, boolean firstPress) {
        View view = shortcutViews.get(key);
        if (view == null || !view.isShown()) return false;
        if (firstPress) view.performClick();
        return true;
    }

    private void runQuickAction(View tile, Runnable action) {
        if (!UiMotion.enabled(getContext())) {
            action.run();
            return;
        }
        if (pendingQuickTile != null) return;
        pendingQuickTile = tile;
        pulse(tile);
        pendingPress = () -> {
            pendingPress = null;
            if (pendingQuickTile != tile) return;
            pendingQuickTile = null;
            if (!tile.isAttachedToWindow()) return;
            Rect origin = new Rect(0, 0, tile.getWidth(), tile.getHeight());
            if (compact && !origin.isEmpty()) {
                offsetDescendantRectToMyCoords(tile, origin);
                pressedQuickBounds = origin;
            }
            try {
                action.run();
            } finally {
                pressedQuickBounds = null;
            }
        };
        postDelayed(pendingPress, compact ? 55 : 105);
    }

    private void pulse(View view) {
        if (!UiMotion.enabled(getContext())) return;
        Drawable previous = view.getForeground();
        if (previous != null) return;
        GradientDrawable highlight = new GradientDrawable();
        highlight.setColor(0x42000000 | (accent & 0x00ffffff));
        highlight.setCornerRadius(dp(7));
        view.setForeground(highlight);
        ValueAnimator fade = ValueAnimator.ofInt(255, 0);
        fade.setInterpolator(UiMotion.ENTER);
        fade.setDuration(compact ? 145 : 250);
        fade.addUpdateListener(animation -> {
            int alpha = (int) animation.getAnimatedValue();
            highlight.setAlpha(alpha);
            if (alpha == 0 && view.getForeground() == highlight) view.setForeground(null);
        });
        fade.start();
    }

    void setHeaderControl(View control) {
        header.addView(control, new LayoutParams(LayoutParams.WRAP_CONTENT, dp(compact ? 28 : 40)));
    }

    void addShortcutStrip(int[] keys, int[] labels, int[] icons, Runnable[] actions) {
        // The pane title remains available to accessibility services.
        header.setVisibility(GONE);
        setPadding(dp(6), dp(4), dp(6), dp(4));
        // Only the root menu is static. Folder status and picker rows are dynamic.
        if (title == R.string.navigation_menu && menuRow != null) {
            if (menuRow.getParent() instanceof LinearLayout) {
                ((LinearLayout) menuRow.getParent()).removeView(menuRow);
            }
            addView(menuRow);
            for (int i = 0; i < menuRow.getChildCount(); i++) {
                actionTiles.add(menuRow.getChildAt(i));
            }
            return;
        }
        View[] tiles = addActionRow(keys, labels, actions, -1, false, icons, null);
        if (title == R.string.navigation_menu) menuRow = (LinearLayout) tiles[0].getParent();
    }

    void setBackAction(int text, Runnable action) {
        addHeaderAction(R.string.navigation_key_b, text, action);
    }

    View addHeaderAction(int key, int text, Runnable action) {
        LinearLayout button = new LinearLayout(getContext());
        button.setGravity(Gravity.CENTER_VERTICAL);
        button.setPaddingRelative(dp(compact ? 6 : 8), 0, dp(compact ? 8 : 10), 0);
        int tone = foreground & 0x00ffffff;
        GradientDrawable surface = new GradientDrawable();
        surface.setCornerRadius(dp(8));
        surface.setColor(0x12000000 | tone);
        surface.setStroke(dp(1), new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_focused}, new int[0]},
                new int[]{foreground, 0x36000000 | tone}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44000000 | (accent & 0x00ffffff)), surface, null));
        addKeyBadge(button, key);
        TextView caption = label(compact ? 11 : 12);
        caption.setMaxLines(1);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setText(text);
        button.addView(caption);
        button.setContentDescription(getContext().getString(R.string.navigation_quick_folder_description,
                getContext().getString(text), getContext().getString(key)));
        button.setFocusable(true);
        button.setMinimumHeight(dp(compact ? 30 : 48));
        button.setOnClickListener(view -> {
            pulse(view);
            action.run();
        });
        LayoutParams size = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        size.setMarginStart(dp(6));
        if (key != R.string.navigation_key_b && availableWidth() < 440) {
            button.setGravity(Gravity.CENTER);
            addView(button, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        } else {
            header.addView(button, size);
        }
        return button;
    }

    void addActionRow(int[] keys, int[] labels, Runnable[] actions) {
        addActionRow(keys, labels, actions, -1, false, null, null);
    }

    View[] addChoiceRow(int[] keys, int[] labels, Runnable[] actions, int selectedIndex) {
        return addActionRow(keys, labels, actions, selectedIndex, true, null, null);
    }

    void addStatusChoiceRow(int[] keys, int[] labels, int[] statuses, Runnable[] actions) {
        addActionRow(keys, labels, actions, -1, true, null, statuses);
    }

    Switch[] addSwitchRow(int[] labels, boolean[] values, Consumer<Boolean> left, Consumer<Boolean> right) {
        LinearLayout row = new LinearLayout(getContext());
        row.setPadding(0, dp(5), 0, 0);
        Switch[] switches = new Switch[labels.length];
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < labels.length; i++) {
            Switch toggle = new AppText.Toggle(getContext());
            toggle.setMaxLines(1);
            toggle.setText(labels[i]);
            toggle.setTextColor(foreground);
            toggle.setChecked(values[i]);
            toggle.setMinHeight(dp(compact ? 29 : 40));
            toggle.setPadding(dp(6), 0, dp(6), 0);
            toggle.setFocusable(true);
            Consumer<Boolean> onChange = i == 0 ? left : right;
            toggle.setOnCheckedChangeListener((button, checked) -> onChange.accept(checked));
            row.addView(toggle, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            switches[i] = toggle;
        }
        return switches;
    }

    SeekBar addPercentSlider(int label, int format, int percent, IntConsumer onChange) {
        return addSlider(label, format, 0, 100, 5, percent, onChange);
    }

    SeekBar addSlider(int label, int format, int min, int max, int step, int initial, IntConsumer onChange) {
        TextView value = label(13);
        value.setText(getContext().getString(format, initial));
        LayoutParams valueLayout = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        valueLayout.topMargin = dp(8);
        if (!compact) addView(value, valueLayout);

        SeekBar slider = new SeekBar(getContext());
        slider.setContentDescription(getContext().getString(label));
        slider.setMax(max);
        slider.setMin(min);
        slider.setKeyProgressIncrement(step);
        slider.setProgress(initial);
        slider.setFocusableInTouchMode(true);
        ColorStateList tint = ColorStateList.valueOf(foreground);
        slider.setThumbTintList(tint);
        slider.setProgressTintList(tint);
        GradientDrawable focus = new GradientDrawable();
        focus.setCornerRadius(dp(7));
        focus.setStroke(dp(1), new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_focused}, new int[0]},
                new int[]{foreground, 0}));
        slider.setBackground(focus);
        slider.setPadding(dp(12), 0, dp(12), 0);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                value.setText(getContext().getString(format, progress));
                if (fromUser) {
                    onChange.accept(progress);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        if (!compact) {
            addView(slider, new LayoutParams(LayoutParams.MATCH_PARENT, dp(42)));
        } else {
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            int tone = foreground & 0x00ffffff;
            GradientDrawable surface = new GradientDrawable();
            surface.setColor(0x10000000 | tone);
            surface.setCornerRadius(dp(7));
            row.setBackground(surface);
            row.setPaddingRelative(dp(7), 0, dp(2), 0);
            value.setTextSize(11);
            row.addView(value, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            row.addView(slider, new LayoutParams(0, dp(29), 1));
            valueLayout.topMargin = dp(4);
            addView(row, valueLayout);
        }
        return slider;
    }

    void focusCurrentChoice() {
        (currentChoice == null ? firstChoice : currentChoice).requestFocus();
    }

    void confirmChoice() {
        View focused = findFocus();
        if (focused != null && focused != this) {
            focused.performClick();
        }
    }

    // Selection persists when the controller focus ring moves elsewhere.
    private final class ActionTile extends LinearLayout {
        private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);

        ActionTile(Context context) {
            super(context);
            marker.setColor(accent);
        }

        @Override public CharSequence getAccessibilityClassName() {
            return android.widget.Button.class.getName();
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (!isSelected()) return;
            float center = getWidth() * .5f;
            canvas.drawRoundRect(center - dp(10), getHeight() - dp(5),
                    center + dp(10), getHeight() - dp(2), dp(2), dp(2), marker);
        }
    }

    private View[] addActionRow(int[] keys, int[] labels, Runnable[] actions, int selectedIndex, boolean choiceRow, int[] icons, int[] statuses) {
        boolean strip = compact && header != null && header.getVisibility() == GONE;
        boolean folderRow = icons != null;
        boolean quickTileRow = compact && (folderRow || statuses != null);
        boolean lighting = compact && (title == R.string.navigation_stick_lighting || header == null);
        boolean statusRow = statuses != null;
        int minTileHeight = dp(lighting ? 34 : strip && folderRow ? 34 : strip ? 38 : statusRow ? 40 : 44);
        int size = strip && folderRow ? 10 : strip || lighting || statusRow ? 11 : 12;
        int inset = dp(strip && !folderRow ? 3 : 8);
        int gap = dp(5);
        LinearLayout row = new LinearLayout(getContext());
        row.setBaselineAligned(false);
        LayoutParams layout = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        layout.topMargin = strip ? 0 : statusRow ? dp(3) : gap;
        addView(row, layout);
        View[] tiles = new View[labels.length];
        for (int i = 0; i < labels.length; i++) {
            LinearLayout tile = new ActionTile(getContext());
            tile.setGravity(Gravity.CENTER_VERTICAL);
            tile.setMinimumHeight(minTileHeight);
            tile.setPadding(inset, dp(3), inset, dp(choiceRow && !quickTileRow ? 5 : 3));
            tile.setFocusable(true);
            tile.setDefaultFocusHighlightEnabled(false);

            GradientDrawable fill = new GradientDrawable();
            boolean selected = i == selectedIndex;
            int rgb = foreground & 0x00ffffff;
            int highlight = accent & 0x00ffffff;
            fill.setColor(new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_selected}, new int[0]},
                    new int[]{0x47000000 | highlight, (compact ? 0x16000000 : 0x10000000) | rgb}));
            tile.setSelected(selected);
            fill.setCornerRadius(dp(quickTileRow ? 11 : 8));
            fill.setStroke(dp(2), new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_focused}, new int[0]},
                    new int[]{foreground, 0}));
            tile.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(0x50000000 | highlight), fill, null));

            if (strip && !folderRow) {
                tile.setOrientation(VERTICAL);
                tile.setGravity(Gravity.CENTER);
                addKeyBadge(tile, keys[i]);
            } else if (folderRow && icons[i] != 0) {
                ImageView icon = new ImageView(getContext());
                icon.setImageResource(icons[i]);
                icon.setColorFilter(accent);
                tile.addView(icon, new LayoutParams(dp(15), dp(15)));
            } else if (!quickTileRow && keys[i] != 0) {
                if (compact) {
                    addKeyBadge(tile, keys[i]);
                } else {
                    TextView key = label(12);
                    key.setText(keys[i]);
                    key.setTypeface(inter(), Typeface.BOLD);
                    tile.addView(key, new LayoutParams(dp(32), LayoutParams.WRAP_CONTENT));
                }
            }
            if (choiceRow) {
                if (firstChoice == null) {
                    firstChoice = tile;
                }
                if (selected) {
                    currentChoice = tile;
                }
            }

            TextView action = label(size);
            action.setMaxLines(1);
            action.setEllipsize(android.text.TextUtils.TruncateAt.END);
            action.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE);
            action.setGravity(statusRow ? Gravity.START : Gravity.CENTER);
            int status = statusRow ? statuses[i] : 0;
            action.setText(labels[i]);
            if (folderRow || statusRow) {
                action.setTypeface(inter(), Typeface.BOLD);
            }
            if (statusRow) {
                LinearLayout copy = new LinearLayout(getContext());
                copy.setOrientation(VERTICAL);
                copy.addView(action, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
                if (status != 0) {
                    TextView value = label(11);
                    value.setMaxLines(1);
                    value.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    value.setTextColor(accent);
                    value.setText(status);
                    LayoutParams valueLayout = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
                    valueLayout.topMargin = dp(3);
                    copy.addView(value, valueLayout);
                }
                tile.addView(copy, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            } else if (strip && !folderRow) {
                action.setPadding(0, dp(2), 0, 0);
                tile.addView(action, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            } else {
                tile.addView(action, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            }
            if (quickTileRow) addKeyBadge(tile, keys[i], true);
            String name = getContext().getString(labels[i]);
            if (statuses != null && statuses[i] != 0) name += ", " + getContext().getString(statuses[i]);
            tile.setContentDescription(keys[i] == 0 ? name : getContext().getString(
                    R.string.navigation_quick_folder_description, name, getContext().getString(keys[i])));
            int index = i;
            Runnable runAction = actions[i];
            tile.setOnClickListener(view -> {
                if (folderRow || statuses != null) {
                    runQuickAction(view, () -> {
                        if (statuses != null) quickActionIndex = index;
                        runAction.run();
                    });
                } else {
                    pulse(view);
                    runAction.run();
                }
            });

            LayoutParams cell = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1);
            if (i != 0) cell.setMarginStart(gap);
            row.addView(tile, cell);
            tiles[i] = tile;
            actionTiles.add(tile);
        }
        return tiles;
    }

    private void addKeyBadge(LinearLayout tile, int key) {
        addKeyBadge(tile, key, false);
    }

    private void addKeyBadge(LinearLayout tile, int key, boolean trailing) {
        TextView badge = label(11);
        badge.setMaxLines(1);
        badge.setText(key);
        badge.setGravity(Gravity.CENTER);
        badge.setTypeface(inter(), Typeface.BOLD);
        badge.setPadding(dp(4), 0, dp(4), 0);
        badge.setMinimumWidth(dp(19));
        badge.setMinimumHeight(dp(19));
        GradientDrawable fill = new GradientDrawable();
        fill.setCornerRadius(dp(5));
        fill.setColor(0x20000000 | (accent & 0x00ffffff));
        badge.setBackground(fill);
        LayoutParams size = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        if (trailing) size.setMarginStart(dp(2));
        else if (header == null || header.getVisibility() != GONE) size.setMarginEnd(dp(4));
        tile.addView(badge, size);
    }

    void setControls(Runnable outside, IntConsumer horizontal) {
        this.outside = outside;
        this.horizontal = horizontal;
        setDefaultFocusHighlightEnabled(false);
        setFocusableInTouchMode(true);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE && outside != null) {
            outside.run();
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (horizontal != null && event.getActionMasked() == MotionEvent.ACTION_MOVE
                && event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                && ControllerRemap.isBuiltInController(event.getDevice())) {
            for (int i = 0; i < event.getHistorySize(); i++) {
                updateHat(event.getHistoricalAxisValue(MotionEvent.AXIS_HAT_X, i));
            }
            updateHat(event.getAxisValue(MotionEvent.AXIS_HAT_X));
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private void updateHat(float axis) {
        int direction = axis > 0.65f ? 1 : axis < -0.65f ? -1 : 0;
        if (direction == hat) return;
        hat = direction;
        if (direction != 0) horizontal.accept(direction);
    }

    private TextView label(int sp) {
        TextView view = compact ? new TextView(getContext()) : new AppText.Label(getContext());
        view.setIncludeFontPadding(false);
        view.setTextSize(sp);
        view.setTextColor(foreground);
        return view;
    }

    private int availableWidth() {
        android.content.res.Configuration config = getResources().getConfiguration();
        return (int) ((config.screenWidthDp - 36) / Math.max(1f, config.fontScale));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
