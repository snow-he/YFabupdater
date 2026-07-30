package com.yf.android.yfabupdater.util;

import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Helpers for staging OTA packages.
 */
public final class FileUtils {

    private static final String TAG = "OtaFileUtils";
    private static final int BUFFER_SIZE = 64 * 1024;

    private FileUtils() {
    }

    /**
     * Returns whether both paths point at the same file on disk.
     *
     * <p>Comparing paths as strings is not enough: {@code /sdcard},
     * {@code /storage/self/primary} and {@code /storage/emulated/0} all resolve to the
     * same directory. Copying a file onto itself truncates it to 0 bytes, so every copy
     * must be guarded with this check.
     */
    public static boolean isSameFile(File a, File b) {
        try {
            StructStat sa = Os.stat(a.getAbsolutePath());
            StructStat sb = Os.stat(b.getAbsolutePath());
            return sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino;
        } catch (ErrnoException e) {
            // At least one of them does not exist (or is not reachable) - fall back to
            // comparing the resolved paths.
        }
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (IOException e) {
            Log.w(TAG, "Failed to canonicalize " + a + " / " + b, e);
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    /**
     * Copies {@code source} to {@code dest} and verifies the copy is complete.
     *
     * @throws IOException if the copy fails or the destination size does not match
     */
    public static void copyFile(File source, File dest) throws IOException {
        if (isSameFile(source, dest)) {
            throw new IOException("Refusing to copy " + source + " onto itself");
        }

        long expected = source.length();
        long copied = 0;

        try (FileInputStream is = new FileInputStream(source);
                FileOutputStream os = new FileOutputStream(dest)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int length;
            while ((length = is.read(buffer)) > 0) {
                os.write(buffer, 0, length);
                copied += length;
            }
            os.flush();
            os.getFD().sync();
        }

        if (copied != expected || dest.length() != expected) {
            throw new IOException("Incomplete copy of " + source + ": expected " + expected
                    + " bytes, wrote " + copied + ", destination is " + dest.length());
        }
    }
}
