# System Modification Guide for OTA

To ensure `update_engine` can access OTA packages in `/data/ota_package/` on User builds, apply the following changes to your device source code.

## 1. SELinux: file_contexts

Define the SELinux label for the directory and its content. This ensures new files inherit the `ota_package_file` label.

**File:** `system/sepolicy/private/file_contexts` (already exists in AOSP)

```sepolicy
/data/ota_package(/.*)?          u:object_r:ota_package_file:s0
```

> **Note:** This rule usually already exists in AOSP. If you add it again, you will get a "Multiple same specifications" error during compilation. Check first with `grep -r "/data/ota_package" system/sepolicy/`.

## 2. SELinux: Allow Rules for system_app (Critical!)

The `system_app` domain (your updater app) needs permission to **write** AND **setattr** (chmod) files in `/data/ota_package/`.

**File:** `device/rockchip/sys_sepolicy/system_ext/private/system_app.te`
(this is the directory wired into `SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS` by
`device/rockchip/rockchip_generic/BoardConfigCommon.mk`; the copies under
`device/rockchip/common/sepolicy/` are not compiled for this target)

```sepolicy
# Allow system_app to create, write, read, and chmod files in ota_package_file
allow system_app ota_package_file:dir create_dir_perms;
allow system_app ota_package_file:file create_file_perms;
```

> **Important:** Use the macros rather than hand-written permission lists. An explicit
> `dir { search write read add_name }` is missing `getattr` and `open`, which makes
> `File.exists()` on `/data/ota_package` return false and `realpath()` fail with
> `EACCES` — you will see `avc: denied { getattr }` / `{ setattr }` for
> `tclass=dir` in logcat. A hand-written `file { create write read open
> getattr setattr }` is likewise missing `map`: `java.util.zip.ZipFile` mmaps the
> staged package to read its central directory, so
> `PayloadSpecs.forNonStreaming()` fails with `avc: denied { map } ... tclass=file`
> and the update never reaches update_engine.

> **Do not** grant `system_app` read access to `file_contexts_file`. The app must not
> call `SELinux.restorecon()`: files created under `/data/ota_package` already inherit
> the `ota_package_file` label from the parent directory.

## 3. SELinux: Allow Rules for update_engine

The `update_engine` domain needs permission to **read** files labeled `ota_package_file`.

**File:** `device/rockchip/common/sepolicy/vendor/update_engine.te` (or `public/update_engine.te`)

```sepolicy
# Allow update_engine to read OTA packages
allow update_engine ota_package_file:dir { search getattr open read };
allow update_engine ota_package_file:file { getattr open read map };
```

> **Warning:** Do NOT add `allow update_engine self:capability { dac_override dac_read_search };` - this will violate `neverallow` rules and fail to compile on User builds.

> **DAC, not SELinux:** because `update_engine` has no `CAP_DAC_OVERRIDE`, the package
> must pass ordinary permission checks. Files created by an app are `0600` (umask
> `0077`), so the updater must `chmod 0644` the staged package. Symptom when it does
> not: `avc: denied { dac_read_search }` / `{ dac_override }` on `tclass=capability`
> plus `Couldn't open /data/ota_package/update.zip` and `ErrorCode 9`
> (`kDownloadTransferError`) — note the denials name a capability, not
> `ota_package_file`, which is how you tell DAC from SELinux.

## 4. Init: Directory Creation

Ensure the directory is created with correct permissions and ownership at boot.

**File:** `device/rockchip/common/rootdir/init.rk30board.rc` (or similar init file)

```rc
on post-fs-data
    mkdir /data/ota_package 0777 system system
    restorecon /data/ota_package
```

> **Note:** Use one-line format for `mkdir`. The `restorecon` ensures the directory gets the correct SELinux label.

## 5. Rebuild

After applying these changes:

1.  Clean build (recommended): `make clean` or `rm -rf out/`
2.  Build boot image: `make bootimage`
3.  Build system image: `make systemimage` (or `make superimage`)
4.  Flash the new images to the device

## Summary of Required Changes

| File | Change |
|------|--------|
| `system_app.te` | Add `setattr` to file permissions |
| `update_engine.te` | Add read permissions for `ota_package_file` |
| `init.rc` | Create directory with `0777` and run `restorecon` |

## Troubleshooting

If you still see `EACCES` errors after these changes:

1. Check Logcat for `avc: denied` messages to identify missing permissions
2. Verify the file has correct SELinux label: `ls -laZ /data/ota_package/`
3. Verify file permissions: `ls -la /data/ota_package/`
4. Check if `restorecon` succeeded in your app's Logcat output
