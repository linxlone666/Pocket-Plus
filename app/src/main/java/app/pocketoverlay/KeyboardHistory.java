package app.pocketoverlay;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/** Opt-in, process-local plain text. No clipboard contents in preferences or backups. */
final class KeyboardHistory implements ClipboardManager.OnPrimaryClipChangedListener,
        SharedPreferences.OnSharedPreferenceChangeListener {
    static final String ENABLED = "keyboard_history";
    private static final long LIFETIME = 60 * 60 * 1000L;
    private final List<Entry> items = new ArrayList<>();
    private final Context context;
    private final SharedPreferences settings;
    private final ClipboardManager clipboard;
    private final Handler handler;
    private final Runnable refresh;
    private final Runnable expire = this::prune;
    private boolean listening;
    boolean privateInput;

    static final class Entry {
        final String text;
        final long expires;

        Entry(String text) {
            this.text = text;
            expires = SystemClock.elapsedRealtime() + LIFETIME;
        }
    }

    KeyboardHistory(Context context, SharedPreferences settings, Handler handler, Runnable refresh) {
        this.context = context;
        this.settings = settings;
        this.handler = handler;
        this.refresh = refresh;
        clipboard = context.getSystemService(ClipboardManager.class);
        settings.registerOnSharedPreferenceChangeListener(this);
        updateListener();
    }

    boolean enabled() {
        return settings.getBoolean(ENABLED, false);
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (key == null || ENABLED.equals(key)) {
            updateListener();
            refresh.run();
        }
    }

    private void updateListener() {
        if (enabled() && !listening) {
            clipboard.addPrimaryClipChangedListener(this);
            listening = true;
        } else if (!enabled()) {
            stop();
        }
    }

    private void stop() {
        if (listening) clipboard.removePrimaryClipChangedListener(this);
        listening = false;
        handler.removeCallbacks(expire);
        items.clear();
    }

    void close() {
        settings.unregisterOnSharedPreferenceChangeListener(this);
        stop();
    }

    @Override public void onPrimaryClipChanged() {
        if (!listening || privateInput || !enabled()) return;
        if (!PocketKeyboard.COMPONENT.equals(Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD))) return;
        ClipData clip;
        try {
            clip = clipboard.getPrimaryClip();
        } catch (SecurityException ignored) {
            return;
        }
        String text = plainText(clip);
        if (text == null) return;
        items.removeIf(entry -> entry.text.equals(text));
        items.add(0, new Entry(text));
        if (items.size() > 6) items.remove(items.size() - 1);
        scheduleExpiry();
        refresh.run();
    }

    static String plainText(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) return null;
        ClipDescription description = clip.getDescription();
        if (description.getExtras() != null
                && description.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) return null;
        CharSequence value = clip.getItemAt(0).getText();
        if (value == null || value.length() == 0 || value.length() > 16384) return null;
        return value.toString();
    }

    List<Entry> recent() {
        items.removeIf(entry -> entry.expires <= SystemClock.elapsedRealtime());
        return new ArrayList<>(items);
    }

    private void prune() {
        if (items.removeIf(entry -> entry.expires <= SystemClock.elapsedRealtime())) refresh.run();
        scheduleExpiry();
    }

    private void scheduleExpiry() {
        handler.removeCallbacks(expire);
        if (!items.isEmpty()) {
            long remaining = items.get(items.size() - 1).expires - SystemClock.elapsedRealtime();
            handler.postDelayed(expire, Math.max(1L, remaining));
        }
    }

    void remove(Entry entry) {
        items.remove(entry);
        scheduleExpiry();
        refresh.run();
    }

    void clear() {
        items.clear();
        handler.removeCallbacks(expire);
        refresh.run();
    }
}
