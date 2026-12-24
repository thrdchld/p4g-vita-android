package io.github.p4grecomp;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Installs the compiler and Vita runtime headers needed by the on-device C compiler. */
final class VitaTccAssets {
    private static final String VERSION =
            "tinycc-257aef9acafb23674d92ddef49299d394ce97740-vitarecomp-6ed4a5c59045706292c8ec03dfe5207ecc4033a4-android-ndk-r28c-sysroot-v2";
    private static final long MAX_UNPACKED_BYTES = 64L * 1024L * 1024L;
    private VitaTccAssets() {}

    static File install(Context context) throws IOException {
        File root = new File(VitaGameInstaller.root(context), "tcc-headers");
        File marker = new File(root, ".version");
        File androidStdintHeader = new File(root, "tcc/android-include/stdint.h");
        File vitaHeader = new File(root, "vitarecomp/recomp_rt.h");
        File androidMathHeader = new File(root, "tcc/android-include/math.h");
        File androidStringHeader = new File(root, "tcc/android-include/string.h");
        File tccInclude = new File(root, "tcc/include");
        File tccLibraryHeader = new File(root, "tcc/tcclib.h");
        File androidTargetInclude = new File(root, "tcc/android-target-include");
        if (marker.isFile() && androidStdintHeader.isFile() && vitaHeader.isFile() &&
                androidMathHeader.isFile() && androidStringHeader.isFile() &&
                tccInclude.isDirectory() && tccLibraryHeader.isFile() &&
                androidTargetInclude.isDirectory()) {
            String installed = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
            if (VERSION.equals(installed)) return root;
        }

        delete(root);
        if (!root.mkdirs()) throw new IOException("Tidak bisa membuat folder header TinyCC.");
        long total = 0;
        int entries = 0;
        String canonicalRoot = root.getCanonicalPath() + File.separator;
        try (InputStream raw = context.getAssets().open("p4g-tcc-headers.zip");
             ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw))) {
            ZipEntry entry;
            byte[] buffer = new byte[32768];
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > 4096) throw new IOException("Terlalu banyak file header TinyCC.");
                File target = new File(root, entry.getName());
                String canonical = target.getCanonicalPath();
                if (!canonical.startsWith(canonicalRoot))
                    throw new IOException("Path header TinyCC tidak aman: " + entry.getName());
                if (entry.isDirectory()) {
                    if (!target.isDirectory() && !target.mkdirs())
                        throw new IOException("Tidak bisa membuat folder " + entry.getName());
                } else {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                        throw new IOException("Tidak bisa membuat folder header.");
                    try (BufferedOutputStream out =
                            new BufferedOutputStream(new FileOutputStream(target))) {
                        int n;
                        while ((n = zip.read(buffer)) != -1) {
                            total += n;
                            if (total > MAX_UNPACKED_BYTES)
                                throw new IOException("Ukuran header TinyCC melewati batas aman.");
                            out.write(buffer, 0, n);
                        }
                    }
                }
                zip.closeEntry();
            }
        }
        if (!androidStdintHeader.isFile() || !androidMathHeader.isFile() ||
                !androidStringHeader.isFile() || !vitaHeader.isFile() ||
                !tccInclude.isDirectory() || !tccLibraryHeader.isFile() ||
                !androidTargetInclude.isDirectory())
            throw new IOException("Paket header TinyCC/Vita/Android tidak lengkap.");
        Files.write(marker.toPath(), VERSION.getBytes(StandardCharsets.UTF_8));
        return root;
    }

    private static void delete(File file) throws IOException {
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        if (!file.delete()) throw new IOException("Tidak bisa membersihkan " + file);
    }
}
