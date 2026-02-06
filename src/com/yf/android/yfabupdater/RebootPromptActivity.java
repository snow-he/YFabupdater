package com.yf.android.yfabupdater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.PowerManager;
import android.util.Log;
import android.view.WindowManager;

/**
 * A transparent Activity that shows a dialog prompting the user to reboot
 * after a successful OTA update.
 */
public class RebootPromptActivity extends Activity {

    private static final String TAG = "RebootPromptActivity";
    public static final String EXTRA_SUCCESS = "update_success";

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
            showFailureDialog();
        }
    }

    private void showRebootDialog() {
        new AlertDialog.Builder(this)
                .setTitle("系统更新完成")
                .setMessage("系统已成功更新，是否立即重启以使更新生效？")
                .setPositiveButton("立即重启", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        rebootSystem();
                    }
                })
                .setNegativeButton("稍后重启", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                })
                .setCancelable(false)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface dialog) {
                        finish();
                    }
                })
                .show();
    }

    private void showFailureDialog() {
        new AlertDialog.Builder(this)
                .setTitle("系统更新失败")
                .setMessage("系统更新过程中发生错误，请稍后重试。")
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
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
