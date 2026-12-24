package io.github.p4grecomp;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

public final class VitaModuleSymbolsTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("vita-module-symbols").toFile();
        File elf = new File(dir, "synthetic.elf");
        try (RandomAccessFile out = new RandomAccessFile(elf, "rw")) {
            out.setLength(0x600);
            out.seek(0);
            out.write(new byte[] {0x7f, 'E', 'L', 'F', 1, 1, 1, 0});
            out.seek(18); w16(out, 40);
            out.seek(24); w32(out, 0x20);
            out.seek(28); w32(out, 52);
            out.seek(42); w16(out, 32); w16(out, 2);
            out.seek(52);
            // Executable segment contains module info and table records.
            w32(out, 1); w32(out, 0x100); w32(out, 0x81000000L);
            w32(out, 0x81000000L); w32(out, 0x400); w32(out, 0x400); w32(out, 5); w32(out, 1);
            // Writable segment contains library name and NID/address arrays.
            out.seek(84);
            w32(out, 1); w32(out, 0x500); w32(out, 0x82000000L);
            w32(out, 0x82000000L); w32(out, 0x100); w32(out, 0x100); w32(out, 6); w32(out, 1);
            out.seek(0x122); w16(out, 0x0101);
            out.seek(0x124); out.write("SyntheticModule".getBytes("US-ASCII"));
            out.seek(0x144); w32(out, 0x200); w32(out, 0x220);
            w32(out, 0x100); w32(out, 0x134); w32(out, 0x12345678L);
            // module_start points to executable code at segment offset 0x80.
            out.seek(0x164); w32(out, 0x80);
            // 0x34 import entry at executable segment offset 0x100.
            out.seek(0x200); w16(out, 0x34); out.seek(0x206); w16(out, 1);
            out.seek(0x210); w32(out, 0xAABBCCDDL); w32(out, 0x82000010L);
            out.seek(0x21C); w32(out, 0x82000020L); w32(out, 0x82000024L);
            // 0x20 export entry at executable segment offset 0x200.
            out.seek(0x300); w16(out, 0x20); out.seek(0x306); w16(out, 1);
            out.seek(0x30C); w32(out, 0xAABBCCDDL); w32(out, 0x82000010L);
            out.seek(0x314); w32(out, 0x82000020L); out.seek(0x31C); w32(out, 0x82000024L);
            out.seek(0x510); out.write("SceTest\0".getBytes("US-ASCII"));
            out.seek(0x520); w32(out, 0x11223344L);
            out.seek(0x524); w32(out, 0x810000A1L);
        }
        VitaModuleSymbols.write(elf, dir);
        String imports = new String(Files.readAllBytes(new File(dir, "vita_imports.tsv").toPath()), "UTF-8");
        String exports = new String(Files.readAllBytes(new File(dir, "vita_exports.tsv").toPath()), "UTF-8");
        if (!imports.contains("SyntheticModule") || !imports.contains("SceTest") ||
                !imports.contains("0x11223344") || !imports.contains("0x810000A0"))
            throw new AssertionError("Import table was not decoded across PT_LOAD segments: " + imports);
        if (!exports.contains("SceTest") || !exports.contains("0x11223344") ||
                !exports.contains("0x810000A0"))
            throw new AssertionError("Export table was not decoded: " + exports);
        VitaModuleSymbols.buildPlan(dir);
        String plan = new String(Files.readAllBytes(new File(dir, "vita_module_link_plan.tsv").toPath()), "UTF-8");
        if (!plan.contains("UNRESOLVED_EXTERNAL"))
            throw new AssertionError("Self-export must not satisfy a module's own import: " + plan);
        File providerDir = new File(dir, "modules/provider");
        File providerExports = new File(providerDir, "vita_exports.tsv");
        providerDir.mkdirs();
        Files.write(providerExports.toPath(), (
            "module\tmodule_nid\tlibrary_nid\tlibrary\tfunction_nid\tfunction_address\n" +
            "Provider\t0x87650001\t0xAABBCCDD\tSceTest\t0x11223344\t0x81000180\n"
        ).getBytes("UTF-8"));
        VitaModuleSymbols.buildPlan(dir);
        plan = new String(Files.readAllBytes(new File(dir, "vita_module_link_plan.tsv").toPath()), "UTF-8");
        if (!plan.contains("RESOLVED_MODULE_EXPORT") || !plan.contains("Provider") ||
                !plan.contains("0x81000180"))
            throw new AssertionError("Cross-module import was not linked by NID: " + plan);
        System.out.println("PASS: Vita symbol tables, self-export exclusion and cross-module NID linking.");
    }

    private static void w16(RandomAccessFile out, int value) throws Exception {
        out.write(value & 255); out.write((value >>> 8) & 255);
    }
    private static void w32(RandomAccessFile out, long value) throws Exception {
        w16(out, (int)value); w16(out, (int)(value >>> 16));
    }
}
