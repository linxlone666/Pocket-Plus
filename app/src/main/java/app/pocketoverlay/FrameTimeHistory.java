package app.pocketoverlay;

import java.util.Arrays;

/** Keeps a fixed-rate graph of peak presentation intervals. */
final class FrameTimeHistory {
    static final String KEY = "frame_times";
    static final int LENGTH = 48;
    private static final long WINDOW_NS = 250_000_000L;

    private final float[] history = new float[LENGTH];
    private String source;
    private int count;
    private long lastPresentation;
    private long window = -1;
    private float peak;
    private float[] snapshot;

    float[] update(String nextSource, long[] presentations) {
        if (nextSource == null || !nextSource.equals(source)) {
            clear();
            source = nextSource;
        }
        if (presentations == null) return snapshot;
        boolean changed = false;
        for (int i = 1; i < presentations.length; i++) {
            long end = presentations[i];
            if (end <= lastPresentation) continue;
            long next = end / WINDOW_NS;
            if (next != window) {
                if (window >= 0) {
                    append(peak);
                    for (long missed = Math.max(window + 1, next - LENGTH + 1); missed < next; missed++) {
                        append(Float.NaN);
                    }
                }
                window = next;
                peak = 0;
            }
            peak = Math.max(peak, (end - presentations[i - 1]) / 1_000_000f);
            lastPresentation = end;
            changed = true;
        }
        if (changed) {
            int start = Math.max(0, count + 1 - LENGTH);
            snapshot = Arrays.copyOfRange(history, start, count + 1);
            snapshot[snapshot.length - 1] = peak;
        }
        return snapshot;
    }

    private void append(float value) {
        if (count == LENGTH) System.arraycopy(history, 1, history, 0, LENGTH - 1);
        else count++;
        history[count - 1] = value;
    }

    void clear() {
        source = null;
        count = 0;
        lastPresentation = 0;
        window = -1;
        peak = 0;
        snapshot = null;
    }
}
