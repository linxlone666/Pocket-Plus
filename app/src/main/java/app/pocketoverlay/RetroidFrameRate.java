package app.pocketoverlay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Reads foreground presentation timestamps through the stock firmware service. */
final class RetroidFrameRate {
    private static final long LAYER_RECHECK_NS = 4_000_000_000L;
    private static final int MAX_LAYER_TRIES = 4;
    private static final int PRESENTATION_SAMPLE_COUNT = 31;
    private static final Pattern DROIDDECK_GAME_LAYER = Pattern.compile("droiddeck_wayland_game(?:#[0-9]+)?");

    private final RetroidFirmware firmware = new RetroidFirmware();
    private String activity;
    private String layer;
    private long nextLayerSearch;

    Reading read(boolean frameTimes) {
        String foreground = firmware.foregroundActivity();
        if (!foreground.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")
                || foreground.startsWith("com.android.systemui/")) {
            activity = layer = null;
            return Reading.UNAVAILABLE;
        }
        if (!foreground.equals(activity)) {
            activity = foreground;
            layer = null;
            nextLayerSearch = 0;
        }

        Reading cached = layer == null ? Reading.UNAVAILABLE : readLayer(layer, frameTimes);
        long now = System.nanoTime();
        if (now < nextLayerSearch) return cached;
        nextLayerSearch = now + LAYER_RECHECK_NS;

        List<String> layers = findLayers(foreground);

        int tries = 0;
        for (String candidate : layers) {
            if (candidate.equals(layer)) {
                if (Float.isFinite(cached.fps)) return cached;
                continue;
            }
            if (tries++ == MAX_LAYER_TRIES) break;
            Reading reading = readLayer(candidate, frameTimes);
            if (Float.isFinite(reading.fps)) {
                layer = candidate;
                return reading;
            }
        }
        return cached;
    }

    private Reading readLayer(String name, boolean frameTimes) {
        // Keep the short reply within the firmware's buffer.
        int count = frameTimes ? PRESENTATION_SAMPLE_COUNT : 8;
        String timestamps = firmware.query("dumpsys -t 1 SurfaceFlinger --latency " + quote(name)
                + " | awk '$2>0 && $2<9223372036854775807{print $2}' | tail -" + count + " | xargs");
        return calculateReading(timestamps, System.nanoTime(), frameTimes);
    }

    private List<String> findLayers(String foreground) {
        int slash = foreground.indexOf('/');
        String app = foreground.substring(0, slash);
        String fullActivity = foreground.charAt(slash + 1) == '.'
                ? app + "/" + app + foreground.substring(slash + 1) : foreground;
        boolean droidDeckSession = fullActivity.endsWith(".SessionActivity")
                && (app.equals("com.droiddeck.launcher") || app.equals("com.steamdeck.launcher")
                        || fullActivity.substring(slash + 1).startsWith("com.droiddeck.launcher."));
        // The Wayland game surface is separate from the Android session's control surface.
        String nativeLayer = droidDeckSession ? " -e droiddeck_wayland_game" : "";
        // Retroid's shell service returns a single line. Join candidates before it reads stdout.
        String names = firmware.query("dumpsys -t 1 SurfaceFlinger --list | grep -F -e "
                + quote(app) + nativeLayer
                + " | grep -vE '^(Background for |Dim Layer)|ActivityRecord|Splash Screen|animation-leash'"
                + " | tail -8 | tr '\\n' '\\t'");
        Pattern owner = Pattern.compile("(?<![A-Za-z0-9_.])" + Pattern.quote(app) + "(?![A-Za-z0-9_.])");
        List<String> layers = new ArrayList<>();
        for (String name : names.split("\\t")) {
            if (owner.matcher(name).find() || (droidDeckSession && DROIDDECK_GAME_LAYER.matcher(name).matches())) {
                layers.add(name);
            }
        }
        layers.sort(Comparator.comparingInt(name -> layerPriority(name, foreground, fullActivity)));
        return layers;
    }

    private static int layerPriority(String name, String activity, String fullActivity) {
        if (DROIDDECK_GAME_LAYER.matcher(name).matches()) return -1;
        boolean match = name.contains(activity) || name.contains(fullActivity);
        boolean surface = name.startsWith("SurfaceView");
        return (match ? 0 : 4) + (surface ? 0 : 2) + (name.contains("BLAST") ? 0 : 1);
    }

    static Reading calculateReading(String timestamps, long now, boolean includePresentations) {
        TreeSet<Long> presented = new TreeSet<>();
        for (String timestamp : timestamps.split("\\s+")) {
            try {
                long time = Long.parseLong(timestamp);
                if (time > 0 && time < Long.MAX_VALUE) {
                    presented.add(time);
                }
            } catch (NumberFormatException ignored) {
                // No frame data or a firmware diagnostic.
            }
        }
        if (presented.size() < 2) {
            return Reading.UNAVAILABLE;
        }
        long newest = presented.last();
        long age = now - newest;
        if (age < 0 || age > 1_500_000_000L) {
            return Reading.UNAVAILABLE;
        }
        long[] times = new long[presented.size()];
        int index = 0;
        for (long time : presented) times[index++] = time;
        int first = Math.max(0, times.length - 8);
        while (newest - times[first] > 1_000_000_000L) first++;
        long span = newest - times[first];
        if (span <= 0) return Reading.UNAVAILABLE;
        float fps = (times.length - 1 - first) * 1_000_000_000f / span;
        return new Reading(fps, includePresentations ? times : null);
    }

    static final class Reading {
        static final Reading UNAVAILABLE = new Reading(Float.NaN, null);
        final float fps;
        final long[] presentations;

        Reading(float fps, long[] presentations) {
            this.fps = fps;
            this.presentations = presentations;
        }
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

}
