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

    /** Notified while {@link #copyFile} makes progress. */
    public interface ProgressListener {
        /**
         * @param copied bytes written so far
         * @param total  total bytes to write
         */
        void onCopyProgress(long copied, long total);
    }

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
        copyFile(source, dest, null);
    }

    /**
     * Copies {@code source} to {@code dest}, reporting progress, and verifies the copy is
     * complete. The destination is left world readable, see {@link #makeReadable}.
     *
     * @param listener notified as bytes are written, may be {@code null}
     * @throws IOException if the copy fails or the destination size does not match
     */
    public static void copyFile(File source, File dest, ProgressListener listener)
            throws IOException {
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
                if (listener != null) {
                    listener.onCopyProgress(copied, expected);
                }
            }
            os.flush();
            os.getFD().sync();
        }

        if (copied != expected || dest.length() != expected) {
            throw new IOException("Incomplete copy of " + source + ": expected " + expected
                    + " bytes, wrote " + copied + ", destination is " + dest.length());
        }

        makeReadable(dest);
    }

    /**
     * Makes a staged package readable by update_engine.
     *
     * <p>Files created by an app get mode 0600 (umask 0077) and update_engine runs
     * without CAP_DAC_OVERRIDE, so an un-chmod'ed package fails with
     * {@code Couldn't open /data/ota_package/update.zip} / EACCES plus
     * {@code avc: denied { dac_read_search }} on the update_engine domain.
     */
    public static void makeReadable(File file) {
        try {
            Os.chmod(file.getAbsolutePath(), 0644);
        } catch (ErrnoException e) {
            Log.e(TAG, "Failed to chmod " + file, e);
        }
    }

    /**
     * Deletes {@code file} if it exists, logging instead of throwing on failure.
     *
     * @return true if the file is gone once this returns
     */
    public static boolean deleteQuietly(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        if (file.delete()) {
            Log.i(TAG, "Deleted " + file);
            return true;
        }
        Log.w(TAG, "Failed to delete " + file);
        return false;
    }
}
