package app.pocketoverlay;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public final class SdCardCleanup extends JobService {
    private static final String THUMBNAILS = ".thumbnails";
    private static final String DATABASE_UUID = ".database_uuid";
    private static final String NO_MEDIA = ".nomedia";
    static final List<String> FOLDERS = Arrays.asList("Alarms", "Audiobooks", "DCIM", "Documents",
            "Movies", "Music", "Notifications", "Pictures", "Podcasts", "Recordings", "Ringtones");
    static final String INTERNAL = "internal";
    static final List<String> INTERNAL_FOLDERS = Arrays.asList("Music", "Movies");
    private static final String VOLUME = "sd_cleanup_volume";
    private static final String FOLDER_PREFIX = "sd_cleanup_folders_";
    private static final int JOB_ID = 12942;
    private static final long MOUNT_DELAY_MS = 20_000;
    private static final String TAG = "PocketPlusSdCleanup";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Thread worker;

    static boolean hasAccess() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    static List<StorageVolume> mountedCards(Context context) {
        List<StorageVolume> volumes = new ArrayList<>();
        for (StorageVolume volume : context.getSystemService(StorageManager.class).getStorageVolumes()) {
            if (volume.isRemovable() && !volume.isPrimary() && volume.getUuid() != null
                    && Environment.MEDIA_MOUNTED.equals(volume.getState())) {
                volumes.add(volume);
            }
        }
        return volumes;
    }

    static String activeCard(Context context) {
        return OverlaySettings.open(context).getString(VOLUME, "");
    }

    static Set<String> selectedFolders(Context context, String uuid) {
        return OverlaySettings.open(context).getStringSet(FOLDER_PREFIX + uuid, Collections.emptySet());
    }

    static void configure(Context context, String uuid, Set<String> folders) {
        SharedPreferences.Editor edit = OverlaySettings.open(context).edit();
        if (!INTERNAL.equals(uuid)) {
            if (folders.isEmpty()) edit.remove(VOLUME);
            else edit.putString(VOLUME, uuid);
        }
        edit.putStringSet(FOLDER_PREFIX + uuid, folders).apply();
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        schedule(context, 0);
    }

    static void turnOff(Context context) {
        OverlaySettings.open(context).edit().remove(VOLUME).apply();
        context.getSystemService(JobScheduler.class).cancel(JOB_ID);
        schedule(context, 0);
    }

    static File internalRoot(Context context) {
        if (Build.VERSION.SDK_INT < 30) return null;
        StorageVolume primary = context.getSystemService(StorageManager.class).getPrimaryStorageVolume();
        return primary.isEmulated() && Environment.MEDIA_MOUNTED.equals(primary.getState())
                ? primary.getDirectory() : null;
    }

    private static boolean enabled(Context context) {
        return hasAccess() && (!activeCard(context).isEmpty() || !selectedFolders(context, INTERNAL).isEmpty());
    }

    private static void schedule(Context context, long delayMs) {
        if (!enabled(context)) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, SdCardCleanup.class))
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 5_000)
                .build();
        context.getSystemService(JobScheduler.class).schedule(job);
    }

    public static final class Startup extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MEDIA_MOUNTED.equals(action)) {
                schedule(context, MOUNT_DELAY_MS);
            }
        }
    }

    @Override
    public boolean onStartJob(JobParameters parameters) {
        if (!enabled(this)) return false;
        worker = new Thread(() -> {
            Thread running = Thread.currentThread();
            try {
                cleanVolume(activeCard(this));
                cleanFolders(INTERNAL, internalRoot(this), INTERNAL_FOLDERS);
            } finally {
                handler.post(() -> {
                    if (worker == running) {
                        worker = null;
                        jobFinished(parameters, false);
                    }
                });
            }
        }, TAG);
        worker.start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters parameters) {
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        return false;
    }

    private void cleanVolume(String uuid) {
        if (Build.VERSION.SDK_INT < 30 || uuid.isEmpty()) return;
        for (StorageVolume volume : mountedCards(this)) {
            if (!uuid.equals(volume.getUuid())) continue;
            cleanFolders(uuid, volume.getDirectory(), FOLDERS);
            return;
        }
    }

    private void cleanFolders(String target, File root, List<String> allowedFolders) {
        if (root == null || selectedFolders(this, target).isEmpty()) return;
        for (String name : allowedFolders) {
            if (Thread.currentThread().isInterrupted() || !hasAccess()) return;
            if (!INTERNAL.equals(target) && !target.equals(activeCard(this))) return;
            if (!selectedFolders(this, target).contains(name)) continue;
            File folder = new File(root, name);
            if (!folder.isDirectory()) continue;
            try {
                removeThumbnailMarkers(folder);
                if (removeEmptyDirectory(folder)) Log.i(TAG, "Removed " + name + " from " + target);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException error) {
                Log.w(TAG, "Could not clean " + name + " on " + target, error);
            }
        }
    }

    private static boolean hasOnlyThumbnailFolder(String[] names) {
        return names != null && names.length == 1 && THUMBNAILS.equals(names[0]);
    }

    private static String[] mediaProviderMarkers(File folder) {
        String name = folder.getName();
        if (!"Music".equals(name) && !"Movies".equals(name) && !"Pictures".equals(name)) return null;
        File thumbnails = new File(folder, THUMBNAILS);
        if (!hasOnlyThumbnailFolder(folder.list())
                || !Files.isDirectory(thumbnails.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
        String[] names = thumbnails.list();
        if (names == null || names.length == 0) return names;
        boolean validUuid = false;
        for (String entry : names) {
            File marker = new File(thumbnails, entry);
            if (!Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
            if (DATABASE_UUID.equals(entry)) {
                validUuid = isDatabaseUuid(marker);
                if (!validUuid) return null;
            } else if (!NO_MEDIA.equals(entry) || marker.length() != 0) {
                return null;
            }
        }
        return validUuid ? names : null;
    }

    private static boolean isDatabaseUuid(File marker) {
        byte[] contents = new byte[36];
        try (DataInputStream input = new DataInputStream(Files.newInputStream(marker.toPath()))) {
            input.readFully(contents);
            return input.read() == -1 && new String(contents, StandardCharsets.US_ASCII)
                    .matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
        } catch (IOException unreadable) {
            return false;
        }
    }

    static int folderStatus(File folder) {
        if (!folder.isDirectory()) return R.string.sd_cleanup_absent;
        String[] entries = folder.list();
        if (entries != null && entries.length == 0) return R.string.sd_cleanup_empty;
        if (mediaProviderMarkers(folder) != null) return R.string.sd_cleanup_android_markers;
        return entries == null ? R.string.sd_cleanup_present : R.string.sd_cleanup_has_content;
    }

    private static void removeThumbnailMarkers(File folder) throws IOException, InterruptedException {
        String[] markers = mediaProviderMarkers(folder);
        if (markers == null) return;
        File thumbnails = new File(folder, THUMBNAILS);
        for (String name : markers) Files.deleteIfExists(new File(thumbnails, name).toPath());
        removeEmptyDirectory(thumbnails);
    }

    private static boolean removeEmptyDirectory(File folder) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("/system/bin/rmdir", folder.getAbsolutePath()).start();
        try {
            return process.waitFor() == 0;
        } finally {
            process.destroy();
        }
    }
}
