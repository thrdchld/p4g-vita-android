package io.github.p4grecomp;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Installs the pinned VitaSDK 3.60 NID YAML set from the APK asset, once. */
final class VitaNidDatabase {
    private static final int MAX_FILES = 256;
    private static final long MAX_BYTES = 4L * 1024 * 1024;
    private VitaNidDatabase() {}

    static File ensure(Context context) {
        File target = new File(context.getFilesDir(), "vita-nids-360");
        if (new File(target, ".complete").isFile()) return target;
        File staging = new File(context.getFilesDir(), ".vita-nids-360-staging");
        deleteTree(staging);
        if (!staging.mkdirs()) return null;
        int count = 0;
        long total = 0;
        try (InputStream raw = context.getAssets().open("vita-nids-360.zip");
             ZipInputStream zip = new ZipInputStream(raw)) {
            byte[] buffer = new byte[16 * 1024];
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; zip.closeEntry()) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (!name.matches("[A-Za-z0-9_.-]+\\.yml")) continue;
                if (++count > MAX_FILES) throw new IOException("Too many Vita NID files.");
                long fileBytes = 0;
                try (OutputStream out = new FileOutputStream(new File(staging, name))) {
                    for (int n; (n = zip.read(buffer)) != -1;) {
                        fileBytes += n; total += n;
                        if (fileBytes > 256 * 1024 || total > MAX_BYTES)
                            throw new IOException("Vita NID database exceeds size limits.");
                        out.write(buffer, 0, n);
                    }
                }
            }
            if (count < 100) throw new IOException("Vita NID database is incomplete: " + count + " files.");
            try (OutputStream out = new FileOutputStream(new File(staging, ".complete"))) {
                out.write(("files=" + count + "\nbytes=" + total + "\n").getBytes(StandardCharsets.UTF_8));
            }
            deleteTree(target);
            if (!staging.renameTo(target)) throw new IOException("Could not publish Vita NID database.");
            return target;
        } catch (Exception e) {
            deleteTree(staging);
            VitaGameInstaller.log(context, "WARN", "VITA_NID_DB_UNAVAILABLE " + e);
            return null;
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
