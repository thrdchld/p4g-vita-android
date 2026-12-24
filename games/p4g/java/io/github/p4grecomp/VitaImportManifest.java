package io.github.p4grecomp;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds a compact firmware-import inventory from armrecomp's existing stub files. */
final class VitaImportManifest {
    private static final Pattern DESCRIPTION = Pattern.compile(
            "\\*\\s+([^:\\s]+)::([^\\s]+)\\s+--\\s+stub\\s+0x([0-9A-Fa-f]+)\\s+in module '([^']+)'\\.");
    private static final Pattern NID = Pattern.compile(
            "vita_trap_import\\(\\s*0x[0-9A-Fa-f]+u?\\s*,\\s*0x([0-9A-Fa-f]+)u?");

    private VitaImportManifest() {}

    static String build(File sourceRoot, List<File> generatedFiles) throws IOException {
        StringBuilder out = new StringBuilder(
                "module_path\tmodule_name\tlibrary\tfunction\tsymbol\tstub_address\tnid\n");
        for (File file : generatedFiles) {
            if (!"recomp_funcs_imports".equals(file.getParentFile().getName())
                    || !file.getName().endsWith(".c")) continue;
            byte[] bytes = Files.readAllBytes(file.toPath());
            if (bytes.length > 64 * 1024) throw new IOException("Import stub unexpectedly exceeds 64 KiB: " + file);
            String source = new String(bytes, StandardCharsets.UTF_8);
            Matcher description = DESCRIPTION.matcher(source);
            String library = "?", function = "?", moduleName = "?", stubAddress = "?";
            if (description.find()) {
                library = description.group(1);
                function = description.group(2);
                stubAddress = "0x" + description.group(3).toUpperCase();
                moduleName = description.group(4);
            }
            Matcher nid = NID.matcher(source);
            String nidValue = nid.find() ? "0x" + nid.group(1).toUpperCase() : "?";
            File moduleDir = file.getParentFile().getParentFile();
            String modulePath = sourceRoot.toPath().relativize(moduleDir.toPath())
                    .toString().replace(File.separatorChar, '/');
            if (modulePath.isEmpty()) modulePath = ".";
            String symbol = file.getName().substring(0, file.getName().length() - 2);
            out.append(tsv(modulePath)).append('\t')
                    .append(tsv(moduleName)).append('\t')
                    .append(tsv(library)).append('\t')
                    .append(tsv(function)).append('\t')
                    .append(tsv(symbol)).append('\t')
                    .append(stubAddress).append('\t')
                    .append(nidValue).append('\n');
        }
        return out.toString();
    }

    private static String tsv(String value) {
        return value.replace('\\', '/').replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }
}
