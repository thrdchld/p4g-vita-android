package io.github.p4grecomp;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

public final class VitaModuleConfigTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("vita-module-config").toFile();
        File elf = new File(dir, "synthetic.elf");
        try (RandomAccessFile out = new RandomAccessFile(elf, "rw")) {
            out.setLength(0x500);
            out.seek(0);
            out.write(new byte[] {0x7f, 'E', 'L', 'F', 1, 1, 1, 0});
            out.seek(18); write16(out, 40);
            out.seek(24); write32(out, 0x20);
            out.seek(28); write32(out, 52);
            out.seek(32); write32(out, 0x300);
            out.seek(42); write16(out, 32);
            write16(out, 2);
            out.seek(46); write16(out, 40); write16(out, 3); write16(out, 2);
            out.seek(52);
            write32(out, 1); write32(out, 0x100); write32(out, 0x81000000);
            write32(out, 0); write32(out, 0x200); write32(out, 0x200);
            write32(out, 5); write32(out, 4);
            out.seek(84); write32(out, 1); write32(out, 0x400); write32(out, 0x82000000L);
            write32(out, 0x82000000L); write32(out, 0x100); write32(out, 0x100);
            write32(out, 6); write32(out, 1);
            out.seek(0x122); write16(out, 0x0100);
            out.seek(0x124); out.write("SyntheticP4G".getBytes("US-ASCII"));
            out.seek(0x140); write32(out, 0x81000010L);
            out.seek(0x144); write32(out, 0x100); write32(out, 0x120);
            write32(out, 0x120); write32(out, 0x154); write32(out, 0x12345678L);
            out.seek(0x164); write32(out, 0x80);
            out.seek(0x200); write16(out, 0x20); out.seek(0x206); write16(out, 1);
            out.seek(0x20C); write32(out, 0xAABBCCDDL); write32(out, 0x82000010L);
            out.seek(0x214); write32(out, 0x82000020L); out.seek(0x21C); write32(out, 0x82000024L);
            out.seek(0x220); write16(out, 0x34); out.seek(0x226); write16(out, 1);
            out.seek(0x230); write32(out, 0xAABBCCDDL); write32(out, 0x82000010L);
            out.seek(0x23C); write32(out, 0x82000020L); write32(out, 0x82000024L);
            out.seek(0x410); out.write("SceTest\\0".getBytes("US-ASCII"));
            out.seek(0x420); write32(out, 0x11223344L); out.seek(0x424); write32(out, 0x810000A1L);
            out.seek(0x1A0); write32(out, 0x810000C0L); write32(out, 0x810000D1L);
            out.seek(0x300); out.write(new byte[40]);
            out.seek(0x328); write32(out, 11); write32(out, 14); write32(out, 2);
            write32(out, 0x810000A0L); write32(out, 0x1A0); write32(out, 8);
            write32(out, 0); write32(out, 0); write32(out, 4); write32(out, 4);
            out.seek(0x350); write32(out, 1); write32(out, 3); write32(out, 0);
            write32(out, 0); write32(out, 0x380); write32(out, 23);
            write32(out, 0); write32(out, 0); write32(out, 1); write32(out, 0);
            out.seek(0x380); out.write(new byte[]{0,'.','s','h','s','t','r','t','a','b',0,
                '.','i','n','i','t','_','a','r','r','a','y',0});
        }
        VitaModuleConfig.Info info = VitaModuleConfig.read(elf);
        if (info.startAddress != 0x81000080L || !"SyntheticP4G".equals(info.name) ||
                info.initArrayAddress != 0x810000A0L || info.initArrayCount != 2 ||
                info.moduleNid != 0x12345678L || info.gpValue != 0x81000010L ||
                info.importTop != 0x120L || info.importEnd != 0x154L)
            throw new AssertionError("Wrong parsed module metadata: " +
                    Long.toHexString(info.startAddress) + " / " + info.name);
        VitaModuleConfig.write(elf, dir);
        String header = new String(Files.readAllBytes(new File(dir, "vita_module_config.h").toPath()), "UTF-8");
        if (!header.contains("0x81000080u") || !header.contains("SyntheticP4G") ||
                !header.contains("VITA_INIT_ARRAY_ADDR 0x810000A0u") ||
                !header.contains("VITA_INIT_ARRAY_COUNT 2u"))
            throw new AssertionError("Generated module header is incomplete: " + header);
        String metadata = new String(Files.readAllBytes(
                new File(dir, "vita_module_metadata.tsv").toPath()), "UTF-8");
        if (!metadata.contains("0x12345678") || !metadata.contains("0x81000010") ||
                !metadata.contains("import_top") || !metadata.contains("export_end"))
            throw new AssertionError("Module import/export metadata was not exported: " + metadata);
        String imports = new String(Files.readAllBytes(new File(dir, "vita_imports.tsv").toPath()), "UTF-8");
        String exports = new String(Files.readAllBytes(new File(dir, "vita_exports.tsv").toPath()), "UTF-8");
        if (!imports.contains("SceTest") || !imports.contains("0x11223344") || !imports.contains("0x810000A0") || !exports.contains("0x11223344"))
            throw new AssertionError("Vita symbol tables were not exported across PT_LOAD segments: " + imports + " / " + exports);
        System.out.println("PASS: Vita module metadata and symbol pointers across PT_LOAD segments are exported.");
    }

    private static void write16(RandomAccessFile out, int value) throws Exception {
        out.write(value & 0xff); out.write((value >>> 8) & 0xff);
    }
    private static void write32(RandomAccessFile out, long value) throws Exception {
        write16(out, (int)value); write16(out, (int)(value >>> 16));
    }
}
