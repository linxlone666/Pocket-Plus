package app.pocketoverlay;

import android.content.res.ColorStateList;
import android.database.DataSetObserver;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.SparseBooleanArray;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckedTextView;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.TextView;

final class ChoicePopup {
    private ChoicePopup() {}

    static void style(ListView list, int surface, int selection, int textColor, int accent) {
        ListAdapter original = list.getAdapter();
        if (original == null) return;
        SparseBooleanArray choices = list.getCheckedItemPositions();
        SparseBooleanArray checked = choices == null ? null : choices.clone();
        int current = list.getCheckedItemPosition();
        list.setAdapter(new Rows(original, surface, selection, textColor, accent));
        if (checked != null) {
            for (int i = 0; i < checked.size(); i++) {
                if (checked.valueAt(i)) list.setItemChecked(checked.keyAt(i), true);
            }
        }
        list.setFocusableInTouchMode(true);
        list.requestFocus();
        if (current >= 0) list.setSelection(current);

        int horizontal = dp(list, 12);
        list.setPaddingRelative(horizontal, dp(list, 8), horizontal, dp(list, 8));
        list.setDivider(new ColorDrawable(0));
        list.setDividerHeight(dp(list, 3));
        list.setDrawSelectorOnTop(true);
        GradientDrawable focus = tile(list, 0);
        focus.setStroke(dp(list, 2), accent);
        StateListDrawable cursor = new StateListDrawable();
        cursor.addState(new int[]{android.R.attr.state_pressed}, tile(list, 0x28000000 | (accent & 0xffffff)));
        cursor.addState(new int[]{android.R.attr.state_focused}, focus);
        cursor.addState(new int[0], new ColorDrawable(0));
        list.setSelector(cursor);
    }

    static boolean handleController(ListView list, View focused, KeyEvent event, Runnable dismiss) {
        int key = event.getKeyCode();
        if (key != KeyEvent.KEYCODE_BUTTON_A && key != KeyEvent.KEYCODE_BUTTON_B) return false;
        if (key == KeyEvent.KEYCODE_BUTTON_A && focused != null && focused != list && !list.hasFocus()
                && !focused.isClickable()) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
            if (key == KeyEvent.KEYCODE_BUTTON_B) {
                dismiss.run();
            } else if (focused != null && !list.hasFocus() && focused.isClickable()) {
                focused.performClick();
            } else {
                int position = list.getSelectedItemPosition();
                if (position == ListView.INVALID_POSITION) position = list.getCheckedItemPosition();
                if (position == ListView.INVALID_POSITION) position = list.getFirstVisiblePosition();
                View row = list.getChildAt(position - list.getFirstVisiblePosition());
                if (row != null && list.getAdapter().isEnabled(position)) {
                    list.performItemClick(row, position, list.getItemIdAtPosition(position));
                }
            }
        }
        return true;
    }

    private static GradientDrawable tile(View view, int color) {
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(view, 12));
        background.setColor(color);
        return background;
    }

    private static int dp(View view, int value) {
        return Math.round(value * view.getResources().getDisplayMetrics().density);
    }

    private static final class Rows extends BaseAdapter {
        private final ListAdapter original;
        private final int surface, selection, text, accent;

        Rows(ListAdapter original, int surface, int selection, int text, int accent) {
            this.original = original;
            this.surface = surface;
            this.selection = selection;
            this.text = text;
            this.accent = accent;
        }

        @Override public int getCount() { return original.getCount(); }
        @Override public Object getItem(int position) { return original.getItem(position); }
        @Override public long getItemId(int position) { return original.getItemId(position); }
        @Override public boolean hasStableIds() { return original.hasStableIds(); }
        @Override public boolean areAllItemsEnabled() { return original.areAllItemsEnabled(); }
        @Override public boolean isEnabled(int position) { return original.isEnabled(position); }
        @Override public int getItemViewType(int position) { return original.getItemViewType(position); }
        @Override public int getViewTypeCount() { return original.getViewTypeCount(); }
        @Override public void registerDataSetObserver(DataSetObserver observer) { original.registerDataSetObserver(observer); }
        @Override public void unregisterDataSetObserver(DataSetObserver observer) { original.unregisterDataSetObserver(observer); }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            View row = original.getView(position, recycled, parent);
            if (recycled != row || !(row.getBackground() instanceof StateListDrawable)) {
                StateListDrawable background = new StateListDrawable();
                GradientDrawable active = tile(row, selection);
                background.addState(new int[]{android.R.attr.state_checked}, active);
                background.addState(new int[]{android.R.attr.state_activated}, active.getConstantState().newDrawable());
                background.addState(new int[0], tile(row, surface));
                row.setBackground(background);
                row.setMinimumHeight(dp(row, 48));
                row.setPaddingRelative(dp(row, 14), dp(row, 9), dp(row, 14), dp(row, 9));
                if (row instanceof TextView) {
                    TextView label = (TextView) row;
                    // Platform choice rows can have a fixed height. Allow long app and
                    // folder names to wrap at larger system font sizes.
                    if (label.getLayoutParams() != null) {
                        label.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    }
                    label.setSingleLine(false);
                    label.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
                    label.setTextColor(text);
                    label.setTextSize(14);
                    label.setTypeface(row.getResources().getFont(R.font.inter));
                    if (row instanceof CheckedTextView) {
                        ((CheckedTextView) row).setCheckMarkTintList(ColorStateList.valueOf(accent));
                    }
                }
            }
            return row;
        }
    }
}
