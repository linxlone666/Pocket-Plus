package app.pocketoverlay;

import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.AnimationUtils;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class PocketKeyboard extends InputMethodService {
    static final String COMPONENT = "app.pocketoverlay/.PocketKeyboard";
    static final String WIDTH = "keyboard_width_percent";
    static final String HEIGHT = "keyboard_height_percent";
    private KeyboardHistory history;
    private boolean showingHistory;
    private final SharedPreferences.OnSharedPreferenceChangeListener resize = (prefs, key) -> {
        if (WIDTH.equals(key) || HEIGHT.equals(key)) render();
    };
    private int returnRow, returnColumn;
    private static final String THAI = "keyboard_thai";
    private static final int ENGLISH_KEY_HEIGHT = 39;
    private static final int THAI_KEY_HEIGHT = 38;
    private static final int SYMBOL_KEY_HEIGHT = 43;
    private static final int KEY_PREVIEW_SIZE = 58;
    private static final int KEY_PREVIEW_RELEASE_MS = 65;
    private static final int CONTROLLER_PRESS_MS = 170;
    private static final int DIRECTION_REPEAT_DELAY_MS = 300;
    private static final int DIRECTION_REPEAT_INTERVAL_MS = 110;
    private static final int DELETE_REPEAT_INTERVAL_MS = 65;
    private static final String[] ENGLISH = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final String[] THAI_LETTERS = {"ๅ/_ภถุึคตจขช", "ๆไำพะัีรนยบล", "ฟหกดเ้่าสวงฃ", "ผปแอิืทมใฝ"};
    private static final String[] THAI_SHIFT = {"+๑๒๓๔ู฿๕๖๗๘๙", "๐\"ฎฑธํ๊ณฯญฐ,", "ฤฆฏโฌ็๋ษศซ.ฅ", "()ฉฮฺ์?ฒฬฦ"};
    private static final String LANGUAGE_GLOBE = "🌐";
    private static final String DIGITS = "1234567890";
    private static final String[] SYMBOLS = {DIGITS, "@#$_&-+()/", "*\"':;!?"};
    private static final String[] THAI_SYMBOLS = {DIGITS, "@#฿_&-+()/", "*\"':;!?"};
    private static final String[] MORE_SYMBOLS = {"~`|•√π÷×§∆", "£€$¢^°={}\\", "%©®™✓[]"};

    private final List<List<Button>> rows = new ArrayList<>();
    private final Map<String, Button> shortcutKeys = new HashMap<>();
    private final ControllerPress controllerPress = new ControllerPress();
    private LinearLayout keyboard;
    private FocusOutline outline;
    private PopupWindow keyPreview;
    private TextView previewLabel;
    private Button previewKey;
    private boolean showTouchPreviews;
    private final int[] previewLocation = new int[2];
    private final Runnable dismissKeyPreview = this::hideKeyPreview;
    private final Runnable hideFromController = () -> requestHideSelf(0);
    private final Runnable submitFromController = this::enter;
    private boolean controllerFocus, animateFocus;
    private SharedPreferences preferences;
    private int selectedRow, selectedColumn;
    private int dpadX, dpadY, hatX, hatY;
    private int navigationX, navigationY;
    private boolean l2KeyDown, l2AxisDown;
    private final Handler holdHandler = new Handler(Looper.getMainLooper());
    private Button heldKey, deleteKey;
    private int heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private boolean heldKeyActivated, deleteButtonDown;
    private final Runnable activateHeldKey = () -> {
        if (heldKey != null && isInputViewShown()) {
            heldKeyActivated = true;
            heldKey.performLongClick();
        }
    };
    private final Runnable repeatDelete = new Runnable() {
        @Override
        public void run() {
            if (!isInputViewShown() || !deleteHeld()) return;
            delete();
            holdHandler.postDelayed(this, DELETE_REPEAT_INTERVAL_MS);
        }
    };
    private final Runnable repeatDirection = new Runnable() {
        @Override
        public void run() {
            if (!isInputViewShown() || rows.isEmpty()) return;
            if (navigationX != 0) move(navigationX, 0);
            if (navigationY != 0) move(0, navigationY);
            holdHandler.postDelayed(this, DIRECTION_REPEAT_INTERVAL_MS);
        }
    };
    private enum ShiftMode { OFF, ONCE, LOCKED }

    private ShiftMode shiftMode = ShiftMode.OFF;
    private boolean thai, symbols, moreSymbols, numeric;
    private int surface, keyColor, commandColor, foreground, accent;

    @Override
    public void onCreate() {
        super.onCreate();
        preferences = OverlaySettings.open(this);
        thai = preferences.getBoolean(THAI, false);
        preferences.registerOnSharedPreferenceChangeListener(resize);
        history = new KeyboardHistory(this, preferences, holdHandler, () -> {
            if (showingHistory) render();
        });
    }

    @Override public void onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(resize);
        history.close();
        holdHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override
    public void onUpdateExtractingVisibility(EditorInfo info) {
        setExtractViewShown(false);
    }

    @Override
    @android.annotation.SuppressLint("MissingSuperCall")
    public boolean onEvaluateInputViewShown() {
        // Pocket Keyboard is designed to remain visible with a physical controller connected.
        return true;
    }

    @Override
    public View onCreateInputView() {
        outline = new FocusOutline();
        keyboard = new LinearLayout(this) {
            @Override
            protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
                controllerPress.draw(canvas);
                outline.draw(canvas);
            }

            @Override
            protected void onDetachedFromWindow() {
                hideKeyPreview();
                clearControllerFeedback();
                outline.stop();
                cancelKeyHolds();
                resetNavigation();
                super.onDetachedFromWindow();
            }
        };
        keyboard.setOrientation(LinearLayout.VERTICAL);
        keyboard.setPadding(0, dp(3), 0, 0);
        keyboard.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop,
                oldRight, oldBottom) -> updateFocus(false));
        render();
        return keyboard;
    }

    @Override public void onStartInput(EditorInfo info, boolean restarting) {
        super.onStartInput(info, restarting);
        history.privateInput = !allowsKeyPreview(info.inputType)
                || (info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0;
    }

    @Override public void onFinishInput() {
        super.onFinishInput();
        history.privateInput = false;
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        hideKeyPreview();
        showingHistory = false;
        showTouchPreviews = allowsKeyPreview(info.inputType);
        int type = info.inputType & InputType.TYPE_MASK_CLASS;
        numeric = type == InputType.TYPE_CLASS_NUMBER || type == InputType.TYPE_CLASS_PHONE
                || type == InputType.TYPE_CLASS_DATETIME;
        if (!restarting) {
            clearControllerFeedback();
            symbols = numeric;
            shiftMode = ShiftMode.OFF;
            moreSymbols = false;
            selectedRow = selectedColumn = 0;
            resetNavigation();
            controllerFocus = false;
        }
        render();
        if (!restarting && keyboard != null) UiMotion.reveal(keyboard, 0.8f, 5, 145);
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        hideKeyPreview();
        clearControllerFeedback();
        cancelKeyHolds();
        resetNavigation();
        l2KeyDown = false;
        l2AxisDown = false;
        if (showingHistory) {
            showingHistory = false;
            render();
        }
        super.onFinishInputView(finishingInput);
    }

    private void render() {
        if (keyboard == null) return;
        int theme = preferences.getInt(OverlaySettings.THEME, OverlaySettings.DARK);
        boolean dark = OverlaySettings.usesDarkColors(this, theme);
        surface = OverlayView.panelColor(this, theme, dark);
        foreground = OverlayView.statusColor(this, theme, dark);
        keyColor = dark ? 0xff2b333e : 0xffffffff;
        commandColor = dark ? 0xff344963 : 0xffdce9fb;
        accent = dark ? 0xff9ecbff : 0xff175da2;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && theme == OverlaySettings.MATERIAL_YOU) {
            keyColor = getColor(dark ? android.R.color.system_neutral2_700 : android.R.color.system_neutral2_50);
            commandColor = getColor(dark ? android.R.color.system_accent2_800 : android.R.color.system_accent2_100);
            accent = getColor(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_700);
        }
        animateFocus = UiMotion.enabled(this);
        keyboard.setBackgroundColor(surface | 0xff000000);
        styleNavigationBar(dark);
        boolean bottomRowSelected = selectedRow == rows.size() - 1;
        cancelKeyHolds();
        keyboard.removeAllViews();
        rows.clear();
        shortcutKeys.clear();

        boolean englishLetters = !symbols && !thai;
        boolean shifted = shiftMode != ShiftMode.OFF;
        String[] characters = symbols ? (moreSymbols ? MORE_SYMBOLS : thai ? THAI_SYMBOLS : SYMBOLS)
                : thai ? (shifted ? THAI_SHIFT : THAI_LETTERS) : ENGLISH;

        int width = getResources().getConfiguration().screenWidthDp;
        int percent = Math.min(100, Math.max(65, preferences.getInt(WIDTH, 100)));
        int side = Math.max(0, Math.min((width - 360) / 2, Math.round(width * (100 - percent) / 200f)));
        keyboard.setPadding(dp(side), dp(3), dp(side), 0);
        int baseHeight = symbols ? SYMBOL_KEY_HEIGHT : thai ? THAI_KEY_HEIGHT : ENGLISH_KEY_HEIGHT;
        int scale = Math.max(75, Math.min(140, preferences.getInt(HEIGHT, 100)));
        int letterHeight = Math.round(baseHeight * scale / 100f);
        if (showingHistory) {
            keyboard.setMinimumHeight(dp((letterHeight + 3) * (characters.length + 1)));
            keyboard.setGravity(Gravity.BOTTOM);
            renderHistory(letterHeight);
            return;
        }
        keyboard.setMinimumHeight(0);
        keyboard.setGravity(Gravity.TOP);
        for (int index = 0; index < characters.length; index++) {
            LinearLayout row = addRow();
            boolean last = index == characters.length - 1;
            float edgeWeight = symbols ? 1.5f : 1;
            if (last) {
                if (symbols) {
                    addKey(row, moreSymbols ? "?123" : "=\\<", getString(R.string.keyboard_symbols),
                            "L1", edgeWeight, letterHeight, this::shift);
                } else {
                    boolean locked = shiftMode == ShiftMode.LOCKED;
                    String shiftLabel = getString(locked ? R.string.keyboard_shift_locked
                            : shifted ? R.string.keyboard_shift_once : R.string.keyboard_shift);
                    addKey(row, locked ? "⇪" : "⇧", shiftLabel, "L1", edgeWeight, letterHeight, this::shift);
                }
            }
            String letters = !symbols && !thai && shifted
                    ? characters[index].toUpperCase(Locale.ROOT) : characters[index];
            boolean showDigits = index == 0 && !symbols && (!thai || !shifted);
            int digitIndex = 0;
            for (int codePoint : letters.codePoints().toArray()) {
                String character = new String(Character.toChars(codePoint));
                // Give isolated marks a blank base for shaping the label only.
                String display = Character.getType(codePoint) == Character.NON_SPACING_MARK
                        ? "\u00a0" + character : character;
                String digit = showDigits && (!thai || (codePoint != 'ุ' && codePoint != 'ึ'))
                        ? String.valueOf(DIGITS.charAt(digitIndex++)) : null;
                Button key = addKey(row, display, null, digit, 1, letterHeight, () -> write(character));
                if (digit != null) {
                    key.setOnLongClickListener(view -> {
                        feedback(view);
                        if (previewKey == key) previewLabel.setText(digit);
                        write(digit);
                        return true;
                    });
                }
            }
            if (last) {
                deleteKey = addKey(row, "⌫", getString(R.string.keyboard_delete), "B",
                        englishLetters ? 2 : edgeWeight, letterHeight, this::delete);
                if (englishLetters) {
                    // Span two columns, including the margins between those columns.
                    LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) deleteKey.getLayoutParams();
                    params.width = params.leftMargin + params.rightMargin;
                    deleteKey.setLayoutParams(params);
                }
                deleteKey.setOnLongClickListener(view -> {
                    feedback(view);
                    delete();
                    startDeleteRepeat(DELETE_REPEAT_INTERVAL_MS);
                    return true;
                });
            }
            if (englishLetters && index == 1) addSpacer(row);
        }
        LinearLayout row = addRow();
        addKey(row, symbols ? (thai ? "กขค" : "ABC") : "?123",
                getString(R.string.keyboard_symbols), "L2", 1.3f, letterHeight, this::toggleSymbols);
        String leftPunctuation = moreSymbols ? "<" : ",";
        String rightPunctuation = moreSymbols ? ">" : ".";
        addKey(row, leftPunctuation, null, null, 0.8f, letterHeight, () -> write(leftPunctuation));
        addKey(row, LANGUAGE_GLOBE, getString(R.string.keyboard_language), "R1", 0.85f, letterHeight, this::switchLanguage);
        addKey(row, thai ? "ไทย" : "English", getString(R.string.keyboard_space),
                "Y", 4.05f, letterHeight, () -> write(" "));
        addKey(row, rightPunctuation, null, null, 0.8f, letterHeight, () -> write(rightPunctuation));
        String paste = getString(android.R.string.paste);
        Button pasteKey = addKey(row, paste, paste, null, 1.1f, letterHeight, this::paste);
        pasteKey.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        if (showTouchPreviews && !history.privateInput) {
            pasteKey.setContentDescription(getString(R.string.keyboard_history_paste));
            pasteKey.setOnLongClickListener(view -> {
                feedback(view);
                returnRow = rows.size() - 1;
                returnColumn = rows.get(returnRow).indexOf(pasteKey);
                selectedRow = selectedColumn = 0;
                showingHistory = true;
                resetNavigation();
                clearControllerFeedback();
                hideKeyPreview();
                render();
                return true;
            });
        }
        addKey(row, "↵", getString(R.string.keyboard_enter), "Start", 1.2f, letterHeight, () -> {
            if (controllerFocus) scheduleControllerAction(submitFromController);
            else enter();
        });
        for (Button key : rows.get(rows.size() - 1)) {
            LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) key.getLayoutParams();
            params.bottomMargin = 0;
            key.setLayoutParams(params);
        }
        selectedRow = bottomRowSelected ? rows.size() - 1 : Math.min(selectedRow, rows.size() - 1);
        selectedColumn = Math.min(selectedColumn, rows.get(selectedRow).size() - 1);
        updateFocus(false);
    }


    private LinearLayout addRow() {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        keyboard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        rows.add(new ArrayList<>());
        return row;
    }

    private void addSpacer(LinearLayout row) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, 0, 1);
        int gap = dp(2.5f);
        params.setMargins(gap, 0, gap, 0);
        row.addView(new View(this), params);
    }

    private Button addKey(LinearLayout row, String text, String description, String hint, float weight,
            int height, Runnable action) {
        Button button = showingHistory ? new Button(this) : new KeyboardKey(hint, text);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setIncludeFontPadding(true);
        button.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        button.setTextSize((description != null && text.length() > 3 && weight < 2) ? 15 : 17);
        button.setMaxLines(1);
        if (showingHistory) {
            button.setLetterSpacing(0);
            button.setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        }
        button.setTextLocale(thai ? Locale.forLanguageTag("th-TH") : Locale.ENGLISH);
        button.setText(text);
        if (description != null) button.setContentDescription(description);
        else if (text.startsWith("\u00a0")) button.setContentDescription(text.substring(1));
        button.setTextColor(foreground);
        button.setStateListAnimator(null);
        GradientDrawable fill = keyBackground(description == null ? keyColor : commandColor);
        if ("L1".equals(hint) && shiftMode != ShiftMode.OFF) {
            fill.setStroke(dp(1), accent);
            button.setTextColor(accent);
        }
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(withAlpha(accent, 65)), fill, null));

        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        int rowIndex = rows.size() - 1;
        int column = rows.get(rowIndex).size();
        button.setOnTouchListener((view, event) -> handleKeyTouch(button, description == null, event));
        button.setOnClickListener(view -> {
            selectedRow = rowIndex;
            selectedColumn = column;
            updateFocus(false);
            feedback(button);
            action.run();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(height), weight);
        int horizontalGap = dp(thai && !symbols ? 2.25f : 2.5f);
        int verticalGap = dp(thai && !symbols ? 1f : 1.75f);
        params.setMargins(horizontalGap, verticalGap, horizontalGap, verticalGap);
        row.addView(button, params);
        rows.get(rowIndex).add(button);
        if (description != null && hint != null) shortcutKeys.put(hint, button);
        return button;
    }

    private boolean handleKeyTouch(Button key, boolean characterKey, MotionEvent event) {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (controllerFocus) {
                    controllerFocus = false;
                    controllerPress.clear();
                    updateFocus(false);
                }
                if (characterKey && showTouchPreviews) {
                    showKeyPreview(key);
                } else {
                    hideKeyPreview();
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (previewKey == key && (event.getX() < 0 || event.getX() >= key.getWidth()
                        || event.getY() < 0 || event.getY() >= key.getHeight())) {
                    hideKeyPreview();
                }
                break;
            case MotionEvent.ACTION_UP:
                if (previewKey == key) {
                    previewKey.setAlpha(1f);
                    previewKey = null;
                    holdHandler.postDelayed(dismissKeyPreview, KEY_PREVIEW_RELEASE_MS);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                if (previewKey == key) hideKeyPreview();
                break;
        }
        return false;
    }

    private void showKeyPreview(Button key) {
        holdHandler.removeCallbacks(dismissKeyPreview);
        if (keyPreview == null) {
            previewLabel = new TextView(this);
            previewLabel.setGravity(Gravity.CENTER);
            previewLabel.setMaxLines(1);
            previewLabel.setPadding(dp(4), dp(2), dp(4), dp(2));
            previewLabel.setAutoSizeTextTypeUniformWithConfiguration(
                    14, 31, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            previewLabel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            keyPreview = new PopupWindow(previewLabel);
            keyPreview.setTouchable(false);
            keyPreview.setAnimationStyle(0);
            keyPreview.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                keyPreview.setIsLaidOutInScreen(true);
                keyPreview.setIsClippedToScreen(true);
            }
        }
        if (previewKey != null && previewKey != key) previewKey.setAlpha(1f);
        previewKey = key;
        key.setAlpha(0.58f);
        previewLabel.setTextLocale(key.getTextLocale());
        previewLabel.setText(key.getText());
        previewLabel.setTextColor(foreground);
        GradientDrawable bubble = new GradientDrawable();
        bubble.setShape(GradientDrawable.OVAL);
        bubble.setColor(commandColor);
        bubble.setStroke(dp(1), withAlpha(foreground, 44));
        previewLabel.setBackground(bubble);

        int size = dp(KEY_PREVIEW_SIZE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            key.getLocationOnScreen(previewLocation);
            int x = previewLocation[0] + (key.getWidth() - size) / 2;
            int y = previewLocation[1] - size - dp(4);
            if (keyPreview.isShowing()) {
                keyPreview.update(x, y, size, size);
            } else {
                keyPreview.setWidth(size);
                keyPreview.setHeight(size);
                keyPreview.showAtLocation(keyboard, Gravity.TOP | Gravity.LEFT, x, y);
            }
        } else {
            keyPreview.dismiss();
            keyPreview.setWidth(size);
            keyPreview.setHeight(size);
            keyPreview.showAsDropDown(key, (key.getWidth() - size) / 2, -key.getHeight() - size - dp(4));
        }
    }

    private void hideKeyPreview() {
        holdHandler.removeCallbacks(dismissKeyPreview);
        if (previewKey != null) previewKey.setAlpha(1f);
        previewKey = null;
        if (keyPreview != null) keyPreview.dismiss();
    }

    private static boolean allowsKeyPreview(int inputType) {
        int type = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (type == InputType.TYPE_CLASS_NUMBER) return variation != InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        return type != InputType.TYPE_CLASS_TEXT || (variation != InputType.TYPE_TEXT_VARIATION_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD);
    }

    @SuppressWarnings("deprecation")
    private void styleNavigationBar(boolean dark) {
        Window window = getWindow().getWindow();
        if (window == null) return;
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setNavigationBarColor(surface | 0xff000000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : light, light);
            }
        } else {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility() & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(dark ? flags : flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    private GradientDrawable keyBackground(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(8));
        shape.setColor(color);
        shape.setStroke(dp(1), withAlpha(foreground, 44));
        return shape;
    }

    private Button selected() {
        return rows.get(selectedRow).get(selectedColumn);
    }

    private void select(int row, int column) {
        selectedRow = row;
        selectedColumn = column;
        controllerFocus = true;
        updateFocus(true);
    }

    private void updateFocus(boolean animate) {
        if (outline == null || rows.isEmpty()) return;
        outline.follow(controllerFocus ? selected() : null, animate);
    }

    private void feedback(View key) {
        key.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        if (controllerFocus && UiMotion.enabled(this)) {
            key.animate().cancel();
            key.setScaleX(0.94f);
            key.setScaleY(0.92f);
            key.animate().scaleX(1f).scaleY(1f).setDuration(110).setInterpolator(UiMotion.ENTER).start();
        }
    }

    private void move(int dx, int dy) {
        int row = Math.floorMod(selectedRow + dy, rows.size());
        if (row == selectedRow) {
            int column = Math.floorMod(selectedColumn + dx, rows.get(row).size());
            select(row, column);
            return;
        }
        float x = selected().getX() + selected().getWidth() / 2f;
        List<Button> target = rows.get(row);
        int nearest = Math.min(selectedColumn, target.size() - 1);
        float distance = Float.MAX_VALUE;
        for (int index = 0; index < target.size(); index++) {
            Button button = target.get(index);
            float gap = Math.abs(x - button.getX() - button.getWidth() / 2f);
            if (button.getWidth() > 0 && gap < distance) {
                nearest = index;
                distance = gap;
            }
        }
        select(row, nearest);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!isInputViewShown() || rows.isEmpty()) return super.onKeyDown(keyCode, event);
        if (showingHistory) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_BUTTON_B:
                case KeyEvent.KEYCODE_BACK:
                    if (event.getRepeatCount() == 0) closeHistory();
                    return true;
                case KeyEvent.KEYCODE_BUTTON_START:
                case KeyEvent.KEYCODE_BUTTON_L1:
                case KeyEvent.KEYCODE_BUTTON_R1:
                case KeyEvent.KEYCODE_BUTTON_L2:
                case KeyEvent.KEYCODE_BUTTON_Y:
                    return true;
            }
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (event.getRepeatCount() == 0) updateDpad(keyCode, true);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                pressSelectedKey(keyCode, event);
                return true;
            case KeyEvent.KEYCODE_BUTTON_L1: return shortcut(event, "L1", this::shift);
            case KeyEvent.KEYCODE_BUTTON_L2:
                if (event.getRepeatCount() == 0) updateL2(true, l2AxisDown);
                return true;
            case KeyEvent.KEYCODE_BUTTON_R1: return shortcut(event, "R1", this::switchLanguage);
            case KeyEvent.KEYCODE_BUTTON_B:
                if (event.getRepeatCount() == 0 && !deleteButtonDown) {
                    deleteButtonDown = true;
                    beginShortcut("B", keyCode);
                    delete();
                    startDeleteRepeat(ViewConfiguration.getLongPressTimeout());
                }
                return true;
            case KeyEvent.KEYCODE_BUTTON_Y: return shortcut(event, "Y", () -> write(" "));
            case KeyEvent.KEYCODE_BUTTON_START:
                if (event.getRepeatCount() == 0) beginShortcut("Start", keyCode);
                return true;
            case KeyEvent.KEYCODE_BUTTON_X:
                if (event.getRepeatCount() == 0) {
                    hideKeyPreview();
                    controllerPress.beginMessage(R.string.keyboard_hide_feedback, keyCode);
                    keyboard.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                return true;
            default: return super.onKeyDown(keyCode, event);
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode != KeyEvent.KEYCODE_BUTTON_L2) controllerPress.release(keyCode);
        if (keyCode == heldKeyCode && heldKey != null) {
            releaseSelectedKey(event);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            deleteButtonDown = false;
        }
        if (isInputViewShown()) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_BUTTON_X:
                    if (!event.isCanceled()) scheduleControllerAction(hideFromController);
                    return true;
                case KeyEvent.KEYCODE_BUTTON_L2:
                    updateL2(false, l2AxisDown);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    updateDpad(keyCode, false);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_BUTTON_A:
                case KeyEvent.KEYCODE_BUTTON_L1:
                case KeyEvent.KEYCODE_BUTTON_R1:
                case KeyEvent.KEYCODE_BUTTON_B:
                case KeyEvent.KEYCODE_BUTTON_Y: return true;
                case KeyEvent.KEYCODE_BUTTON_START:
                    if (!showingHistory && !event.isCanceled()) scheduleControllerAction(submitFromController);
                    return true;
                default: break;
            }
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!isInputViewShown() || rows.isEmpty() || !event.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            return super.onGenericMotionEvent(event);
        }
        int x = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X));
        int y = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
        boolean hatHandled = x != 0 || y != 0 || hatX != 0 || hatY != 0;
        hatX = x;
        hatY = y;
        updateNavigation();
        float trigger = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE));
        boolean wasAxisDown = l2AxisDown;
        if (!showingHistory) updateL2(l2KeyDown, trigger >= (wasAxisDown ? 0.35f : 0.6f));
        return hatHandled || l2AxisDown || wasAxisDown || super.onGenericMotionEvent(event);
    }

    private void updateDpad(int keyCode, boolean down) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (down || dpadX == -1) dpadX = down ? -1 : 0;
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down || dpadX == 1) dpadX = down ? 1 : 0;
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down || dpadY == -1) dpadY = down ? -1 : 0;
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down || dpadY == 1) dpadY = down ? 1 : 0;
                break;
        }
        updateNavigation();
    }

    private void updateNavigation() {
        int x = dpadX != 0 ? dpadX : hatX;
        int y = dpadY != 0 ? dpadY : hatY;
        if (x == navigationX && y == navigationY) return;
        if (x != 0 && x != navigationX) move(x, 0);
        if (y != 0 && y != navigationY) move(0, y);
        navigationX = x;
        navigationY = y;
        holdHandler.removeCallbacks(repeatDirection);
        if (x != 0 || y != 0) holdHandler.postDelayed(repeatDirection, DIRECTION_REPEAT_DELAY_MS);
    }

    private void resetNavigation() {
        dpadX = dpadY = hatX = hatY = navigationX = navigationY = 0;
        holdHandler.removeCallbacks(repeatDirection);
    }

    private void updateL2(boolean keyDown, boolean axisDown) {
        boolean wasDown = l2KeyDown || l2AxisDown;
        l2KeyDown = keyDown;
        l2AxisDown = axisDown;
        boolean down = keyDown || axisDown;
        if (down == wasDown) return;
        if (down) {
            beginShortcut("L2", KeyEvent.KEYCODE_BUTTON_L2);
            toggleSymbols();
        } else {
            controllerPress.release(KeyEvent.KEYCODE_BUTTON_L2);
        }
    }

    private void pressSelectedKey(int keyCode, KeyEvent event) {
        if (event.getRepeatCount() != 0 || heldKey != null) return;
        hideKeyPreview();
        controllerFocus = true;
        Button key = selected();
        controllerPress.beginKey(key, keyCode);
        boolean longClickable = key.isLongClickable();
        if (!longClickable && key != shortcutKeys.get("Start")) {
            key.performClick();
            return;
        }
        heldKey = key;
        heldKeyCode = keyCode;
        updateFocus(false);
        if (longClickable) holdHandler.postDelayed(activateHeldKey, ViewConfiguration.getLongPressTimeout());
    }

    private void releaseSelectedKey(KeyEvent event) {
        Button key = heldKey;
        boolean click = key != null && !heldKeyActivated && !event.isCanceled();
        clearHeldKey();
        if (click) key.performClick();
    }

    private void clearHeldKey() {
        holdHandler.removeCallbacks(activateHeldKey);
        heldKey = null;
        heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        heldKeyActivated = false;
    }

    private void cancelKeyHolds() {
        clearHeldKey();
        holdHandler.removeCallbacks(repeatDelete);
        deleteButtonDown = false;
    }

    private void startDeleteRepeat(int delay) {
        holdHandler.removeCallbacks(repeatDelete);
        holdHandler.postDelayed(repeatDelete, delay);
    }

    private boolean deleteHeld() {
        return deleteButtonDown || (deleteKey != null && (heldKey == deleteKey || deleteKey.isPressed()));
    }

    private boolean shortcut(KeyEvent event, String hint, Runnable action) {
        if (event.getRepeatCount() == 0) {
            beginShortcut(hint, event.getKeyCode());
            action.run();
        }
        return true;
    }

    private void beginShortcut(String hint, int keyCode) {
        hideKeyPreview();
        controllerFocus = true;
        updateFocus(false);
        keyboard.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        controllerPress.beginShortcut(hint, keyCode);
    }

    private void scheduleControllerAction(Runnable action) {
        holdHandler.removeCallbacks(action);
        holdHandler.postDelayed(action, CONTROLLER_PRESS_MS);
    }

    private void clearControllerFeedback() {
        holdHandler.removeCallbacks(hideFromController);
        holdHandler.removeCallbacks(submitFromController);
        controllerPress.clear();
    }

    private void shift() {
        if (symbols) {
            moreSymbols = !moreSymbols;
        } else {
            switch (shiftMode) {
                case OFF: shiftMode = ShiftMode.ONCE; break;
                case ONCE: shiftMode = ShiftMode.LOCKED; break;
                case LOCKED: shiftMode = ShiftMode.OFF; break;
            }
        }
        render();
    }

    private void toggleSymbols() {
        symbols = !symbols;
        moreSymbols = false;
        shiftMode = ShiftMode.OFF;
        render();
    }

    private void switchLanguage() {
        thai = !thai;
        preferences.edit().putBoolean(THAI, thai).apply();
        symbols = numeric;
        moreSymbols = false;
        shiftMode = ShiftMode.OFF;
        render();
    }

    private void closeHistory() {
        showingHistory = false;
        resetNavigation();
        clearControllerFeedback();
        selectedRow = returnRow;
        selectedColumn = returnColumn;
        render();
    }

    private void renderHistory(int height) {
        List<KeyboardHistory.Entry> clips = history.recent();
        boolean enabled = history.enabled();
        deleteKey = null;
        TextView heading = new TextView(this);
        heading.setText(R.string.keyboard_history);
        heading.setTextColor(accent);
        heading.setTextSize(14);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setAccessibilityHeading(true);
        heading.setPadding(dp(12), dp(3), dp(12), dp(3));
        keyboard.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        if (clips.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText(enabled ? R.string.keyboard_history_empty : R.string.keyboard_history_info);
            hint.setTextSize(14);
            hint.setTextColor(foreground);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(dp(14), dp(6), dp(14), dp(6));
            hint.setMinimumHeight(dp(height * 2));
            keyboard.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        } else {
            LinearLayout row = null;
            for (int i = 0; i < clips.size(); i++) {
                if (i % 2 == 0) row = addRow();
                KeyboardHistory.Entry item = clips.get(i);
                String preview = item.text.replace('\n', ' ').replace('\r', ' ');
                if (preview.length() > 140) preview = preview.substring(0, 140) + "…";
                Button key = addKey(row, preview, preview, null, 1, height, () -> {
                    if (history.recent().contains(item)) write(item.text);
                    closeHistory();
                });
                key.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE);
                key.setTextSize(14);
                key.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                key.setPadding(dp(12), 0, dp(12), 0);
                key.setEllipsize(android.text.TextUtils.TruncateAt.END);
                key.setOnLongClickListener(view -> {
                    history.remove(item);
                    return true;
                });
            }
        }
        LinearLayout controls = addRow();
        String back = getString(R.string.keyboard_back);
        addKey(controls, back, back, null, 1, height, this::closeHistory);
        if (!enabled || !clips.isEmpty()) {
            String action = getString(enabled ? R.string.keyboard_history_clear : R.string.keyboard_history_start);
            Button key = addKey(controls, action, action, null, 1, height, () -> {
                if (enabled) history.clear();
                else {
                    preferences.edit().putBoolean(KeyboardHistory.ENABLED, true).apply();
                    history.onPrimaryClipChanged();
                }
            });
            key.setTextColor(accent);
        }
        selectedRow = Math.min(selectedRow, rows.size() - 1);
        selectedColumn = Math.min(selectedColumn, rows.get(selectedRow).size() - 1);
        updateFocus(false);
    }

    private void paste() {
        InputConnection editor = getCurrentInputConnection();
        if (editor != null) editor.performContextMenuAction(android.R.id.paste);
    }

    private void write(String text) {
        InputConnection editor = getCurrentInputConnection();
        if (editor != null) editor.commitText(text, 1);
        if (shiftMode == ShiftMode.ONCE) {
            shiftMode = ShiftMode.OFF;
            render();
        }
    }

    private void delete() {
        // Streaming clients forward key events but may ignore text-editing commands.
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL);
    }

    private void enter() {
        if (!sendDefaultEditorAction(true)) sendKeyChar('\n');
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00ffffff) | (alpha << 24);
    }

    private final class KeyboardKey extends Button {
        private final String hint;
        private final String centeredSymbol;
        private final Rect glyphBounds = new Rect();
        private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        KeyboardKey(String hint, String text) {
            super(PocketKeyboard.this);
            this.hint = hint;
            centeredSymbol = (LANGUAGE_GLOBE.equals(text) || "⌫↵⇧⇪".contains(text)) ? text : null;
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(dp(8));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (LANGUAGE_GLOBE.equals(centeredSymbol)) {
                float x = getWidth() / 2f;
                float y = getHeight() / 2f;
                float radius = dp(8);
                glyphPaint.setColor(getCurrentTextColor());
                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(dp(1));
                canvas.drawCircle(x, y, radius, glyphPaint);
                canvas.drawOval(x - radius / 2, y - radius, x + radius / 2, y + radius, glyphPaint);
                canvas.drawLine(x - radius, y, x + radius, y, glyphPaint);
            } else if (centeredSymbol == null) {
                super.onDraw(canvas);
            } else {
                glyphPaint.set(getPaint());
                glyphPaint.setColor(getCurrentTextColor());
                glyphPaint.setTextSize(getTextSize() * 1.24f);
                glyphPaint.getTextBounds(centeredSymbol, 0, centeredSymbol.length(), glyphBounds);
                canvas.drawText(centeredSymbol, getWidth() / 2f - glyphBounds.exactCenterX(),
                        getHeight() / 2f - glyphBounds.exactCenterY(), glyphPaint);
            }
            if (hint == null) return;
            float textWidth = paint.measureText(hint);
            float right = getWidth() - dp(4);
            float top = dp(3);
            float left = right - textWidth - dp(6);
            paint.setColor(withAlpha(accent, 42));
            canvas.drawRoundRect(left, top, right, top + dp(11), dp(3), dp(3), paint);
            paint.setColor(accent);
            canvas.drawText(hint, left + dp(3), top + dp(8), paint);
        }
    }

    private void keyBounds(View key, RectF result) {
        View row = (View) key.getParent();
        result.set(key.getLeft() + row.getLeft(), key.getTop() + row.getTop(),
                key.getRight() + row.getLeft(), key.getBottom() + row.getTop());
        result.inset(dp(1), dp(1));
    }

    private final class ControllerPress {
        private final RectF bounds = new RectF();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String shortcutHint;
        private String message;
        private int pressedCode = KeyEvent.KEYCODE_UNKNOWN;
        private long releasedAt;

        void beginKey(View key, int keyCode) {
            if (key instanceof KeyboardKey) {
                String hint = ((KeyboardKey) key).hint;
                if (hint != null && shortcutKeys.get(hint) == key) {
                    beginShortcut(hint, keyCode);
                    return;
                }
            }
            keyBounds(key, bounds);
            start(null, null, keyCode);
        }

        void beginShortcut(String hint, int keyCode) {
            start(hint, null, keyCode);
        }

        void beginMessage(int label, int keyCode) {
            start(null, getString(label), keyCode);
        }

        private void start(String hint, String label, int keyCode) {
            shortcutHint = hint;
            message = label;
            pressedCode = keyCode;
            releasedAt = 0;
            keyboard.invalidate();
        }

        void release(int keyCode) {
            if (pressedCode != keyCode) return;
            pressedCode = KeyEvent.KEYCODE_UNKNOWN;
            releasedAt = SystemClock.uptimeMillis();
            keyboard.invalidate();
        }

        void clear() {
            pressedCode = KeyEvent.KEYCODE_UNKNOWN;
            releasedAt = 0;
        }

        void draw(Canvas canvas) {
            boolean holding = pressedCode != KeyEvent.KEYCODE_UNKNOWN;
            if (!holding && releasedAt == 0) return;
            long remaining = holding ? CONTROLLER_PRESS_MS
                    : CONTROLLER_PRESS_MS - (SystemClock.uptimeMillis() - releasedAt);
            if (remaining <= 0) {
                clear();
                return;
            }
            if (shortcutHint != null) {
                Button key = shortcutKeys.get(shortcutHint);
                if (key == null || key.getWidth() == 0) return;
                keyBounds(key, bounds);
            }
            if (message != null) {
                drawMessage(canvas);
            } else {
                float intensity = animateFocus ? Math.min(1f, remaining / 90f) : 1f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(withAlpha(accent, Math.round(110 * intensity)));
                canvas.drawRoundRect(bounds, dp(8), dp(8), paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2));
                paint.setColor(withAlpha(accent, Math.round(255 * intensity)));
                canvas.drawRoundRect(bounds, dp(8), dp(8), paint);
            }
            if (!holding) {
                if (animateFocus && message == null) keyboard.postInvalidateOnAnimation();
                else keyboard.postInvalidateDelayed(remaining);
            }
        }

        private void drawMessage(Canvas canvas) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(dp(13));
            paint.setTextAlign(Paint.Align.CENTER);
            float x = keyboard.getWidth() / 2f;
            float halfWidth = paint.measureText(message) / 2f + dp(13);
            bounds.set(x - halfWidth, dp(6), x + halfWidth, dp(32));
            paint.setColor(commandColor);
            canvas.drawRoundRect(bounds, dp(13), dp(13), paint);
            paint.setColor(foreground);
            canvas.drawText(message, x, bounds.centerY() - (paint.ascent() + paint.descent()) / 2f, paint);
        }
    }

    private final class FocusOutline {
        private final RectF bounds = new RectF();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix glowMatrix = new Matrix();
        private SweepGradient glow;
        private int glowAccent, glowHighlight;
        private ValueAnimator motion;

        FocusOutline() {
            paint.setStyle(Paint.Style.STROKE);
        }

        void follow(Button key, boolean animate) {
            if (motion != null) motion.cancel();
            if (key == null) {
                bounds.setEmpty();
                keyboard.invalidate();
                return;
            }
            if (key.getWidth() == 0) return;
            RectF end = new RectF();
            keyBounds(key, end);
            if (!animate || bounds.isEmpty() || !animateFocus) {
                bounds.set(end);
                keyboard.invalidate();
                return;
            }
            RectF start = new RectF(bounds);
            motion = ValueAnimator.ofFloat(0f, 1f);
            motion.setDuration(110);
            motion.setInterpolator(UiMotion.ENTER);
            motion.addUpdateListener(animator -> {
                float t = (float) animator.getAnimatedValue();
                bounds.set(start.left + (end.left - start.left) * t, start.top + (end.top - start.top) * t,
                        start.right + (end.right - start.right) * t, start.bottom + (end.bottom - start.bottom) * t);
                keyboard.invalidate();
            });
            motion.start();
        }

        void draw(Canvas canvas) {
            if (bounds.isEmpty()) return;
            if (animateFocus && keyboard.isShown()) {
                if (glow == null || glowAccent != accent || glowHighlight != foreground) {
                    glowAccent = accent;
                    glowHighlight = foreground;
                    int base = withAlpha(accent, 135);
                    glow = new SweepGradient(0, 0, new int[]{base, base, accent, foreground, accent, base},
                            new float[]{0f, 0.43f, 0.64f, 0.78f, 0.91f, 1f});
                }
                long phase = AnimationUtils.currentAnimationTimeMillis() % 1800;
                glowMatrix.setRotate(phase * (360f / 1800));
                glowMatrix.postTranslate(bounds.centerX(), bounds.centerY());
                glow.setLocalMatrix(glowMatrix);
                paint.setShader(glow);
                paint.setAlpha(38);
                drawStroke(canvas, 7);
                paint.setAlpha(94);
                drawStroke(canvas, 4);
                paint.setAlpha(255);
                drawStroke(canvas, 2);
                paint.setShader(null);
                keyboard.postInvalidateOnAnimation();
            } else {
                paint.setColor(withAlpha(accent, 44));
                drawStroke(canvas, 5);
                paint.setColor(accent);
                drawStroke(canvas, 2);
            }
        }

        private void drawStroke(Canvas canvas, int width) {
            paint.setStrokeWidth(dp(width));
            canvas.drawRoundRect(bounds, dp(8), dp(8), paint);
        }

        void stop() {
            if (motion != null) motion.cancel();
        }
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
