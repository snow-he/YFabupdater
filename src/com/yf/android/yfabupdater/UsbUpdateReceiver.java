package com.yf.android.yfabupdater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.List;

/**
 * BroadcastReceiver to detect USB storage mount events and check for
 * update.zip.
 * When a USB drive is inserted and contains update.zip, launches
 * UsbUpdatePromptActivity.
 */
public class UsbUpdateReceiver extends BroadcastReceiver {

    private static final String TAG = "UsbUpdateReceiver";
    private static final String UPDATE_FILE_NAME = "update.zip";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }

        String action = intent.getAction();
        Log.i(TAG, "Received action: " + action);

        if (Intent.ACTION_MEDIA_MOUNTED.equals(action)) {
            // Get the mount path from the intent data
            String mountPath = null;
            if (intent.getData() != null) {
                mountPath = intent.getData().getPath();
            }

            if (mountPath == null) {
                // Try to get from StorageVolume (Android 7.0+)
                StorageVolume volume = intent.getParcelableExtra(StorageVolume.EXTRA_STORAGE_VOLUME);
                if (volume != null) {
                    mountPath = getVolumePath(volume);
                }
            }

            if (mountPath != null) {
                // MEDIA_MOUNTED also fires for internal (emulated) storage. Treating it
                // as removable media would make us "copy" /sdcard/update.zip onto itself
                // and truncate it to 0 bytes.
                if (isInternalStorage(mountPath)) {
                    Log.i(TAG, "Ignoring internal storage mount: " + mountPath);
                    return;
                }
                Log.i(TAG, "USB mounted at: " + mountPath);
                checkForUpdateFile(context, mountPath);
            } else {
                // Fallback: scan all mounted volumes
                Log.i(TAG, "Mount path not found in intent, scanning volumes...");
                scanAllVolumes(context);
            }
        }
    }

    /**
     * @return true if the mount point belongs to internal (emulated) storage.
     */
    private boolean isInternalStorage(String mountPath) {
        String path = mountPath.endsWith("/")
                ? mountPath.substring(0, mountPath.length() - 1)
                : mountPath;
        if (path.equals("/sdcard") || path.startsWith("/storage/emulated")) {
            return true;
        }
        File external = Environment.getExternalStorageDirectory();
        return external != null && path.equals(external.getAbsolutePath());
    }

    /**
     * Get the path from a StorageVolume using reflection (for compatibility).
     */
    private String getVolumePath(StorageVolume volume) {
        try {
            Method getPath = StorageVolume.class.getMethod("getPath");
            return (String) getPath.invoke(volume);
        } catch (Exception e) {
            Log.e(TAG, "Failed to get volume path via reflection", e);
            // Try getDirectory() for API 30+
            try {
                Method getDirectory = StorageVolume.class.getMethod("getDirectory");
                File dir = (File) getDirectory.invoke(volume);
                if (dir != null) {
                    return dir.getAbsolutePath();
                }
            } catch (Exception e2) {
                Log.e(TAG, "Failed to get volume directory", e2);
            }
        }
        return null;
    }

    /**
     * Scan all mounted storage volumes for update.zip.
     */
    private void scanAllVolumes(Context context) {
        StorageManager storageManager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
        if (storageManager == null) {
            return;
        }

        try {
            List<StorageVolume> volumes = storageManager.getStorageVolumes();
            for (StorageVolume volume : volumes) {
                // Skip primary (internal) storage
                if (volume.isPrimary()) {
                    continue;
                }

                String state = volume.getState();
                if (Environment.MEDIA_MOUNTED.equals(state)) {
                    String path = getVolumePath(volume);
                    if (path != null) {
                        Log.i(TAG, "Found mounted volume: " + path);
                        if (checkForUpdateFile(context, path)) {
                            return; // Found update file, stop scanning
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error scanning storage volumes", e);
        }
    }

    /**
     * Check if update.zip exists in the given path and launch prompt activity if
     * found.
     *
     * @return true if update file was found
     */
    private boolean checkForUpdateFile(Context context, String mountPath) {
        File updateFile = new File(mountPath, UPDATE_FILE_NAME);
        Log.i(TAG, "Checking for update file: " + updateFile.getAbsolutePath());

        if (updateFile.exists() && updateFile.isFile()) {
            Log.i(TAG, "Found update.zip at: " + updateFile.getAbsolutePath());

            // Launch the prompt activity
            Intent promptIntent = new Intent(context, UsbUpdatePromptActivity.class);
            promptIntent.putExtra(UsbUpdatePromptActivity.EXTRA_UPDATE_FILE_PATH, updateFile.getAbsolutePath());
            promptIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(promptIntent);
            return true;
        } else {
            Log.i(TAG, "No update.zip found at: " + mountPath);
            return false;
        }
    }
}
