package io.github.p4grecomp;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves NID-only import symbols in an existing C export. This intentionally
 * runs only armrecomp funcs: it does not repeat cover, discovery or C emission.
 */
final class VitaImportResolver {
    interface Progress { void update(int percent, String detail); }

    static final class Result {
        int modules, failed, resolvedSymbols, remainingSymbols;
        String summary() {
            return "Modul diperiksa: " + modules +
                "\nGagal: " + failed +
                "\nNama import berhasil dipulihkan: " + resolvedSymbols +
                "\nImport yang tetap numerik: " + remainingSymbols +
                "\nAnalisis fungsi tidak diulang.";
        }
    }

    private static final Pattern FUNC_LINE =
        Pattern.compile("^ {6}(.+?)\\s+0x([0-9A-Fa-f]{8})\\s*$");
    private static final Pattern NID_SYMBOL =
        Pattern.compile("\\bvita_hle_nid_([0-9A-Fa-f]{8})\\b");
    private static final Pattern STUB_FILE =
        Pattern.compile("^vita_hle_nid_([0-9A-Fa-f]{8})\\.c$");

    private VitaImportResolver() {}

    static Result resolve(File gameRoot, File outputRoot, File nidDbDir,
                          VitaBatchAnalyzer.CommandRunner runner, Progress progress)
            throws Exception {
        if (nidDbDir == null || !nidDbDir.isDirectory())
            throw new IOException("Vita NID database tidak tersedia.");
        File manifest = new File(outputRoot, "modules.tsv");
        if (!manifest.isFile()) throw new IOException("modules.tsv tidak ditemukan; belum ada analisis yang bisa dipakai ulang.");

        Result result = new Result();
        File report = new File(outputRoot, "nid-resolution.tsv");
        File log = new File(outputRoot, "nid-resolution.log");
        List<String> reportRows = new ArrayList<>();
        reportRows.add("status\tinput\tresolved_symbols\tremaining_numeric_symbols");
        List<String> lines = readLines(manifest);
        int rowIndex = 0;
        for (int lineIndex = 1; lineIndex < lines.size(); lineIndex++) {
            String[] fields = lines.get(lineIndex).split("\\t", -1);
            int currentIndex = rowIndex++;
            if (fields.length < 3 || !"ANALYZED".equals(fields[0])) continue;
            String input = fields[1];
            String elfRelative = fields[2];
            File moduleOut = currentIndex == 0 ? outputRoot :
                new File(new File(outputRoot, "modules"),
                    String.format(Locale.ROOT, "%03d-%s", currentIndex,
                        safeName(new File(input).getName())));
            File generated = new File(moduleOut, "recomp_funcs.c");
            if (!generated.isFile()) {
                result.failed++;
                reportRows.add("FAILED\t" + tsv(input) + "\t0\t0");
                append(log, "FAILED " + input + ": recomp_funcs.c missing\n");
                continue;
            }

            File elf = new File(outputRoot, elfRelative);
            if (!elf.isFile()) elf = new File(gameRoot, input.replace('/', File.separatorChar));
            if (!elf.isFile()) {
                result.failed++;
                reportRows.add("FAILED\t" + tsv(input) + "\t0\t0");
                append(log, "FAILED " + input + ": source ELF missing; expected " + elfRelative + "\n");
                continue;
            }

            progress(progress, Math.min(90, (lineIndex * 90) / Math.max(1, lines.size() - 1)),
                "Membaca NID " + new File(input).getName());
            File commandLog = File.createTempFile("vita-nid-funcs-", ".log", outputRoot);
            try {
                int rc = runner.run(commandLog, "funcs", elf.getAbsolutePath(), nidDbDir.getAbsolutePath());
                if (rc != 0) throw new IOException("armrecomp funcs exit=" + rc);
                Map<String, String> mapping = parseUniqueNames(read(commandLog));
                RewriteStats stats = rewriteSources(moduleOut, mapping);
                result.modules++;
                result.resolvedSymbols += stats.resolved.size();
                result.remainingSymbols += stats.remaining.size();
                reportRows.add("RESOLVED\t" + tsv(input) + "\t" +
                    stats.resolved.size() + "\t" + stats.remaining.size());
                append(log, "RESOLVED " + input + " | names=" + stats.resolved.size() +
                    " remaining_numeric=" + stats.remaining.size() + "\n");
            } catch (Exception e) {
                result.failed++;
                reportRows.add("FAILED\t" + tsv(input) + "\t0\t0");
                append(log, "FAILED " + input + ": " + e + "\n");
            } finally {
                commandLog.delete();
            }
        }
        writeLines(report, reportRows);
        write(new File(outputRoot, "nid-resolution-summary.txt"), result.summary() + "\n");
        progress(progress, 100, result.summary());
        return result;
    }

    static Map<String, String> parseUniqueNames(String output) {
        Map<String, Set<String>> names = new HashMap<>();
        Set<String> unresolved = new HashSet<>();
        for (String line : output.split("\\r?\\n")) {
            Matcher matcher = FUNC_LINE.matcher(line);
            if (!matcher.matches()) continue;
            String name = matcher.group(1).trim();
            String nid = matcher.group(2).toUpperCase(Locale.ROOT);
            if ("(unresolved)".equals(name)) {
                unresolved.add(nid);
            } else if (name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                names.computeIfAbsent(nid, ignored -> new HashSet<>()).add(name);
            } else {
                unresolved.add(nid);
            }
        }
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : names.entrySet()) {
            if (!unresolved.contains(entry.getKey()) && entry.getValue().size() == 1)
                result.put("vita_hle_nid_" + entry.getKey(),
                    "vita_hle_" + entry.getValue().iterator().next());
        }
        return result;
    }

    private static final class RewriteStats {
        final Set<String> resolved = new HashSet<>();
        final Set<String> remaining = new HashSet<>();
    }

    private static RewriteStats rewriteSources(File moduleOut, Map<String, String> mapping)
            throws IOException {
        RewriteStats stats = new RewriteStats();
        List<File> sources = new ArrayList<>();
        collectC(moduleOut, moduleOut, sources);
        for (File source : sources) {
            File temp = new File(source.getParentFile(), source.getName() + ".nidtmp");
            boolean changed = false;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                        new FileInputStream(source), StandardCharsets.UTF_8));
                 BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(temp), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null;) {
                    Matcher matcher = NID_SYMBOL.matcher(line);
                    StringBuffer replaced = new StringBuffer();
                    while (matcher.find()) {
                        String oldSymbol = matcher.group();
                        String newSymbol = mapping.get(oldSymbol);
                        if (newSymbol == null) {
                            stats.remaining.add(oldSymbol);
                        } else {
                            stats.resolved.add(oldSymbol);
                            changed = true;
                            matcher.appendReplacement(replaced, Matcher.quoteReplacement(newSymbol));
                        }
                    }
                    matcher.appendTail(replaced);
                    out.write(replaced.toString());
                    out.newLine();
                }
            } catch (Exception e) {
                temp.delete();
                if (e instanceof IOException) throw (IOException)e;
                throw new IOException("Could not rewrite " + source, e);
            }
            if (changed) {
                if (!source.delete() || !temp.renameTo(source))
                    throw new IOException("Could not replace generated source " + source.getName());
            } else {
                temp.delete();
            }
        }

        File imports = new File(moduleOut, "recomp_funcs_imports");
        File[] stubs = imports.listFiles();
        if (stubs != null) {
            for (File stub : stubs) {
                Matcher matcher = STUB_FILE.matcher(stub.getName());
                if (!stub.isFile() || !matcher.matches()) continue;
                String oldSymbol = "vita_hle_nid_" + matcher.group(1).toUpperCase(Locale.ROOT);
                String newSymbol = mapping.get(oldSymbol);
                if (newSymbol == null) continue;
                File renamed = new File(imports, newSymbol + ".c");
                if (renamed.exists()) {
                    if (!stub.delete()) throw new IOException("Could not remove duplicate import stub " + stub.getName());
                } else if (!stub.renameTo(renamed)) {
                    throw new IOException("Could not rename import stub " + stub.getName());
                }
            }
        }
        return stats;
    }

    private static void collectC(File root, File dir, List<File> files) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) throw new IOException("Cannot list generated source directory " + dir);
        String prefix = root.getCanonicalPath() + File.separator;
        Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File child : children) {
            if (!child.getCanonicalPath().startsWith(prefix))
                throw new IOException("Generated source escaped module directory.");
            if (child.isDirectory()) collectC(root, child, files);
            else if (child.isFile() && child.getName().endsWith(".c")) files.add(child);
        }
    }

    private static List<String> readLines(File file) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null;) lines.add(line);
        }
        return lines;
    }
    private static String read(File file) throws IOException {
        StringBuilder b = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null;) b.append(line).append('\n');
        }
        return b.toString();
    }
    private static void writeLines(File file, List<String> lines) throws IOException {
        try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8))) {
            for (String line : lines) { out.write(line); out.newLine(); }
        }
    }
    private static void write(File file, String value) throws IOException {
        try (Writer out = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            out.write(value);
        }
    }
    private static void append(File file, String value) throws IOException {
        try (Writer out = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
            out.write(value);
        }
    }
    private static void progress(Progress progress, int percent, String detail) {
        if (progress != null) progress.update(percent, detail);
    }

    private static String safeName(String name) {
        String value = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return value.length() > 64 ? value.substring(value.length() - 64) : value;
    }
    private static String tsv(String value) {
        return value == null ? "" : value.replace("\\", "/").replace("\t", " ").replace("\r", " ").replace("\n", " ");
    }
}
