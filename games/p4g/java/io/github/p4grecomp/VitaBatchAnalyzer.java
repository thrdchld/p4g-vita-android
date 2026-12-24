package io.github.p4grecomp;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Sequential, app-local analysis of the main executable and every inventoried Vita module. */
final class VitaBatchAnalyzer {
    interface CommandRunner { int run(File log, String... args) throws Exception; }
    interface Progress { void onProgress(int percent, String stage, String detail); }

    static final class Result {
        int total, analyzed, skipped, failed, mainFunctions, mainTrapped;
        long generatedBytes;
        String mainStatus = "NOT_RUN";
        final List<String> rows = new ArrayList<>();
        String summary() {
            return "Modul ditemukan: " + total +
                "\nBerhasil dianalisis: " + analyzed +
                "\nDilewati: " + skipped +
                "\nGagal: " + failed +
                "\nStatus executable utama: " + mainStatus +
                "\nFungsi executable utama: " + mainFunctions +
                "\nInstruksi trap executable utama: " + mainTrapped +
                "\nTotal source C: " + generatedBytes + " bytes";
        }
        String manifest() {
            StringBuilder b = new StringBuilder("status\tinput\telf\tsource_bytes\tfunctions\ttrapped\timports\n");
            for (String row : rows) b.append(row).append('\n');
            return b.toString();
        }
    }

    private static final class Candidate {
        final File file;
        final boolean main;
        Candidate(File file, boolean main) { this.file=file; this.main=main; }
    }

    static Result run(File gameRoot, File outputRoot, File masterLog,
                      VitaGameInstaller.Result inventory, File mainExecutable, File nidDbDir,
                      CommandRunner runner, Progress progress) throws Exception {
        Result result = new Result();
        String rootPath = gameRoot.getCanonicalPath() + File.separator;
        List<Candidate> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        addCandidate(candidates, seen, mainExecutable, true, rootPath);
        if (inventory != null) {
            for (String relative : inventory.modules) {
                if (relative == null || relative.trim().isEmpty()) continue;
                String lower = relative.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".suprx") && !lower.endsWith(".elf")) continue;
                File file = new File(gameRoot, relative);
                addCandidate(candidates, seen, file, false, rootPath);
            }
        }
        if (candidates.isEmpty()) throw new IOException("Tidak ada executable atau modul ARM yang dapat dianalisis.");
        result.total = candidates.size();
        File modulesDir = new File(outputRoot, "modules");
        if (!modulesDir.isDirectory() && !modulesDir.mkdirs()) throw new IOException("Tidak bisa membuat folder output modul.");

        for (int i=0; i<candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            checkInterrupted();
            int base = (i * 90) / candidates.size();
            String label = candidate.main ? "Executable utama" : "Modul " + (i + 1) + "/" + candidates.size();
            File moduleOut;
            File moduleLog;
            if (candidate.main) {
                moduleOut = outputRoot;
                moduleLog = masterLog;
            } else {
                String safe = String.format(Locale.ROOT, "%03d-%s", i,
                    safeName(candidate.file.getName()));
                moduleOut = new File(modulesDir, safe);
                if (!moduleOut.isDirectory() && !moduleOut.mkdirs())
                    throw new IOException("Tidak bisa membuat output untuk " + candidate.file.getName());
                moduleLog = new File(moduleOut, "module.log");
                write(moduleLog, "Vita module analysis\nInput: " + candidate.file.getAbsolutePath() + "\n");
            }

            progress(progress, base, label, "Membaca format dan struktur modul: " + candidate.file.getName());
            String status = "FAILED";
            File elf = candidate.file;
            String detail = "";
            int functions = 0, trapped = 0, imports = 0;
            long sourceBytes = 0;
            try {
                int rc = runner.run(moduleLog, "info", candidate.file.getAbsolutePath());
                if (rc != 0) throw new IOException("info exit=" + rc);
                String info = read(moduleLog);
                if (isEncrypted(info)) {
                    status = "SKIPPED_ENCRYPTED_SELF";
                    detail = "SELF memiliki segmen terenkripsi; tidak diekstrak.";
                } else if (info.toUpperCase(Locale.ROOT).contains("SELF (SCE")) {
                    elf = new File(moduleOut, candidate.main ? "eboot.elf" : "module.elf");
                    progress(progress, -2, label, "Mengekstrak SELF tanpa enkripsi.");
                    rc = runner.run(moduleLog, "extract", candidate.file.getAbsolutePath(), elf.getAbsolutePath());
                    if (rc != 0 || !elf.isFile() || elf.length() == 0)
                        throw new IOException("SELF extract gagal, exit=" + rc);
                } else if (!info.toUpperCase(Locale.ROOT).contains("ELF")) {
                    status = "SKIPPED_UNSUPPORTED_FORMAT";
                    detail = "Format bukan ELF/SELF yang dikenali.";
                }

                if ("FAILED".equals(status)) {
                    String elfPath = elf.getCanonicalPath();
                    if (elf != candidate.file && !elfPath.startsWith(outputRoot.getCanonicalPath()+File.separator))
                        throw new IOException("Path ELF modul keluar dari folder output.");
                    String[] funcsCommand = nidDbDir != null && nidDbDir.isDirectory()
                        ? new String[] {"funcs", elf.getAbsolutePath(), nidDbDir.getAbsolutePath()}
                        : new String[] {"funcs", elf.getAbsolutePath()};
                    String[][] stages = {
                        {"cover", elf.getAbsolutePath()},
                        funcsCommand,
                        {"discover", elf.getAbsolutePath()}
                    };
                    for (String[] command : stages) {
                        progress(progress, -2, label, "Menjalankan " + command[0] + " pada " + candidate.file.getName());
                        rc = runner.run(moduleLog, command);
                        if (rc != 0) throw new IOException(command[0] + " exit=" + rc);
                    }
                    File generated = new File(moduleOut, "recomp_funcs.c");
                    progress(progress, -2, label, "Menerjemahkan fungsi ke source C.");
                    if (nidDbDir != null && nidDbDir.isDirectory()) {
                        rc = runner.run(moduleLog, "emit", elf.getAbsolutePath(),
                            generated.getAbsolutePath(), "0", nidDbDir.getAbsolutePath());
                    } else {
                        rc = runner.run(moduleLog, "emit", elf.getAbsolutePath(),
                            generated.getAbsolutePath(), "0");
                    }
                    if (rc != 0 || !generated.isFile() || generated.length() == 0)
                        throw new IOException("emit gagal atau source C kosong, exit=" + rc);
                    VitaModuleConfig.write(elf, moduleOut);
                    VitaRecompSourceSplitter.split(moduleOut, 1000);
                    try {
                        VitaModuleSymbols.write(elf, moduleOut);
                    } catch (IOException symbolError) {
                        write(new File(moduleOut, "vita-symbols-error.txt"),
                            symbolError.toString() + "\n");
                        append(moduleLog, "[MODULE_SYMBOL_INVENTORY_UNAVAILABLE] " +
                            symbolError + "\n");
                    }
                    sourceBytes = generated.length();
                    String report = read(moduleLog);
                    functions = metric(report, "functions\\s*:\\s*(\\d+)");
                    trapped = metric(report, "trapped\\s*:?[ \\t]+(\\d+)");
                    imports = metric(report, "firmware libraries needed \\((\\d+) functions");
                    status = "ANALYZED";
                    detail = "source C " + sourceBytes + " bytes";
                    result.analyzed++;
                    result.generatedBytes += sourceBytes;
                    if (candidate.main) {
                        result.mainStatus = status;
                        result.mainFunctions = functions;
                        result.mainTrapped = trapped;
                    }
                } else {
                    result.skipped++;
                    if (candidate.main) result.mainStatus = status;
                }
            } catch (Exception e) {
                status = "FAILED";
                detail = e.toString();
                result.failed++;
                if (candidate.main) result.mainStatus = status;
                append(moduleLog, "\n[MODULE_ANALYSIS_FAILED] " + detail + "\n");
            }

            if (!candidate.main) {
                append(masterLog, "\n========== MODULE " + candidate.file.getName() + " [" + status + "] ==========\n");
                append(masterLog, read(moduleLog));
            }
            result.rows.add(tsv(status) + "\t" + tsv(relative(gameRoot, candidate.file)) +
                "\t" + tsv(candidate.main ? elf.getName() : relativeIfInside(outputRoot, elf)) +
                "\t" + sourceBytes + "\t" + functions + "\t" + trapped + "\t" + imports);
            progress(progress, Math.min(95, base + 90 / candidates.size()),
                label + ": " + status, detail);
            if (candidate.main && !"ANALYZED".equals(status))
                throw new IOException("Executable utama tidak berhasil dianalisis: " + status + " — " + detail);
        }

        write(new File(outputRoot, "modules.tsv"), result.manifest());
        try {
            VitaModuleSymbols.buildPlan(outputRoot);
        } catch (IOException symbolError) {
            append(masterLog, "\n[MODULE_LINK_PLAN_UNAVAILABLE] " + symbolError + "\n");
        }
        write(new File(outputRoot, "analysis-summary.txt"), result.summary() + "\n");
        progress(progress, 100, "Analisis seluruh modul selesai", result.summary());
        return result;
    }

    private static void addCandidate(List<Candidate> list, Set<String> seen, File file,
                                     boolean main, String rootPath) throws IOException {
        if (file == null || !file.isFile()) return;
        String canonical = file.getCanonicalPath();
        if (!canonical.startsWith(rootPath)) throw new IOException("Kandidat modul berada di luar folder VPK.");
        if (seen.add(canonical)) list.add(new Candidate(file, main));
    }
    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Analisis dihentikan.");
    }
    private static boolean isEncrypted(String info) {
        String lower = info.toLowerCase(Locale.ROOT);
        return lower.contains("encrypted segment") && !lower.contains("no encrypted segment");
    }
    private static int metric(String text, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(text);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group(1)); } catch (Exception e) { return 0; }
    }
    private static String safeName(String name) {
        String s = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.length() > 64 ? s.substring(s.length()-64) : s;
    }
    private static String relative(File root, File file) throws IOException {
        return root.toPath().relativize(file.getCanonicalFile().toPath()).toString().replace(File.separatorChar, '/');
    }
    private static String relativeIfInside(File root, File file) {
        try { return relative(root, file); } catch (Exception e) { return file.getName(); }
    }
    private static String tsv(String s) { return s == null ? "" : s.replace("\\", "/").replace("\t", " ").replace("\r", " ").replace("\n", " "); }
    private static String read(File file) throws IOException {
        if (!file.isFile()) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] b = new byte[32768]; int n;
            while ((n=in.read(b))!=-1) out.write(b,0,n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
    private static void write(File file, String value) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Tidak bisa membuat folder " + parent);
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8)) { w.write(value); }
    }
    private static void append(File file, String value) throws IOException {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) { w.write(value); }
    }
    private static void progress(Progress p, int pct, String stage, String detail) {
        if (p != null) p.onProgress(pct, stage, detail);
    }
}
