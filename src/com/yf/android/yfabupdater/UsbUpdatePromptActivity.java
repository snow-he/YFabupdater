package com.yf.android.yfabupdater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.IBinder;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.yf.android.yfabupdater.services.BackgroundUpdateService;

import java.io.File;

/**
 * Prompts the user when an OTA update.zip is found on USB storage, then follows the
 * update.
 *
 * <p>The Activity owns nothing but the UI: staging the package and installing it belong
 * to {@link BackgroundUpdateService}, which survives this Activity being destroyed. We
 * bind to it only to mirror its progress on screen; leaving this screen (or having it
 * killed) no longer interrupts a multi-gigabyte copy.
 */
public class UsbUpdatePromptActivity extends Activity
        implements BackgroundUpdateService.ProgressListener {

    private static final String TAG = "UsbUpdatePromptActivity";
    public static final String EXTRA_UPDATE_FILE_PATH = "update_file_path";
    private static final long COUNTDOWN_TIME_MS = 15000; // 15 seconds
    private static final long COUNTDOWN_INTERVAL_MS = 1000; // 1 second

    private String mUpdateFilePath;
    private CountDownTimer mCountDownTimer;
    private AlertDialog mPromptDialog;
    private AlertDialog mProgressDialog;
    private ProgressBar mProgressBar;
    private TextView mProgressText;

    private BackgroundUpdateService mService;
    private boolean mBound;
    private int mShownPhase = -1;

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mService = ((BackgroundUpdateService.LocalBinder) binder).getService();
            // The service replays its current phase and progress on registration, so a
            // late bind still shows the right thing.
            mService.setProgressListener(UsbUpdatePromptActivity.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Make the activity appear as a dialog overlay
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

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
        if (mBound) {
            if (mService != null) {
                mService.setProgressListener(null);
            }
            unbindService(mConnection);
            mBound = false;
        }
    }

    /**
     * Show the confirmation dialog with 15-second countdown.
     */
    private void showPromptDialog() {
        mPromptDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.usb_update_found_title)
                .setMessage(R.string.usb_update_found_message)
                .setPositiveButton(R.string.usb_update_confirm, (dialog, which) -> {
                    cancelCountDown();
                    startUpdate();
                })
                .setNegativeButton(R.string.usb_update_cancel, (dialog, which) -> {
                    cancelCountDown();
                    finish();
                })
                .setCancelable(false)
                .create();

        mPromptDialog.show();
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
                        positiveButton.setText(
                                getString(R.string.usb_update_confirm_countdown, secondsRemaining));
                    }
                }
            }

            @Override
            public void onFinish() {
                Log.i(TAG, "Countdown finished, auto-confirming update...");
                if (mPromptDialog != null && mPromptDialog.isShowing()) {
                    mPromptDialog.dismiss();
                }
                startUpdate();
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
     * Hands the package to the service and starts mirroring its progress.
     */
    private void startUpdate() {
        File sourceFile = new File(mUpdateFilePath);
        if (!sourceFile.isFile()) {
            // Cheap pre-check so an unplugged stick does not have to spin up the service
            // just to report the same thing.
            Log.e(TAG, "Source file does not exist: " + mUpdateFilePath);
            showErrorAndFinish(getString(R.string.usb_update_file_not_found));
            return;
        }

        showProgressDialog();

        Intent intent = new Intent(this, BackgroundUpdateService.class);
        intent.putExtra(BackgroundUpdateService.EXTRA_PATH, mUpdateFilePath);
        startForegroundService(intent);
        mBound = bindService(intent, mConnection, 0);
        if (!mBound) {
            Log.w(TAG, "Could not bind to the update service, progress will only be "
                    + "visible in the notification");
        }
    }

    private void showProgressDialog() {
        mProgressDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.usb_update_copying_title)
                .setView(createProgressView())
                // The update keeps running in the service; this only hides the dialog.
                .setNegativeButton(R.string.run_in_background, (dialog, which) -> finish())
                .setCancelable(false)
                .create();

        mProgressDialog.show();
    }

    /**
     * Create a simple progress view with ProgressBar and TextView.
     */
    private View createProgressView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);

        mProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgressBar.setMax(100);
        mProgressBar.setProgress(0);
        mProgressBar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        layout.addView(mProgressBar);

        mProgressText = new TextView(this);
        mProgressText.setText(getString(R.string.usb_update_copying_progress, 0));
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        textParams.topMargin = (int) (10 * getResources().getDisplayMetrics().density);
        mProgressText.setLayoutParams(textParams);
        mProgressText.setGravity(Gravity.CENTER);
        layout.addView(mProgressText);

        return layout;
    }

    // ------------------------------------------- BackgroundUpdateService.ProgressListener

    @Override
    public void onUpdateProgress(int phase, String label, int percent) {
        if (mProgressDialog == null || !mProgressDialog.isShowing()) {
            return;
        }
        if (phase != mShownPhase) {
            mShownPhase = phase;
            mProgressDialog.setTitle(phase == BackgroundUpdateService.PHASE_COPYING
                    ? R.string.usb_update_copying_title
                    : R.string.usb_update_installing_title);
        }
        if (mProgressBar != null) {
            mProgressBar.setProgress(percent);
        }
        if (mProgressText != null) {
            mProgressText.setText(getString(R.string.notification_progress, label, percent));
        }
    }

    @Override
    public void onUpdateFinished(boolean success, String reason) {
        // The service puts the outcome on screen itself (RebootPromptActivity), this
        // dialog just gets out of the way.
        Log.i(TAG, "Update finished, success=" + success);
        if (mProgressDialog != null && mProgressDialog.isShowing()) {
            mProgressDialog.dismiss();
        }
        finish();
    }

    /**
     * Show an error message and finish the activity.
     */
    private void showErrorAndFinish(String errorMessage) {
        if (mProgressDialog != null && mProgressDialog.isShowing()) {
            mProgressDialog.dismiss();
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.usb_update_error_title)
                .setMessage(errorMessage)
                .setPositiveButton(R.string.ok, (dialog, which) -> finish())
                .setCancelable(false)
                .show();
    }
}
