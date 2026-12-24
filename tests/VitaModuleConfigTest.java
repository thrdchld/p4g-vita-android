package io.github.p4grecomp;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;

public final class VitaModuleConfigTest {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("vita-module-config").toFile();
        File elf = new File(dir, "synthetic.elf");
        try (RandomAccessFile out = new RandomAccessFile(elf, "rw")) {
            out.setLength(0x300);
            out.seek(0);
            out.write(new byte[] {0x7f, 'E', 'L', 'F', 1, 1, 1, 0});
            out.seek(18); write16(out, 40);
            out.seek(24); write32(out, 0x20);
            out.seek(28); write32(out, 52);
            out.seek(42); write16(out, 32);
            write16(out, 1);
            out.seek(52);
            write32(out, 1); write32(out, 0x100); write32(out, 0x81000000);
            write32(out, 0); write32(out, 0x200); write32(out, 0x200);
            write32(out, 5); write32(out, 4);
            out.seek(0x122); write16(out, 0x0100);
            out.seek(0x124); out.write("SyntheticP4G".getBytes("US-ASCII"));
            out.seek(0x164); write32(out, 0x80);
        }
        VitaModuleConfig.Info info = VitaModuleConfig.read(elf);
        if (info.startAddress != 0x81000080L || !"SyntheticP4G".equals(info.name))
            throw new AssertionError("Wrong parsed module metadata: " +
                    Long.toHexString(info.startAddress) + " / " + info.name);
        VitaModuleConfig.write(elf, dir);
        String header = new String(Files.readAllBytes(new File(dir, "vita_module_config.h").toPath()), "UTF-8");
        if (!header.contains("0x81000080u") || !header.contains("SyntheticP4G"))
            throw new AssertionError("Generated module header is incomplete: " + header);
        System.out.println("PASS: Vita module_start metadata is parsed and exported.");
    }

    private static void write16(RandomAccessFile out, int value) throws Exception {
        out.write(value & 0xff); out.write((value >>> 8) & 0xff);
    }
    private static void write32(RandomAccessFile out, long value) throws Exception {
        write16(out, (int)value); write16(out, (int)(value >>> 16));
    }
}
