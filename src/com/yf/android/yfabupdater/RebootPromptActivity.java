package com.yf.android.yfabupdater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.PowerManager;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Button;

/**
 * A transparent Activity that shows a dialog prompting the user to reboot
 * after a successful OTA update.
 */
public class RebootPromptActivity extends Activity {

    private static final String TAG = "RebootPromptActivity";
    public static final String EXTRA_SUCCESS = "update_success";
    /** Optional human readable failure reason, shown when EXTRA_SUCCESS is false. */
    public static final String EXTRA_REASON = "update_failure_reason";
    private static final long COUNTDOWN_TIME_MS = 15000; // 15 seconds
    private static final long COUNTDOWN_INTERVAL_MS = 1000; // 1 second

    private CountDownTimer mCountDownTimer;
    private AlertDialog mRebootDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Make the activity appear as a dialog overlay
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        boolean success = getIntent().getBooleanExtra(EXTRA_SUCCESS, false);

        if (success) {
            showRebootDialog();
        } else {
            showFailureDialog(getIntent().getStringExtra(EXTRA_REASON));
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Cancel the countdown timer to avoid memory leaks
        if (mCountDownTimer != null) {
            mCountDownTimer.cancel();
            mCountDownTimer = null;
        }
    }

    private void showRebootDialog() {
        mRebootDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.update_complete_title)
                .setMessage(R.string.update_complete_message)
                .setPositiveButton(R.string.reboot_now, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelCountDown();
                        rebootSystem();
                    }
                })
                .setNegativeButton(R.string.reboot_later, new DialogInterface.OnClickListener() {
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
                        cancelCountDown();
                        finish();
                    }
                })
                .create();

        mRebootDialog.show();

        // Start the countdown timer
        startCountDown();
    }

    private void startCountDown() {
        mCountDownTimer = new CountDownTimer(COUNTDOWN_TIME_MS, COUNTDOWN_INTERVAL_MS) {
            @Override
            public void onTick(long millisUntilFinished) {
                int secondsRemaining = (int) (millisUntilFinished / 1000);
                if (mRebootDialog != null && mRebootDialog.isShowing()) {
                    Button positiveButton = mRebootDialog.getButton(AlertDialog.BUTTON_POSITIVE);
                    if (positiveButton != null) {
                        String buttonText = getString(R.string.reboot_now_countdown, secondsRemaining);
                        positiveButton.setText(buttonText);
                    }
                }
            }

            @Override
            public void onFinish() {
                Log.i(TAG, "Countdown finished, auto-rebooting...");
                if (mRebootDialog != null && mRebootDialog.isShowing()) {
                    mRebootDialog.dismiss();
                }
                rebootSystem();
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
     * @param reason what went wrong, in the user’s language; the generic message is
     *               used when the caller has nothing more specific to say
     */
    private void showFailureDialog(String reason) {
        String message = reason != null && !reason.isEmpty()
                ? reason
                : getString(R.string.update_failed_message);
        Log.w(TAG, "Update failed: " + message);
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_failed_title)
                .setMessage(message)
                .setPositiveButton(R.string.ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                })
                .setCancelable(true)
                .show();
    }

    private void rebootSystem() {
        Log.i(TAG, "Rebooting system...");
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                pm.reboot(null);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to reboot", e);
            // Fallback: try shell command
            try {
                Runtime.getRuntime().exec(new String[] { "su", "-c", "reboot" });
            } catch (Exception ex) {
                Log.e(TAG, "Fallback reboot also failed", ex);
            }
        }
        finish();
    }
}

