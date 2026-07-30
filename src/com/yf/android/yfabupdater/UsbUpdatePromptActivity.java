package com.yf.android.yfabupdater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.yf.android.yfabupdater.util.FileUtils;
import com.yf.android.yfabupdater.util.PackageFiles;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Activity that prompts the user when an OTA update.zip is found on USB
 * storage.
 * Shows a countdown timer (15 seconds) and then automatically proceeds.
 * Displays copy progress and triggers the update broadcast when complete.
 */
public class UsbUpdatePromptActivity extends Activity {

    private static final String TAG = "UsbUpdatePromptActivity";
    public static final String EXTRA_UPDATE_FILE_PATH = "update_file_path";
    private static final long COUNTDOWN_TIME_MS = 15000; // 15 seconds
    private static final long COUNTDOWN_INTERVAL_MS = 1000; // 1 second
    // Stage the package straight into the OTA directory: update_engine can only read it
    // from there, and going through /sdcard first would copy the whole package twice.
    private static final String DEST_DIR = PackageFiles.OTA_PACKAGE_DIR;
    private static final String UPDATE_ACTION = "yf.action.SYSTEM_UPDATE";
    private static final String EXTRA_PATH = "path";

    private String mUpdateFilePath;
    private CountDownTimer mCountDownTimer;
    private AlertDialog mPromptDialog;
    private AlertDialog mProgressDialog;
    private ProgressBar mProgressBar;
    private TextView mProgressText;
    private ExecutorService mExecutor;
    private Handler mMainHandler;
    private boolean mIsCopying = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Make the activity appear as a dialog overlay
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mMainHandler = new Handler(Looper.getMainLooper());
        mExecutor = Executors.newSingleThreadExecutor();

        mUpdateFilePath = getIntent().getStringExtra(EXTRA_UPDATE_FILE_PATH);
        if (mUpdateFilePath == null || mUpdateFilePath.isEmpty()) {
            Log.e(TAG, "No update file path provided");
            finish();
            return;
        }

        Log.i(TAG, "Update file path: " + mUpdateFilePath);
        showPromptDialog();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancelCountDown();
        if (mExecutor != null && !mExecutor.isShutdown()) {
            mExecutor.shutdownNow();
        }
    }

    /**
     * Show the confirmation dialog with 15-second countdown.
     */
    private void showPromptDialog() {
        mPromptDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.usb_update_found_title)
                .setMessage(R.string.usb_update_found_message)
                .setPositiveButton(R.string.usb_update_confirm, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelCountDown();
                        startFileCopy();
                    }
                })
                .setNegativeButton(R.string.usb_update_cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelCountDown();
                        finish();
                    }
                })
                .setCancelable(false)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface dialog) {
                        if (!mIsCopying) {
                            cancelCountDown();
                        }
                    }
                })
                .create();

        mPromptDialog.show();

        // Start the countdown timer
        startCountDown();
    }

    private void startCountDown() {
        mCountDownTimer = new CountDownTimer(COUNTDOWN_TIME_MS, COUNTDOWN_INTERVAL_MS) {
            @Override
            public void onTick(long millisUntilFinished) {
                int secondsRemaining = (int) (millisUntilFinished / 1000);
                if (mPromptDialog != null && mPromptDialog.isShowing()) {
                    Button positiveButton = mPromptDialog.getButton(AlertDialog.BUTTON_POSITIVE);
                    if (positiveButton != null) {
                        String buttonText = getString(R.string.usb_update_confirm_countdown, secondsRemaining);
                        positiveButton.setText(buttonText);
                    }
                }
            }

            @Override
            public void onFinish() {
                Log.i(TAG, "Countdown finished, auto-confirming update...");
                if (mPromptDialog != null && mPromptDialog.isShowing()) {
                    mPromptDialog.dismiss();
                }
                startFileCopy();
            }
        }.start();
    }

    private void cancelCountDown() {
        if (mCountDownTimer != null) {
            mCountDownTimer.cancel();
            mCountDownTimer = null;
        }
    }

    /**
     * Show the progress dialog and start copying the file.
     */
    private void startFileCopy() {
        mIsCopying = true;

        // Create progress dialog
        View progressView = LayoutInflater.from(this).inflate(
                android.R.layout.simple_list_item_2, null);

        // Create a custom layout for progress
        mProgressDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.usb_update_copying_title)
                .setView(createProgressView())
                .setCancelable(false)
                .create();

        mProgressDialog.show();

        // Start the copy operation in background
        mExecutor.execute(this::copyUpdateFile);
    }

    /**
     * Create a simple progress view with ProgressBar and TextView.
     */
    private View createProgressView() {
        // Create a vertical LinearLayout to hold progress bar and text
        android.widget.LinearLayout layout = new android.widget.LinearLayout(this);
        layout.setOrientation(android.widget.LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);

        // Progress bar
        mProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgressBar.setMax(100);
        mProgressBar.setProgress(0);
        android.widget.LinearLayout.LayoutParams progressParams = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        mProgressBar.setLayoutParams(progressParams);
        layout.addView(mProgressBar);

        // Progress text
        mProgressText = new TextView(this);
        mProgressText.setText(getString(R.string.usb_update_copying_progress, 0));
        android.widget.LinearLayout.LayoutParams textParams = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        textParams.topMargin = (int) (10 * getResources().getDisplayMetrics().density);
        mProgressText.setLayoutParams(textParams);
        mProgressText.setGravity(android.view.Gravity.CENTER);
        layout.addView(mProgressText);

        return layout;
    }

    /**
     * Copy the update file into the OTA directory (runs on background thread).
     */
    private void copyUpdateFile() {
        File sourceFile = new File(mUpdateFilePath);
        File destDir = new File(DEST_DIR);
        File destFile = new File(destDir, "update.zip");

        if (!sourceFile.isFile()) {
            Log.e(TAG, "Source file does not exist: " + mUpdateFilePath);
            showErrorAndFinish(getString(R.string.usb_update_file_not_found));
            return;
        }

        // Opening destFile for writing truncates it, so a source that resolves to the
        // same file would be wiped and we would install an empty package.
        if (FileUtils.isSameFile(sourceFile, destFile)) {
            Log.i(TAG, "Package is already staged at " + destFile + ", skipping copy");
            mMainHandler.post(() -> onCopyComplete(destFile.getAbsolutePath()));
            return;
        }

        long totalBytes = sourceFile.length();
        if (totalBytes <= 0) {
            Log.e(TAG, "Source file is empty: " + mUpdateFilePath);
            showErrorAndFinish(getString(R.string.usb_update_copy_failed));
            return;
        }
        if (destDir.getUsableSpace() < totalBytes) {
            Log.e(TAG, "Not enough free space in " + destDir + ": need " + totalBytes
                    + ", available " + destDir.getUsableSpace());
            showErrorAndFinish(getString(R.string.usb_update_copy_failed));
            return;
        }

        long copiedBytes = 0;

        try (FileInputStream is = new FileInputStream(sourceFile);
                FileOutputStream os = new FileOutputStream(destFile)) {

            byte[] buffer = new byte[65536]; // 64KB buffer for better performance
            int length;
            int lastReportedProgress = -1;

            while ((length = is.read(buffer)) > 0) {
                os.write(buffer, 0, length);
                copiedBytes += length;

                // Calculate and report progress
                int progress = (int) ((copiedBytes * 100) / totalBytes);
                if (progress != lastReportedProgress) {
                    lastReportedProgress = progress;
                    final int finalProgress = progress;
                    mMainHandler.post(() -> updateProgress(finalProgress));
                }
            }

            os.flush();
            os.getFD().sync();

            if (copiedBytes != totalBytes || destFile.length() != totalBytes) {
                Log.e(TAG, "Incomplete copy: expected " + totalBytes + " bytes, wrote "
                        + copiedBytes + ", destination is " + destFile.length());
                showErrorAndFinish(getString(R.string.usb_update_copy_failed));
                return;
            }

            // Files created by an app are 0600 (umask 0077) and update_engine has no
            // CAP_DAC_OVERRIDE, so the package must be world readable.
            try {
                Os.chmod(destFile.getAbsolutePath(), 0644);
            } catch (ErrnoException e) {
                Log.e(TAG, "Failed to chmod " + destFile.getAbsolutePath(), e);
            }

            Log.i(TAG, "File copy completed: " + destFile.getAbsolutePath()
                    + " (" + copiedBytes + " bytes)");

            // Update UI to show completion
            mMainHandler.post(() -> onCopyComplete(destFile.getAbsolutePath()));

        } catch (IOException e) {
            Log.e(TAG, "Failed to copy file", e);
            showErrorAndFinish(getString(R.string.usb_update_copy_failed));
        }
    }

    /**
     * Update the progress UI (called on main thread).
     */
    private void updateProgress(int progress) {
        if (mProgressBar != null) {
            mProgressBar.setProgress(progress);
        }
        if (mProgressText != null) {
            mProgressText.setText(getString(R.string.usb_update_copying_progress, progress));
        }
    }

    /**
     * Called when file copy is complete (called on main thread).
     */
    private void onCopyComplete(String destFilePath) {
        Log.i(TAG, "Copy complete, sending update broadcast...");

        // Dismiss progress dialog
        if (mProgressDialog != null && mProgressDialog.isShowing()) {
            mProgressDialog.dismiss();
        }

        // Send the update broadcast
        sendUpdateBroadcast(destFilePath);

        // Finish the activity
        finish();
    }

    /**
     * Send the yf.action.SYSTEM_UPDATE broadcast with the file path.
     */
    private void sendUpdateBroadcast(String filePath) {
        Intent intent = new Intent(UPDATE_ACTION);
        intent.putExtra(EXTRA_PATH, filePath);
        intent.setPackage(getPackageName()); // Limit to this app
        sendBroadcast(intent);
        Log.i(TAG, "Sent update broadcast with path: " + filePath);
    }

    /**
     * Show an error message and finish the activity.
     */
    private void showErrorAndFinish(String errorMessage) {
        mMainHandler.post(() -> {
            // Dismiss progress dialog if showing
            if (mProgressDialog != null && mProgressDialog.isShowing()) {
                mProgressDialog.dismiss();
            }

            // Show error dialog
            new AlertDialog.Builder(UsbUpdatePromptActivity.this)
                    .setTitle(R.string.usb_update_error_title)
                    .setMessage(errorMessage)
                    .setPositiveButton(R.string.ok, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            finish();
                        }
                    })
                    .setCancelable(false)
                    .show();
        });
    }
}
