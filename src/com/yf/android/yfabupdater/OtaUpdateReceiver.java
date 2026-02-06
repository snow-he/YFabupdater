package com.yf.android.yfabupdater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.widget.Toast;

import com.yf.android.yfabupdater.services.BackgroundUpdateService;

/**
 * BroadcastReceiver to trigger OTA updates.
 * Expects action: com.yf.android.yfabupdater.START_UPDATE
 * Expects extra: path (String) - absolute path to the update package.
 */
public class OtaUpdateReceiver extends BroadcastReceiver {

    private static final String TAG = "OtaUpdateReceiver";
    private static final String ACTION_START_UPDATE = "com.yf.android.yfabupdater.START_UPDATE";
    private static final String ACTION_START_UPDATE_1 = "yf.action.SYSTEM_UPDATE";

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i(TAG, "onReceive invoked " + (intent != null ? intent.toString() : "null"));
        if (intent == null || intent.getAction() == null) {
            Log.w(TAG, "Intent or Action is null");
            return;
        }

        if (ACTION_START_UPDATE.equals(intent.getAction()) || ACTION_START_UPDATE_1.equals(intent.getAction())) {
            String path = intent.getStringExtra(BackgroundUpdateService.EXTRA_PATH);
            Log.i(TAG, "Received start update broadcast path=" + path);

            if (path != null) {
                Toast.makeText(context, R.string.ota_update_started, Toast.LENGTH_SHORT).show();
                Intent serviceIntent = new Intent(context, BackgroundUpdateService.class);
                serviceIntent.putExtra(BackgroundUpdateService.EXTRA_PATH, path);

                // For Android O and above, we must use startForegroundService because
                // we are starting it from the background (broadcast receiver).
                // The service must then call startForeground within 5 seconds.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent);
                } else {
                    context.startService(serviceIntent);
                }
            } else {
                Log.e(TAG, "Update path is missing in the broadcast intent.");
            }
        }
    }
}
