package com.yf.android.yfabupdater.services;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UpdateEngine;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.Toast;

import com.yf.android.yfabupdater.R;
import com.yf.android.yfabupdater.RebootPromptActivity;
import com.yf.android.yfabupdater.UpdateConfig;
import com.yf.android.yfabupdater.UpdateManager;
import com.yf.android.yfabupdater.UpdaterState;
import com.yf.android.yfabupdater.util.FileUtils;
import com.yf.android.yfabupdater.util.PackageFiles;
import com.yf.android.yfabupdater.util.UpdateEngineErrorCodes;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the whole local update: stages the package into {@link PackageFiles#OTA_PACKAGE_DIR},
 * hands it to update_engine and reports what happens.
 *
 * <p>Everything long-running lives here rather than in an Activity, so that neither the
 * copy of a multi-gigabyte package nor the install is lost when the user navigates away.
 * A UI that wants to show progress binds and registers a {@link ProgressListener}; when
 * nothing is bound, the ongoing notification is the only surface.
 */
public class BackgroundUpdateService extends Service {

    private static final String TAG = "BackgroundUpdateService";
    public static final String EXTRA_PATH = "path";

    private static final String CHANNEL_ID = "ota_update_channel";
    private static final int NOTIFICATION_ID = 1;
    private static final String STAGED_PACKAGE_NAME = "update.zip";

    /** Upper bound on how long we are willing to keep the CPU awake. */
    private static final long WAKELOCK_TIMEOUT_MS = 60 * 60 * 1000L;

    /** Staging the package into {@code /data/ota_package}. */
    public static final int PHASE_COPYING = 0;
    /** Parsing the package and handing it to update_engine. */
    public static final int PHASE_PREPARING = 1;
    /** update_engine is writing the payload to the inactive slot. */
    public static final int PHASE_INSTALLING = 2;

    /**
     * Lets a foreground UI follow the update. Callbacks are delivered on the main thread.
     */
    public interface ProgressListener {
        /**
         * @param phase   one of the {@code PHASE_*} constants
         * @param label   localized description of what is happening
         * @param percent 0..100 within the current phase
         */
        void onUpdateProgress(int phase, String label, int percent);

        /** Terminal callback; {@code reason} is non-null only when {@code success} is false. */
        void onUpdateFinished(boolean success, String reason);
    }

    /** Local-only binder, the service is not exported. */
    public class LocalBinder extends Binder {
        public BackgroundUpdateService getService() {
            return BackgroundUpdateService.this;
        }
    }

    private final IBinder mBinder = new LocalBinder();

    /** Set for the whole lifetime of one update, guards against a second start request. */
    private final AtomicBoolean mBusy = new AtomicBoolean(false);
    /** Makes the terminal path run exactly once, whichever callback gets there first. */
    private final AtomicBoolean mFinished = new AtomicBoolean(false);
    private final AtomicBoolean mSlotSwitchRequested = new AtomicBoolean(false);

    private UpdateManager mUpdateManager;
    private HandlerThread mHandlerThread;
    private Handler mHandler;
    private Handler mMainHandler;
    private PowerManager.WakeLock mWakeLock;

    private volatile ProgressListener mListener;
    private volatile File mStagedFile;

    // Written from the staging thread, from update_engine binder callbacks and from the
    // main thread, so keep the reads honest.
    private volatile int mPhase = PHASE_PREPARING;
    private volatile String mPhaseLabel;
    private volatile int mPercent = 0;
    private volatile int mLastNotifiedPercent = -1;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "onCreate");
        mHandlerThread = new HandlerThread("UpdateManagerHandler");
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mMainHandler = new Handler(Looper.getMainLooper());
        mPhaseLabel = getString(R.string.phase_preparing);

        PowerManager pm = getSystemService(PowerManager.class);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        mWakeLock.setReferenceCounted(false);

        createNotificationChannel();

        // UpdateManager delivers PrepareUpdateService results on the handler it is given,
        // and update_engine callbacks arrive on binder threads.
        mUpdateManager = new UpdateManager(new UpdateEngine(), mMainHandler);
        mUpdateManager.setOnEngineCompleteCallback(this::onEnginePayloadApplicationComplete);
        mUpdateManager.setOnStateChangeCallback(this::onUpdaterStateChange);
        mUpdateManager.setOnProgressUpdateCallback(this::onEngineProgress);
        mUpdateManager.setOnEngineStatusUpdateCallback(this::onEngineStatusUpdate);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "onStartCommand");
        // Every caller reaches us through startForegroundService(), which requires a
        // startForeground() for each request - including the ones we turn down below.
        startForegroundWithNotification();

        if (intent == null || !intent.hasExtra(EXTRA_PATH)) {
            Log.e(TAG, "No path provided in intent");
            if (!mBusy.get()) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        String path = intent.getStringExtra(EXTRA_PATH);
        if (!mBusy.compareAndSet(false, true)) {
            // Never stopSelf() here: the update already running owns this service.
            Log.w(TAG, "Update already in progress, ignoring request for " + path);
            Toast.makeText(this, R.string.error_update_in_progress, Toast.LENGTH_SHORT).show();
            return START_NOT_STICKY;
        }

        Log.d(TAG, "Starting update with path: " + path);
        // stopSelf() does not destroy the service while a UI is still bound, so this
        // instance can be handed a second update; start it from a clean slate.
        mFinished.set(false);
        mSlotSwitchRequested.set(false);
        mStagedFile = null;
        setPhase(PHASE_PREPARING, getString(R.string.phase_preparing), 0);
        acquireWakeLock();
        mHandler.post(() -> handleUpdate(path));
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    /**
     * Registers (or clears, when {@code listener} is null) the UI that follows this
     * update. The current state is replayed immediately so a UI that binds late, or
     * re-binds after being recreated, is never left showing 0%.
     */
    public void setProgressListener(ProgressListener listener) {
        mListener = listener;
        if (listener != null) {
            final int phase = mPhase;
            final String label = mPhaseLabel;
            final int percent = mPercent;
            mMainHandler.post(() -> {
                ProgressListener l = mListener;
                if (l != null) {
                    l.onUpdateProgress(phase, label, percent);
                }
            });
        }
    }

    // ---------------------------------------------------------------- staging + install

    private void handleUpdate(String sourcePath) {
        File sourceFile = new File(sourcePath);
        if (!sourceFile.isFile()) {
            finishWithFailure(getString(R.string.error_source_missing, sourcePath));
            return;
        }

        File updateDir = new File(PackageFiles.OTA_PACKAGE_DIR);
        File destFile = new File(updateDir, STAGED_PACKAGE_NAME);
        mStagedFile = destFile;

        // The package may already be staged in /data/ota_package. Copying a file onto
        // itself truncates it to 0 bytes, so this check must happen before anything opens
        // destFile for writing.
        if (FileUtils.isSameFile(sourceFile, destFile)) {
            Log.i(TAG, "Package is already staged at " + destFile + ", skipping copy");
            FileUtils.makeReadable(destFile);
            startUpdate(destFile);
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
            finishWithFailure(getString(R.string.error_ota_dir_missing, updateDir.getPath()));
            return;
        }

        // Drop whatever a previous run left behind before measuring free space: it may be
        // a truncated package from an interrupted copy, and it is about to be overwritten
        // anyway. Anything still needed took the "already staged" branch above.
        FileUtils.deleteQuietly(destFile);

        long sourceSize = sourceFile.length();
        if (sourceSize <= 0) {
            finishWithFailure(getString(R.string.error_source_empty, sourcePath));
            return;
        }
        long usableSpace = updateDir.getUsableSpace();
        if (usableSpace < sourceSize) {
            Log.e(TAG, "Not enough free space in " + updateDir + ": need " + sourceSize
                    + ", available " + usableSpace);
            finishWithFailure(getString(R.string.error_no_space,
                    Formatter.formatFileSize(this, sourceSize),
                    Formatter.formatFileSize(this, usableSpace)));
            return;
        }

        Log.d(TAG, "Copying file from " + sourcePath + " to " + destFile.getAbsolutePath()
                + " (" + sourceSize + " bytes)");
        setPhase(PHASE_COPYING, getString(R.string.phase_copying), 0);

        try {
            FileUtils.copyFile(sourceFile, destFile,
                    (copied, total) -> publishProgress((int) (copied * 100 / total)));

            // Free up storage once the copy is safe, but never touch a package sitting on
            // removable media.
            if (isInternalStorage(sourcePath)) {
                FileUtils.deleteQuietly(sourceFile);
            }

            startUpdate(destFile);
        } catch (IOException e) {
            Log.e(TAG, "Failed to copy file", e);
            finishWithFailure(getString(R.string.error_copy_failed));
        }
    }

    private void startUpdate(File packageFile) {
        setPhase(PHASE_PREPARING, getString(R.string.phase_preparing), 0);
        UpdateConfig config = UpdateConfig.fromLocalFile(packageFile.getAbsolutePath());
        mUpdateManager.bind();
        try {
            mUpdateManager.applyUpdate(this, config);
        } catch (UpdaterState.InvalidTransitionException e) {
            Log.e(TAG, "Failed to apply update", e);
            finishWithFailure(getString(R.string.error_apply_failed));
        }
    }

    /** @return true if {@code path} lives on internal (emulated) storage. */
    private static boolean isInternalStorage(String path) {
        return path.startsWith("/sdcard/") || path.startsWith("/storage/emulated/");
    }

    // ------------------------------------------------------------------ engine callbacks

    private void onUpdaterStateChange(int state) {
        Log.i(TAG, "UpdaterStateChange state=" + UpdaterState.getStateText(state));
        if (state == UpdaterState.ERROR) {
            // This is where a preparation failure surfaces. It used to be logged and
            // nothing else, so the notification sat at "preparing" forever and the
            // service never went away.
            finishWithFailure(describeFailure());
        }
    }

    private String describeFailure() {
        switch (mUpdateManager.getFailureKind()) {
            case UpdateManager.FAILURE_PREPARE:
                return getString(R.string.error_prepare_failed);
            case UpdateManager.FAILURE_APPLY:
                return getString(R.string.error_apply_failed);
            case UpdateManager.FAILURE_ENGINE:
                return UpdateEngineErrorCodes.toUserMessage(
                        this, mUpdateManager.getEngineErrorCode());
            default:
                return getString(R.string.update_failed_message);
        }
    }

    private void onEngineStatusUpdate(int status) {
        setPhase(PHASE_INSTALLING, getStatusText(status), mPercent);
    }

    private void onEngineProgress(double progress) {
        publishProgress((int) (progress * 100));
    }

    private void onEnginePayloadApplicationComplete(int errorCode) {
        Log.i(TAG, "PayloadApplicationCompleted - errorCode=" + errorCode);
        if (!UpdateEngineErrorCodes.isUpdateSucceeded(errorCode)) {
            // onUpdaterStateChange(ERROR) normally gets here first; finishWithFailure()
            // only runs once and both paths produce the same message.
            finishWithFailure(UpdateEngineErrorCodes.toUserMessage(this, errorCode));
            return;
        }

        if (mUpdateManager.isManualSwitchSlotRequired()
                && mSlotSwitchRequested.compareAndSet(false, true)) {
            // The payload is written but the bootloader still points at the old slot.
            // setSwitchSlotOnReboot() re-applies the same payload, so the staged package
            // has to survive until that second completion arrives here.
            Log.i(TAG, "Payload applied, switching slot before finishing");
            mUpdateManager.setSwitchSlotOnReboot();
            return;
        }

        finishWithSuccess();
    }

    // ---------------------------------------------------------------------- termination

    private void finishWithSuccess() {
        if (!mFinished.compareAndSet(false, true)) {
            return;
        }
        Log.i(TAG, "Update applied successfully");
        // The payload now lives on the inactive slot; the multi-gigabyte package is dead
        // weight from here on.
        FileUtils.deleteQuietly(mStagedFile);
        finish(true, null);
    }

    private void finishWithFailure(String reason) {
        if (!mFinished.compareAndSet(false, true)) {
            return;
        }
        Log.e(TAG, "Update failed: " + reason);
        FileUtils.deleteQuietly(mStagedFile);
        finish(false, reason);
    }

    private void finish(boolean success, String reason) {
        stopForeground(STOP_FOREGROUND_REMOVE);
        showResultNotification(success, reason);
        notifyFinished(success, reason);
        showRebootPrompt(success, reason);
        releaseWakeLock();
        mBusy.set(false);
        stopSelf();
    }

    private void showRebootPrompt(boolean success, String reason) {
        Intent intent = new Intent(this, RebootPromptActivity.class);
        intent.putExtra(RebootPromptActivity.EXTRA_SUCCESS, success);
        intent.putExtra(RebootPromptActivity.EXTRA_REASON, reason);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }

    private void notifyFinished(boolean success, String reason) {
        mMainHandler.post(() -> {
            ProgressListener l = mListener;
            if (l != null) {
                l.onUpdateFinished(success, reason);
            }
        });
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "onDestroy");
        releaseWakeLock();
        if (mUpdateManager != null) {
            mUpdateManager.unbind();
        }
        if (mHandlerThread != null) {
            mHandlerThread.quitSafely();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------------- wakelock

    private void acquireWakeLock() {
        if (mWakeLock != null && !mWakeLock.isHeld()) {
            // Staging a package off a slow USB stick takes minutes, and neither that nor
            // the install should be suspended when the screen goes off.
            mWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        }
    }

    private void releaseWakeLock() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    // --------------------------------------------------------------- progress reporting

    private void setPhase(int phase, String label, int percent) {
        mPhase = phase;
        mPhaseLabel = label;
        mLastNotifiedPercent = -1;
        publishProgress(percent);
    }

    /**
     * Publishes {@code percent} to the bound UI and the notification. This runs for every
     * 64 KB of a multi-gigabyte copy, so anything that has not actually changed returns
     * immediately.
     */
    private void publishProgress(int percent) {
        int clamped = clampPercent(percent);
        if (clamped == mLastNotifiedPercent) {
            return;
        }
        mPercent = clamped;
        mLastNotifiedPercent = clamped;

        final int phase = mPhase;
        final String label = mPhaseLabel;
        mMainHandler.post(() -> {
            ProgressListener l = mListener;
            if (l != null) {
                l.onUpdateProgress(phase, label, clamped);
            }
        });
        updateNotification();
    }

    private static int clampPercent(int percent) {
        return percent < 0 ? 0 : (percent > 100 ? 100 : percent);
    }

    private String getStatusText(int status) {
        switch (status) {
            case UpdateEngine.UpdateStatusConstants.IDLE:
                return getString(R.string.status_idle);
            case UpdateEngine.UpdateStatusConstants.CHECKING_FOR_UPDATE:
                return getString(R.string.status_checking);
            case UpdateEngine.UpdateStatusConstants.UPDATE_AVAILABLE:
                return getString(R.string.status_update_available);
            case UpdateEngine.UpdateStatusConstants.DOWNLOADING:
                return getString(R.string.status_downloading);
            case UpdateEngine.UpdateStatusConstants.VERIFYING:
                return getString(R.string.status_verifying);
            case UpdateEngine.UpdateStatusConstants.FINALIZING:
                return getString(R.string.status_finalizing);
            case UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT:
                return getString(R.string.status_updated_need_reboot);
            case UpdateEngine.UpdateStatusConstants.REPORTING_ERROR_EVENT:
                return getString(R.string.status_reporting_error);
            case UpdateEngine.UpdateStatusConstants.ATTEMPTING_ROLLBACK:
                return getString(R.string.status_rollback);
            case UpdateEngine.UpdateStatusConstants.DISABLED:
                return getString(R.string.status_disabled);
            default:
                return getString(R.string.status_installing);
        }
    }

    // ---------------------------------------------------------------------- notification

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_title),
                NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildOngoingNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_progress, mPhaseLabel, mPercent))
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setProgress(100, mPercent, false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
    }

    private void startForegroundWithNotification() {
        Notification notification = buildOngoingNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification() {
        if (mFinished.get()) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildOngoingNotification());
        }
    }

    private void showResultNotification(boolean success, String reason) {
        String title = getString(success
                ? R.string.update_success_title
                : R.string.update_failed_title);
        String content = success
                ? getString(R.string.update_success_message)
                : (reason != null ? reason : getString(R.string.update_failed_message));

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(new Notification.BigTextStyle().bigText(content))
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(false)
                .setAutoCancel(true)
                .build();

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            // stopForeground(STOP_FOREGROUND_REMOVE) took the ongoing notification down,
            // so re-using the id here posts a plain dismissible one.
            nm.notify(NOTIFICATION_ID, notification);
        }
    }
}
