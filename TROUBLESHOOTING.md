# OTA Update Troubleshooting

## Manual Trigger (adb)

Push the package to internal storage and broadcast its path:

```bash
adb push update.zip /sdcard/update.zip
adb shell am broadcast -a yf.action.SYSTEM_UPDATE -n com.yf.android.yfabupdater/.OtaUpdateReceiver --es path "/sdcard/update.zip" -f 0x01000000
```

The service stages the package into `/data/ota_package/update.zip`. Passing that
staged path as `--es path` is also safe — the copy is skipped when source and
destination are the same file.

## Broadcast Not Received

If the broadcast command `adb shell am broadcast -a yf.action.SYSTEM_UPDATE ...` is not working:

1.  **Use Explicit Broadcast**:
    Some Android versions restrict implicit broadcasts. Specify the component explicitly:
    ```bash
    adb shell am broadcast -a yf.action.SYSTEM_UPDATE -n com.yf.android.yfabupdater/.OtaUpdateReceiver --es path "/data/ota_package/update.zip"
    ```

2.  **App State**:
    If the app was Force Stopped, it won't receive broadcasts. Add the `-f 0x01000000` flag to include stopped packages, or manually launch the app once.
    ```bash
    adb shell am broadcast -a yf.action.SYSTEM_UPDATE -n com.yf.android.yfabupdater/.OtaUpdateReceiver --es path "/data/ota_package/update.zip" -f 0x01000000
    ```

3.  **Check Logs**:
    Run logcat to see if the receiver is triggered:
    ```bash
    adb logcat -s OtaUpdateReceiver BackgroundUpdateService
    ```

## Code Verification
The code in `OtaUpdateReceiver.java` and `AndroidManifest.xml` appears correct:
*   Action `yf.action.SYSTEM_UPDATE` is registered.
*   Receiver is exported.
*   Service start logic handles Android O+ foreground requirements.
