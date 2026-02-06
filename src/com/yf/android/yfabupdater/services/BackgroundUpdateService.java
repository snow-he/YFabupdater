package com.yf.android.yfabupdater.services;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.UpdateEngine;
import android.util.Log;

import com.yf.android.yfabupdater.UpdateConfig;
import com.yf.android.yfabupdater.UpdateManager;
import com.yf.android.yfabupdater.UpdaterState;
import com.yf.android.yfabupdater.RebootPromptActivity;
import com.yf.android.yfabupdater.util.UpdateEngineErrorCodes;

import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class BackgroundUpdateService extends Service {

    private static final String TAG = "BackgroundUpdateService";
    public static final String EXTRA_PATH = "path";

    private UpdateManager mUpdateManager;
    private HandlerThread mHandlerThread;
    private Handler mHandler;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "onCreate");
        mHandlerThread = new HandlerThread("UpdateManagerHandler");
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());

        // UpdateManager needs to run on the main thread or a thread with a looper?
        // UpdateManager uses Handler passing to PrepareUpdateService.
        // Let's use the main looper for callbacks to be safe, or check checks.
        // UpdateManager interacts with UpdateEngine which is Binder based.
        // Passed handler is for ResultReceiver of IntentService.

        mUpdateManager = new UpdateManager(new UpdateEngine(), new Handler(getMainLooper()));
        mUpdateManager.setOnEngineCompleteCallback(this::onEnginePayloadApplicationComplete);
        mUpdateManager.setOnStateChangeCallback(this::onUpdaterStateChange);
        mUpdateManager.setOnProgressUpdateCallback(this::onUpdateProgress);
        mUpdateManager.setOnEngineStatusUpdateCallback(this::onEngineStatusUpdate);
    }

    private int mCurrentStatus = UpdateEngine.UpdateStatusConstants.IDLE;
    private double mLastProgress = 0;

    private void onEngineStatusUpdate(int status) {
        mCurrentStatus = status;
        updateNotification((int) (mLastProgress * 100));
    }

    private void onUpdateProgress(double progress) {
        mLastProgress = progress;
        int progressPercent = (int) (progress * 100);
        updateNotification(progressPercent);
    }

    private void updateNotification(int progress) {
        String channelId = "ota_update_channel";
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, channelId);
        } else {
            builder = new Notification.Builder(this);
        }

        String statusText = getStatusText(mCurrentStatus);
        String contentText = statusText + " " + progress + "%";

        Notification notification = builder
                .setContentTitle("System Update")
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setProgress(100, progress, false)
                .setOnlyAlertOnce(true)
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(1, notification);
        }
    }

    private String getStatusText(int status) {
        switch (status) {
            case UpdateEngine.UpdateStatusConstants.IDLE:
                return "Idle";
            case UpdateEngine.UpdateStatusConstants.CHECKING_FOR_UPDATE:
                return "Checking for update...";
            case UpdateEngine.UpdateStatusConstants.UPDATE_AVAILABLE:
                return "Update available";
            case UpdateEngine.UpdateStatusConstants.DOWNLOADING:
                return "Downloading...";
            case UpdateEngine.UpdateStatusConstants.VERIFYING:
                return "Verifying...";
            case UpdateEngine.UpdateStatusConstants.FINALIZING:
                return "Finalizing...";
            case UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT:
                return "Update complete";
            case UpdateEngine.UpdateStatusConstants.REPORTING_ERROR_EVENT:
                return "Reporting error";
            case UpdateEngine.UpdateStatusConstants.ATTEMPTING_ROLLBACK:
                return "Attempting rollback";
            case UpdateEngine.UpdateStatusConstants.DISABLED:
                return "Disabled";
            default:
                return "Installing update...";
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "onStartCommand");
        if (intent != null && intent.hasExtra(EXTRA_PATH)) {
            String path = intent.getStringExtra(EXTRA_PATH);
            Log.d(TAG, "Starting update with path: " + path);
            startForegroundService();

            // Offload copy and update start to background handler
            mHandler.post(() -> {
                handleUpdate(path);
            });
        } else {
            Log.e(TAG, "No path provided in intent");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startForegroundService() {
        String channelId = "ota_update_channel";
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            android.app.NotificationChannel channel = new android.app.NotificationChannel(
                    channelId,
                    "System Update",
                    android.app.NotificationManager.IMPORTANCE_LOW);
            getSystemService(android.app.NotificationManager.class).createNotificationChannel(channel);
        }

        android.app.Notification.Builder builder;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            builder = new android.app.Notification.Builder(this, channelId);
        } else {
            builder = new android.app.Notification.Builder(this);
        }

        android.app.Notification notification = builder
                .setContentTitle("System Update")
                .setContentText("Starting update...")
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .build();

        if (android.os.Build.VERSION.SDK_INT >= 34) { // Android 14
            // FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED = 1024
            startForeground(1, notification, 1024);
        } else if (android.os.Build.VERSION.SDK_INT >= 29) {
            // Use 0 or appropriate type if needed, but system exempted is generic enough or
            // just normal startForeground
            // Actually, type parameter was added in Q (29).
            // 0 is manifest type, but let's stick to standard startForeground for older
            startForeground(1, notification);
        } else {
            startForeground(1, notification);
        }
    }

    private void handleUpdate(String sourcePath) {
        File sourceFile = new File(sourcePath);
        if (!sourceFile.exists()) {
            Log.e(TAG, "Source file does not exist: " + sourcePath);
            stopForeground(true);
            stopSelf();
            return;
        }

        File updateDir = new File("/data/ota_package");
        if (!updateDir.exists()) {
            if (!updateDir.mkdirs()) {
                Log.e(TAG, "Failed to create directory: " + updateDir.getAbsolutePath());
                // Try to proceed anyway, maybe it exists but mkdirs returned false (though
                // exists check should cover that)
                // or proceed with original path as fallback?
                // Requirement says "needs to copy", so failing here is appropriate.
            }
        }

        File destFile = new File(updateDir, "update.zip");
        Log.d(TAG, "Copying file from " + sourcePath + " to " + destFile.getAbsolutePath());

        try {
            // [FIX] Ensure parent directory is accessible by update_engine
            // (DAC_READ_SEARCH)
            try {
                Os.chmod(updateDir.getAbsolutePath(), 0777);
            } catch (ErrnoException e) {
                Log.e(TAG, "Failed to chmod directory: " + updateDir.getAbsolutePath(), e);
            }

            copyFile(sourceFile, destFile);
            try {
                Os.chmod(destFile.getAbsolutePath(), 0666);
            } catch (ErrnoException e) {
                Log.e(TAG, "Failed to chmod file: " + destFile.getAbsolutePath(), e);
            }

            // [FIX] Explicitly restore SELinux context to ensure update_engine can access
            // it
            // Using reflection because android.os.SELinux is hidden API
            try {
                Class<?> selinux = Class.forName("android.os.SELinux");
                java.lang.reflect.Method restorecon = selinux.getMethod("restorecon", File.class);
                if ((boolean) restorecon.invoke(null, destFile)) {
                    Log.i(TAG, "SELinux restorecon success for " + destFile.getAbsolutePath());
                } else {
                    Log.w(TAG, "SELinux restorecon failed for " + destFile.getAbsolutePath());
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to invoke SELinux.restorecon", e);
            }

            // Delete source file after successful copy to free up storage
            if (sourceFile.delete()) {
                Log.i(TAG, "Source file deleted: " + sourceFile.getAbsolutePath());
            } else {
                Log.w(TAG, "Failed to delete source file: " + sourceFile.getAbsolutePath());
            }

            startUpdate(destFile.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Failed to copy file", e);
            stopForeground(true);
            stopSelf();
        }
    }

    private void copyFile(File source, File dest) throws IOException {
        try (InputStream is = new FileInputStream(source);
                OutputStream os = new FileOutputStream(dest)) {
            byte[] buffer = new byte[1024];
            int length;
            while ((length = is.read(buffer)) > 0) {
                os.write(buffer, 0, length);
            }
        }
    }

    private void startUpdate(String path) {
        UpdateConfig config = UpdateConfig.fromLocalFile(path);
        // Bind to engine
        mUpdateManager.bind();

        try {
            // Context passed here is for starting PrepareUpdateService
            mUpdateManager.applyUpdate(this, config);
        } catch (UpdaterState.InvalidTransitionException e) {
            Log.e(TAG, "Failed to apply update", e);
            stopForeground(true);
            stopSelf();
        }
    }

    private void onEnginePayloadApplicationComplete(int errorCode) {
        Log.i(TAG, "PayloadApplicationCompleted - errorCode=" + errorCode);
        boolean success = UpdateEngineErrorCodes.isUpdateSucceeded(errorCode);
        if (success) {
            Log.i(TAG, "Update success, rebooting or switching slot...");
            // You might want to automatically switch slot if needed
            if (mUpdateManager.isManualSwitchSlotRequired()) {
                mUpdateManager.setSwitchSlotOnReboot();
            } else {
                // For now just stop service, system might need reboot
            }
        }

        // Stop foreground service FIRST, to remove the "Ongoing" notification
        stopForeground(true);

        // Launch RebootPromptActivity to show dialog
        Intent intent = new Intent(this, RebootPromptActivity.class);
        intent.putExtra(RebootPromptActivity.EXTRA_SUCCESS, success);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);

        stopSelf();
    }

    private void showResultNotification(boolean success) {
        String channelId = "ota_update_channel";

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, channelId);
        } else {
            builder = new Notification.Builder(this);
        }

        String title = success ? "System Update Successful" : "System Update Failed";
        String content = success ? "The system has been updated successfully."
                : "The system update failed. Please try again.";

        Notification notification = builder
                .setContentTitle(title)
                .setContentText(content)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(false)
                .setAutoCancel(true)
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            // Use a DIFFERENT ID if we want to be absolutely sure, or reuse 1.
            // Since we called stopForeground(true), ID 1 is gone.
            // Re-notifying ID 1 will create it as a standard notification.
            nm.notify(1, notification);
        }
    }

    private void onUpdaterStateChange(int state) {
        Log.i(TAG, "UpdaterStateChange state=" + state);
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "onDestroy");
        if (mUpdateManager != null) {
            mUpdateManager.unbind();
        }
        if (mHandlerThread != null) {
            mHandlerThread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
