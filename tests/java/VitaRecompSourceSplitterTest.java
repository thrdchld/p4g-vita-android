package io.github.p4grecomp;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class VitaRecompSourceSplitterTest {
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("vita-split-test").toFile();
        try {
            String source = "#include <stdint.h>\n" +
                "void vita_func_81000000(void);\n" +
                "void vita_func_81000001(void);\n" +
                "/* function comment */\n" +
                "void vita_func_81000000(void) {\n" +
                "  const char *brace = \"} {\"; /* } */\n" +
                "  if (1) { (void)brace; }\n" +
                "}\n" +
                "void vita_func_81000001(void) {\n" +
                "  r0 = 2;\n" +
                "}\n" +
                "void vita_hle_example(void) { vita_trap_import(1, 2, 0); }\n" +
                "static const int dispatch_count = 2;\n";
            Files.write(new File(root, "recomp_funcs.c").toPath(),
                    source.getBytes(StandardCharsets.UTF_8));
            int count = VitaRecompSourceSplitter.split(root, 1);
            check(count == 2, "function count");
            File parts = new File(root, "recomp_funcs_parts");
            check(new File(parts, "recomp_funcs_000.c").isFile(), "first part");
            check(new File(parts, "recomp_funcs_001.c").isFile(), "second part");
            String first = new String(Files.readAllBytes(
                    new File(parts, "recomp_funcs_000.c").toPath()), StandardCharsets.UTF_8);
            String second = new String(Files.readAllBytes(
                    new File(parts, "recomp_funcs_001.c").toPath()), StandardCharsets.UTF_8);
            String dispatch = new String(Files.readAllBytes(
                    new File(root, "recomp_funcs_dispatch.c").toPath()), StandardCharsets.UTF_8);
            check(first.contains("void vita_func_81000000(void) {"), "first function missing");
            check(!first.contains("void vita_func_81000001(void) {"), "second function leaked");
            check(second.contains("void vita_func_81000001(void) {"), "second function missing");
            check(dispatch.contains("void vita_hle_example(void)"), "HLE default missing from dispatch");
            check(dispatch.contains("dispatch_count"), "dispatch suffix missing");
            check(!dispatch.contains("void vita_func_81000000(void) {"), "function body leaked to dispatch");
            File manifest = new File(root, "recomp_funcs_parts.manifest");
            check(manifest.isFile(), "split manifest missing");
            String manifestText = new String(Files.readAllBytes(manifest.toPath()),
                    StandardCharsets.UTF_8);
            check(manifestText.contains("functions=2\n"), "manifest function count");
            check(manifestText.contains("parts=2\n"), "manifest part count");
            VitaRecompSourceSplitter.ensureSplit(root, 1);
            check(new File(parts, "recomp_funcs_001.c").isFile(),
                    "valid manifest should preserve existing parts");

            String changed = source.replace("r0 = 2;", "r0 = 200;");
            Files.write(new File(root, "recomp_funcs.c").toPath(),
                    changed.getBytes(StandardCharsets.UTF_8));
            VitaRecompSourceSplitter.ensureSplit(root, 1);
            String rebuiltSecond = new String(Files.readAllBytes(
                    new File(parts, "recomp_funcs_001.c").toPath()), StandardCharsets.UTF_8);
            check(rebuiltSecond.contains("r0 = 200;"),
                    "stale manifest did not trigger a source rebuild");
            manifestText = new String(Files.readAllBytes(manifest.toPath()),
                    StandardCharsets.UTF_8);
            check(manifestText.contains("functions=2\n"), "rebuilt manifest function count");
            System.out.println("PASS: streaming split, lexical braces, manifest validation and stale-source rebuild");
        } finally {
            delete(root);
        }
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void delete(File file) throws Exception {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        Files.deleteIfExists(file.toPath());
    }
}
