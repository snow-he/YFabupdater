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
import com.yf.android.yfabupdater.util.FileUtils;
import com.yf.android.yfabupdater.util.PackageFiles;
import com.yf.android.yfabupdater.util.UpdateEngineErrorCodes;

import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.IOException;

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
        if (!sourceFile.isFile()) {
            Log.e(TAG, "Source file does not exist: " + sourcePath);
            abort();
            return;
        }

        File updateDir = new File(PackageFiles.OTA_PACKAGE_DIR);
        File destFile = new File(updateDir, "update.zip");

        // The package may already be staged in /data/ota_package (USB flow copies it
        // there directly). Copying a file onto itself truncates it to 0 bytes, so this
        // check must happen before anything opens destFile for writing.
        if (FileUtils.isSameFile(sourceFile, destFile)) {
            Log.i(TAG, "Package is already staged at " + destFile + ", skipping copy");
            startStagedUpdate(destFile);
            return;
        }

        // The directory must be created by init (see init.rk30board.rc):
        //   mkdir /data/ota_package 0777 system system
        //   restorecon /data/ota_package
        // Creating it from the app would label it system_data_file and update_engine
        // would not be able to read the package.
        if (!updateDir.isDirectory()) {
            Log.e(TAG, updateDir + " is missing or not accessible; check init.rc mkdir/restorecon "
                    + "and the ota_package_file rules in system_app.te");
        }

        long sourceSize = sourceFile.length();
        if (sourceSize <= 0) {
            Log.e(TAG, "Source file is empty: " + sourcePath);
            abort();
            return;
        }
        if (updateDir.getUsableSpace() < sourceSize) {
            Log.e(TAG, "Not enough free space in " + updateDir + ": need " + sourceSize
                    + ", available " + updateDir.getUsableSpace());
            abort();
            return;
        }

        Log.d(TAG, "Copying file from " + sourcePath + " to " + destFile.getAbsolutePath()
                + " (" + sourceSize + " bytes)");

        try {
            FileUtils.copyFile(sourceFile, destFile);

            // Delete source file after successful copy to free up storage, but never
            // touch a package sitting on removable media.
            if (isInternalStorage(sourcePath)) {
                if (sourceFile.delete()) {
                    Log.i(TAG, "Source file deleted: " + sourceFile.getAbsolutePath());
                } else {
                    Log.w(TAG, "Failed to delete source file: " + sourceFile.getAbsolutePath());
                }
            }

            startStagedUpdate(destFile);
        } catch (IOException e) {
            Log.e(TAG, "Failed to copy file", e);
            abort();
        }
    }

    /**
     * Makes the staged package readable by update_engine and kicks off the update.
     *
     * <p>This is the single exit point for both the "copied here" and the "already
     * staged" paths: files created by an app get mode 0600 (umask 0077), and
     * update_engine runs without CAP_DAC_OVERRIDE, so an un-chmod'ed package fails with
     * {@code Couldn't open /data/ota_package/update.zip} / EACCES plus
     * {@code avc: denied { dac_read_search }} on the update_engine domain.
     */
    private void startStagedUpdate(File packageFile) {
        try {
            Os.chmod(packageFile.getAbsolutePath(), 0644);
        } catch (ErrnoException e) {
            Log.e(TAG, "Failed to chmod file: " + packageFile.getAbsolutePath(), e);
        }
        startUpdate(packageFile.getAbsolutePath());
    }

    /** @return true if {@code path} lives on internal (emulated) storage. */
    private static boolean isInternalStorage(String path) {
        return path.startsWith("/sdcard/") || path.startsWith("/storage/emulated/");
    }

    private void abort() {
        stopForeground(true);
        stopSelf();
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
