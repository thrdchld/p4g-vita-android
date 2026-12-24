package io.github.p4grecomp;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds a bounded snapshot on demand. The game process does no work for the exporter. */
final class DiagnosticLogs {
    private static final int MAX_LINES = 1500;
    private static final long MAX_RUNTIME_BYTES = 256L * 1024;

    private DiagnosticLogs() {}

    static final class Exported {
        final String name;
        final Uri uri;

        Exported(String name, Uri uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    static Exported export(Context context) throws IOException {
        String name = "P4G-logs-" + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
                .format(new Date()) + ".txt";
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create a file in Downloads.");
        boolean published = false;
        try {
            OutputStream stream = resolver.openOutputStream(uri);
            if (stream == null) throw new IOException("Could not open the log file.");
            try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
                out.write("Persona 4 Golden / Vita recompilation diagnostics\n");
                out.write("Captured: " + new Date() + "\n");
                out.write("Device: " + Build.MANUFACTURER + " " + Build.MODEL
                        + " | Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n");
                if (Build.VERSION.SDK_INT >= 30) Api30.writeExitHistory(context, out);
                out.write("\n--- Recent Android messages ---\n");
                File root = Launcher.dataDir();
                if (!writeLogcat(context, out)) {
                    writeRuntimeTail(out, new File(root, "nx.log"), "Runtime log fallback");
                }
                File previous = new File(root, "nx.log.prev");
                if (previous.isFile()) writeRuntimeTail(out, previous, "Previous runtime session");
                try { writeRuntimeTail(out, VitaGameInstaller.logFile(context), "Vita import diagnostics"); }
                catch (IOException e) { out.write("Vita import log unavailable: " + e + "\n"); }
                try { writeRuntimeTail(out, VitaGameInstaller.latestLog(context), "Vita recompiler output"); }
                catch (IOException e) { out.write("Vita recompiler log unavailable: " + e + "\n"); }
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1)
                throw new IOException("Could not publish the log file.");
            published = true;
            return new Exported(name, uri);
        } finally {
            if (!published) resolver.delete(uri, null, null);
        }
    }

    /** Export generated C/header/manifest files only; original ELF/SELF game binaries are excluded. */
    static Exported exportAnalysis(Context context) throws IOException {
        File sourceRoot = new File(VitaGameInstaller.analysisDir(context), "latest");
        if (!sourceRoot.isDirectory()) throw new IOException("Belum ada hasil analisis untuk diekspor.");
        File moduleHeader = new File(sourceRoot, "vita_module_config.h");
        if (!moduleHeader.isFile()) {
            File analyzedElf = new File(sourceRoot, "eboot.elf");
            if (!analyzedElf.isFile())
                throw new IOException("ELF hasil ekstraksi tidak ditemukan. Source ini belum bisa dipaketkan untuk boot.");
            VitaModuleConfig.write(analyzedElf, sourceRoot);
        }
        List<File> files = new ArrayList<>();
        collectGeneratedSources(sourceRoot, sourceRoot, files);
        if (files.isEmpty()) throw new IOException("Belum ada source C hasil recompilasi.");
        long total = 0;
        for (File file : files) {
            total += file.length();
            if (total > 512L * 1024 * 1024)
                throw new IOException("Ukuran source melebihi batas ekspor 512 MiB.");
        }

        String name = "P4G-Vita-sources-" + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
                .format(new Date()) + ".zip";
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Tidak bisa membuat ZIP di Downloads.");
        boolean published = false;
        try {
            OutputStream raw = resolver.openOutputStream(uri);
            if (raw == null) throw new IOException("Tidak bisa membuka ZIP hasil analisis.");
            try (ZipOutputStream zip = new ZipOutputStream(raw)) {
                byte[] buffer = new byte[64 * 1024];
                zip.putNextEntry(new ZipEntry("README.txt"));
                zip.write(("P4G Vita static recompilation output\n" +
                    "Contains generated C source, import stubs, Vita module_start config header, analysis manifests and a compact imports.tsv inventory.\n" +
                    "Original ELF/SELF/VPK game files and per-module binary inputs are intentionally excluded.\n" +
                    "This is not a playable Android library; compile it with the private Vita host build and retain the matching analyzed eboot.elf on the device. HLE/GXM remain incomplete.\n")
                    .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("imports.tsv"));
                zip.write(VitaImportManifest.build(sourceRoot, files).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                // Include small metadata/log files needed to audit the existing run.
                // Never include eboot.elf, SELF, VPK, or other game binaries.
                addFileEntry(zip, VitaGameInstaller.latestLog(context), "analysis/latest.log", buffer);
                addFileEntry(zip, new File(VitaGameInstaller.gameDir(context), "vita-inventory.txt"),
                        "game/vita-inventory.txt", buffer);
                addFileEntry(zip, VitaGameInstaller.logFile(context), "game/import-diagnostics.log", buffer);
                String rootPath = sourceRoot.getCanonicalPath() + File.separator;
                for (File file : files) {
                    String canonical = file.getCanonicalPath();
                    if (!canonical.startsWith(rootPath)) throw new IOException("File source keluar dari folder analisis.");
                    String entryName = sourceRoot.toPath().relativize(file.toPath()).toString()
                            .replace(File.separatorChar, '/');
                    zip.putNextEntry(new ZipEntry(entryName));
                    try (InputStream in = new FileInputStream(file)) {
                        for (int n; (n = in.read(buffer)) != -1;) zip.write(buffer, 0, n);
                    }
                    zip.closeEntry();
                }
                zip.finish();
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1)
                throw new IOException("Tidak bisa menerbitkan ZIP source.");
            published = true;
            return new Exported(name, uri);
        } finally {
            if (!published) resolver.delete(uri, null, null);
        }
    }

    private static void addFileEntry(ZipOutputStream zip, File file, String entryName,
                                     byte[] buffer) throws IOException {
        if (file == null || !file.isFile()) return;
        if (file.length() > 8L * 1024 * 1024)
            throw new IOException("Metadata/log terlalu besar untuk paket: " + entryName);
        zip.putNextEntry(new ZipEntry(entryName));
        try (InputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buffer)) != -1;) zip.write(buffer, 0, n);
        }
        zip.closeEntry();
    }

    private static void collectGeneratedSources(File root, File dir, List<File> files) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) throw new IOException("Tidak bisa membaca folder hasil analisis: " + dir);
        java.util.Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        String prefix = root.getCanonicalPath() + File.separator;
        for (File child : children) {
            if (!child.getCanonicalPath().startsWith(prefix))
                throw new IOException("File source mengarah ke luar folder analisis.");
            if (child.isDirectory()) {
                collectGeneratedSources(root, child, files);
            } else if (child.isFile()) {
                String lower = child.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".c") || lower.endsWith(".h") ||
                    lower.endsWith(".tsv") || lower.endsWith(".txt")) files.add(child);
            }
        }
    }

    private static boolean writeLogcat(Context context, BufferedWriter out) throws IOException {
        File snapshot = File.createTempFile("p4g-logcat-", ".txt", context.getCacheDir());
        java.lang.Process logcat = null;
        try {
            try {
                logcat = new ProcessBuilder("/system/bin/logcat", "-b", "main", "-b", "crash",
                        "-v", "threadtime", "-t", Integer.toString(MAX_LINES),
                        "--uid=" + Process.myUid(), "p4g:V", "P4G-Launch:V", "P4G-Saves:V", "VitaAndroidHost:V", "VitaRecomp:V", "VitaAndroidHost:V", "VitaRecomp:V",
                        "AndroidRuntime:E", "libc:F", "*:S")
                        .redirectErrorStream(true).redirectOutput(snapshot).start();
            } catch (IOException e) {
                out.write("Could not start Android log snapshot.\n");
                return false;
            }
            if (!logcat.waitFor(5, TimeUnit.SECONDS)) {
                out.write("Android log snapshot timed out.\n");
                return false;
            }
            if (logcat.exitValue() != 0) {
                out.write("Android log snapshot unavailable (exit " + logcat.exitValue() + ").\n");
                return false;
            }
            boolean capturedLines = false;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    new FileInputStream(snapshot), StandardCharsets.UTF_8))) {
                for (int i = 0; i < MAX_LINES; ++i) {
                    String line = in.readLine();
                    if (line == null) break;
                    capturedLines = true;
                    out.write(line);
                    out.newLine();
                }
            }
            // logcat's threadtime format does not guarantee a package-name
            // token in each line. The UID and tag filters above already scope
            // the snapshot to this app; do not discard valid Vita/native logs
            // by looking for a literal " p4g " substring.
            return capturedLines;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Log export interrupted.", e);
        } finally {
            if (logcat != null && logcat.isAlive()) logcat.destroyForcibly();
            snapshot.delete();
        }
    }

    private static void writeRuntimeTail(BufferedWriter out, File log, String heading) throws IOException {
        out.write("\n--- " + heading + " (" + log.getName() + ") ---\n");
        byte[] tail;
        boolean truncated;
        try (RandomAccessFile in = new RandomAccessFile(log, "r")) {
            long end = in.length();
            long start = Math.max(0, end - MAX_RUNTIME_BYTES);
            in.seek(start);
            truncated = start != 0;
            if (truncated) {
                // Skip the partial first line of a tail snapshot.
                while (in.getFilePointer() < end && in.read() != '\n') { }
            }
            tail = new byte[(int) (end - in.getFilePointer())];
            in.readFully(tail);
        } catch (IOException e) {
            out.write("No runtime log could be read.\n");
            return;
        }
        if (truncated) out.write("[Showing the last 256 KiB]\n");
        out.write(new String(tail, StandardCharsets.UTF_8));
        out.newLine();
    }

    private static final class Api30 {
        static void writeExitHistory(Context context, BufferedWriter out) throws IOException {
            out.write("\n--- Recent process exits ---\n");
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            if (manager == null) return;
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 8)) {
                out.write(new Date(exit.getTimestamp()) + " | " + exit.getProcessName()
                        + " | reason=" + exit.getReason() + " status=" + exit.getStatus()
                        + " | " + exit.getDescription() + "\n");
            }
        }
    }
}
