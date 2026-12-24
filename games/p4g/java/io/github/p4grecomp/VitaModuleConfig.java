package io.github.p4grecomp;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Reads the Vita .sce_module_info entry point and writes the CMake host config. */
final class VitaModuleConfig {
    private static final long PT_LOAD = 1;
    private static final long PF_X = 1;

    private VitaModuleConfig() {}

    static final class Info {
        final long startAddress;
        final String name;
        Info(long startAddress, String name) {
            this.startAddress = startAddress;
            this.name = name;
        }
    }

    static Info read(File elf) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(elf, "r")) {
            if (in.length() < 52 || readU32(in, 0) != 0x464C457FL)
                throw new IOException("Bukan file ELF.");
            if (readU8(in, 4) != 1 || readU8(in, 5) != 1 || readU8(in, 6) != 1)
                throw new IOException("ELF harus 32-bit little-endian.");
            if (readU16(in, 18) != 40)
                throw new IOException("ELF bukan ARM32 (EM_ARM).");

            long entry = readU32(in, 24);
            long phoff = readU32(in, 28);
            int phentsize = readU16(in, 42);
            int phnum = readU16(in, 44);
            if (phentsize < 32 || phnum == 0 ||
                    phoff + (long) phentsize * phnum > in.length())
                throw new IOException("Tabel program header ELF tidak valid.");

            long execOffset = -1, execVaddr = 0, execFilesz = 0;
            for (int i = 0; i < phnum; i++) {
                long p = phoff + (long) i * phentsize;
                if (readU32(in, p) != PT_LOAD) continue;
                long offset = readU32(in, p + 4);
                long vaddr = readU32(in, p + 8);
                long filesz = readU32(in, p + 16);
                long memsz = readU32(in, p + 20);
                long flags = readU32(in, p + 24);
                if ((flags & PF_X) == 0) continue;
                if (offset + filesz > in.length() || filesz > memsz)
                    throw new IOException("Executable PT_LOAD memiliki batas yang tidak valid.");
                execOffset = offset;
                execVaddr = vaddr;
                execFilesz = filesz;
                break;
            }
            if (execOffset < 0) throw new IOException("ELF tidak memiliki executable PT_LOAD.");

            long segmentIndex = entry >>> 30;
            long moduleInfoOffset = entry & 0x3FFFFFFFL;
            if (segmentIndex != 0)
                throw new IOException("module info belum didukung di segment selain indeks 0.");
            if (moduleInfoOffset + 0x5C > execFilesz)
                throw new IOException(".sce_module_info berada di luar executable segment.");

            long moduleInfo = execOffset + moduleInfoOffset;
            int version = readU16(in, moduleInfo + 2);
            if ((version >>> 8) != 1)
                throw new IOException("Versi .sce_module_info tidak didukung: 0x" +
                        Integer.toHexString(version));
            byte[] nameBytes = new byte[27];
            in.seek(moduleInfo + 4);
            in.readFully(nameBytes);
            int length = 0;
            while (length < nameBytes.length && nameBytes[length] != 0) length++;
            String name = new String(nameBytes, 0, length, StandardCharsets.US_ASCII)
                    .replaceAll("[^A-Za-z0-9_.-]", "_");
            if (name.isEmpty()) name = "unnamed";

            long moduleStart = readU32(in, moduleInfo + 0x44);
            if (moduleStart == 0 || (moduleStart & 0x3FFFFFFEL) >= execFilesz)
                throw new IOException("module_start nol atau di luar executable segment.");
            long address = (execVaddr + moduleStart) & 0xFFFFFFFFL;
            if (address < execVaddr || address > 0xFFFFFFFFL)
                throw new IOException("Alamat module_start overflow.");
            return new Info(address, name);
        }
    }

    static void write(File elf, File outputDir) throws IOException {
        Info info = read(elf);
        if (!outputDir.isDirectory() && !outputDir.mkdirs())
            throw new IOException("Tidak bisa membuat folder konfigurasi modul.");
        File header = new File(outputDir, "vita_module_config.h");
        String content = "#pragma once\n" +
                String.format(Locale.ROOT, "#define VITA_MODULE_START_ADDR 0x%08Xu\n", info.startAddress) +
                "#define VITA_MODULE_NAME \"" + info.name + "\"\n";
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(header, false), StandardCharsets.UTF_8)) {
            out.write(content);
        }
    }

    private static int readU8(RandomAccessFile in, long offset) throws IOException {
        in.seek(offset);
        return in.readUnsignedByte();
    }
    private static int readU16(RandomAccessFile in, long offset) throws IOException {
        return readU8(in, offset) | (readU8(in, offset + 1) << 8);
    }
    private static long readU32(RandomAccessFile in, long offset) throws IOException {
        return (long) readU8(in, offset) |
                ((long) readU8(in, offset + 1) << 8) |
                ((long) readU8(in, offset + 2) << 16) |
                ((long) readU8(in, offset + 3) << 24);
    }
}
