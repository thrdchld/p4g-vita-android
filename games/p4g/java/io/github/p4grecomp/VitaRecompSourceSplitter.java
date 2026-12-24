package io.github.p4grecomp;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Streams armrecomp output into bounded function translation units.
 * The large original source is never loaded into a Java String.
 */
final class VitaRecompSourceSplitter {
    private static final Pattern FUNCTION =
            Pattern.compile("^void vita_func_[0-9A-Fa-f]{8}\\(void\\)\\s*\\{\\s*$");

    private VitaRecompSourceSplitter() {}


    static void ensureSplit(java.io.File moduleDir, int functionsPerFile) throws IOException {
        Path root = moduleDir.toPath();
        Path source = root.resolve("recomp_funcs.c");
        Path dispatch = root.resolve("recomp_funcs_dispatch.c");
        Path parts = root.resolve("recomp_funcs_parts");
        if (Files.isRegularFile(source) && Files.isRegularFile(dispatch) &&
                Files.isDirectory(parts) && dispatch.toFile().lastModified() >= source.toFile().lastModified()) {
            try (Stream<Path> files = Files.list(parts)) {
                if (files.anyMatch(path -> path.getFileName().toString().endsWith(".c"))) return;
            }
        }
        split(moduleDir, functionsPerFile);
    }

    static int split(java.io.File moduleDir, int functionsPerFile) throws IOException {
        if (functionsPerFile < 1) throw new IOException("functionsPerFile must be positive");
        Path root = moduleDir.toPath();
        Path source = root.resolve("recomp_funcs.c");
        if (!Files.isRegularFile(source)) throw new IOException("Missing " + source);
        Path parts = root.resolve("recomp_funcs_parts");
        Path prefix = root.resolve(".recomp-prefix.tmp");
        Path suffix = root.resolve(".recomp-suffix.tmp");
        deleteTree(parts);
        Files.createDirectories(parts);

        int functions = 0;
        int chunkFunctions = 0;
        int chunkIndex = -1;
        int depth = 0;
        boolean started = false;
        LexState lex = new LexState();
        BufferedWriter prefixOut = Files.newBufferedWriter(prefix, StandardCharsets.UTF_8);
        BufferedWriter suffixOut = null;
        BufferedWriter partOut = null;
        try (BufferedReader in = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
            suffixOut = Files.newBufferedWriter(suffix, StandardCharsets.UTF_8);
            String line;
            while ((line = in.readLine()) != null) {
                if (!started) {
                    if (!FUNCTION.matcher(line).matches()) {
                        prefixOut.write(line);
                        prefixOut.newLine();
                        continue;
                    }
                    started = true;
                    prefixOut.close();
                    prefixOut = null;
                    chunkIndex = 0;
                    partOut = openPart(parts, prefix, chunkIndex);
                    partOut.write(line);
                    partOut.newLine();
                    depth += lex.scan(line);
                    if (depth == 0) {
                        functions++;
                        chunkFunctions++;
                        if (chunkFunctions == functionsPerFile) {
                            partOut.close();
                            partOut = null;
                            chunkFunctions = 0;
                        }
                    }
                    continue;
                }

                if (depth > 0) {
                    partOut.write(line);
                    partOut.newLine();
                    depth += lex.scan(line);
                    if (depth == 0) {
                        functions++;
                        chunkFunctions++;
                        if (chunkFunctions == functionsPerFile) {
                            partOut.close();
                            partOut = null;
                            chunkFunctions = 0;
                        }
                    }
                    continue;
                }

                if (FUNCTION.matcher(line).matches()) {
                    if (partOut == null) {
                        chunkIndex++;
                        partOut = openPart(parts, prefix, chunkIndex);
                    }
                    partOut.write(line);
                    partOut.newLine();
                    depth += lex.scan(line);
                    if (depth == 0) {
                        functions++;
                        chunkFunctions++;
                        if (chunkFunctions == functionsPerFile) {
                            partOut.close();
                            partOut = null;
                            chunkFunctions = 0;
                        }
                    }
                } else {
                    suffixOut.write(line);
                    suffixOut.newLine();
                }
            }
        } finally {
            if (prefixOut != null) prefixOut.close();
            if (suffixOut != null) suffixOut.close();
            if (partOut != null) partOut.close();
        }

        if (functions == 0) {
            deleteTree(parts);
            Files.deleteIfExists(prefix);
            Files.deleteIfExists(suffix);
            throw new IOException("No vita_func_XXXXXXXX definitions found in " + source);
        }

        Path dispatch = root.resolve("recomp_funcs_dispatch.c");
        try (BufferedWriter out = Files.newBufferedWriter(dispatch, StandardCharsets.UTF_8)) {
            copy(prefix, out);
            copy(suffix, out);
        } finally {
            Files.deleteIfExists(prefix);
            Files.deleteIfExists(suffix);
        }
        int count = (functions + functionsPerFile - 1) / functionsPerFile;
        System.out.println("Split " + functions + " Vita functions into " + count +
                " source units; dispatch and import defaults isolated.");
        return functions;
    }

    private static BufferedWriter openPart(Path parts, Path prefix, int index)
            throws IOException {
        Path file = parts.resolve(String.format(java.util.Locale.ROOT,
                "recomp_funcs_%03d.c", index));
        BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        copy(prefix, out);
        return out;
    }

    private static void copy(Path source, BufferedWriter out) throws IOException {
        if (!Files.exists(source)) return;
        try (BufferedReader in = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> walk = Files.walk(path)) {
            Path[] entries = walk.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
            for (Path entry : entries) Files.deleteIfExists(entry);
        }
    }

    private static final class LexState {
        private boolean blockComment;
        private boolean string;
        private boolean character;
        private boolean escaped;

        int scan(String line) {
            int braces = 0;
            boolean lineComment = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                char next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
                if (lineComment) break;
                if (blockComment) {
                    if (c == '*' && next == '/') {
                        blockComment = false;
                        i++;
                    }
                    continue;
                }
                if (string || character) {
                    if (escaped) escaped = false;
                    else if (c == '\\') escaped = true;
                    else if (string && c == '"') string = false;
                    else if (character && c == '\'') character = false;
                    continue;
                }
                if (c == '/' && next == '/') {
                    lineComment = true;
                    break;
                }
                if (c == '/' && next == '*') {
                    blockComment = true;
                    i++;
                } else if (c == '"') string = true;
                else if (c == '\'') character = true;
                else if (c == '{') braces++;
                else if (c == '}') braces--;
            }
            return braces;
        }
    }
}
