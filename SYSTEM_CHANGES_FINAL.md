# Final System Modifications

Since `file_contexts` is already correct, you likely need to grant permissions in `update_engine.te`.

## 1. Add Allow Rules for update_engine

The `update_engine` process needs permission to read files labeled `ota_package_file`. It also seems to require DAC override capabilities based on your logs.

**File to Edit**: `device/rockchip/common/sepolicy/vendor/update_engine.te`
(If this file doesn't exist, look for `sepolicy/private/update_engine.te` or create a new file `device/rockchip/common/sepolicy/vendor/update_engine_custom.te` and ensure it's included in `BoardConfig.mk`).

**Add the following lines:**

```sepolicy
# Allow update_engine to read OTA packages
allow update_engine ota_package_file:dir { search getattr open read };
allow update_engine ota_package_file:file { getattr open read map };

# Fix "avc: denied { dac_read_search / dac_override }" errors
# This allows update_engine to bypass file permission checks if needed
allow update_engine self:capability { dac_override dac_read_search };
```

## 2. Verify System_App Permissions (Optional)
Ensure `system_app` (your app) can still write to it. Your grep showed this likely exists (`system_app.te`), but double check:

```sepolicy
allow system_app ota_package_file:dir create_dir_perms;
allow system_app ota_package_file:file create_file_perms;
```

## 3. Rebuild and Flash
1.  `make bootimage`
2.  `make systemimage`
3.  Flash the device.

This should resolve both the "Permission Denied" (SELinux) and the DAC capabilities errors.
