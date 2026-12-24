package io.github.p4grecomp;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;

/** Reads the Vita .sce_module_info entry point and writes the CMake host config. */
final class VitaModuleConfig {
    private static final long PT_LOAD = 1;
    private static final long PF_X = 1;

    private VitaModuleConfig() {}

    static final class Info {
        final long startAddress;
        final String name;
        final long initArrayAddress;
        final int initArrayCount;
        final long moduleNid, gpValue, moduleStop;
        final long exportTop, exportEnd, importTop, importEnd;
        Info(long startAddress, String name, long initArrayAddress, int initArrayCount,
             long moduleNid, long gpValue, long moduleStop,
             long exportTop, long exportEnd, long importTop, long importEnd) {
            this.startAddress = startAddress;
            this.name = name;
            this.initArrayAddress = initArrayAddress;
            this.initArrayCount = initArrayCount;
            this.moduleNid = moduleNid;
            this.gpValue = gpValue;
            this.moduleStop = moduleStop;
            this.exportTop = exportTop;
            this.exportEnd = exportEnd;
            this.importTop = importTop;
            this.importEnd = importEnd;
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
            List<long[]> loadRanges = new ArrayList<>();
            for (int i = 0; i < phnum; i++) {
                long p = phoff + (long) i * phentsize;
                if (readU32(in, p) != PT_LOAD) continue;
                long offset = readU32(in, p + 4);
                long vaddr = readU32(in, p + 8);
                long filesz = readU32(in, p + 16);
                long memsz = readU32(in, p + 20);
                long flags = readU32(in, p + 24);
                if (offset + filesz > in.length() || filesz > memsz ||
                        vaddr + memsz > 0x100000000L)
                    throw new IOException("PT_LOAD memiliki batas yang tidak valid.");
                loadRanges.add(new long[] {vaddr, memsz});
                if ((flags & PF_X) == 0 || execOffset >= 0) continue;
                execOffset = offset;
                execVaddr = vaddr;
                execFilesz = filesz;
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

            long gpValue = readU32(in, moduleInfo + 0x20);
            long exportTop = readU32(in, moduleInfo + 0x24);
            long exportEnd = readU32(in, moduleInfo + 0x28);
            long importTop = readU32(in, moduleInfo + 0x2C);
            long importEnd = readU32(in, moduleInfo + 0x30);
            long moduleNid = readU32(in, moduleInfo + 0x34);
            long moduleStart = readU32(in, moduleInfo + 0x44);
            long moduleStop = readU32(in, moduleInfo + 0x48);
            if (exportTop > exportEnd || importTop > importEnd ||
                    exportEnd > execFilesz || importEnd > execFilesz)
                throw new IOException("Rentang tabel export/import berada di luar executable segment.");
            if (moduleStart == 0 || (moduleStart & 0x3FFFFFFEL) >= execFilesz)
                throw new IOException("module_start nol atau di luar executable segment.");
            long address = (execVaddr + moduleStart) & 0xFFFFFFFFL;
            if (address < execVaddr || address > 0xFFFFFFFFL)
                throw new IOException("Alamat module_start overflow.");
            long[] initArray = findInitArray(in, loadRanges);
            return new Info(address, name, initArray[0], (int)initArray[1],
                    moduleNid, gpValue, moduleStop,
                    exportTop, exportEnd, importTop, importEnd);
        }
    }

    static void write(File elf, File outputDir) throws IOException {
        Info info = read(elf);
        if (!outputDir.isDirectory() && !outputDir.mkdirs())
            throw new IOException("Tidak bisa membuat folder konfigurasi modul.");
        File header = new File(outputDir, "vita_module_config.h");
        String content = "#pragma once\n" +
                String.format(Locale.ROOT, "#define VITA_MODULE_START_ADDR 0x%08Xu\n", info.startAddress) +
                String.format(Locale.ROOT, "#define VITA_MODULE_GP_VALUE 0x%08Xu\n", info.gpValue) +
                "#define VITA_MODULE_NAME \"" + info.name + "\"\n" +
                String.format(Locale.ROOT, "#define VITA_INIT_ARRAY_ADDR 0x%08Xu\n", info.initArrayAddress) +
                String.format(Locale.ROOT, "#define VITA_INIT_ARRAY_COUNT %du\n", info.initArrayCount);
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(header, false), StandardCharsets.UTF_8)) {
            out.write(content);
        }
        File metadata = new File(outputDir, "vita_module_metadata.tsv");
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(metadata, false), StandardCharsets.UTF_8)) {
            out.write("module_name\tmodule_nid\tgp_value\tmodule_start\tmodule_stop\texport_top\texport_end\timport_top\timport_end\tinit_array_address\tinit_array_count\n");
            out.write(info.name + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.moduleNid) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.gpValue) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.startAddress) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.moduleStop) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.exportTop) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.exportEnd) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.importTop) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.importEnd) + "\t" +
                    String.format(Locale.ROOT, "0x%08X", info.initArrayAddress) + "\t" +
                    info.initArrayCount + "\n");
        }
    }


    private static long[] findInitArray(RandomAccessFile in, List<long[]> loadRanges)
            throws IOException {
        long fileLength = in.length();
        if (fileLength < 52) return new long[] {0, 0};
        long shoff = readU32(in, 32);
        int shentsize = readU16(in, 46);
        int shnum = readU16(in, 48);
        int shstrndx = readU16(in, 50);
        if (shoff == 0 || shnum == 0 || shentsize < 40 || shstrndx >= shnum ||
                shoff + (long) shentsize * shnum > fileLength)
            return new long[] {0, 0};

        long stringHeader = shoff + (long) shstrndx * shentsize;
        long stringOffset = readU32(in, stringHeader + 16);
        long stringSize = readU32(in, stringHeader + 20);
        if (stringOffset + stringSize > fileLength) return new long[] {0, 0};

        for (int i = 0; i < shnum; i++) {
            long section = shoff + (long) i * shentsize;
            long nameOffset = readU32(in, section);
            long type = readU32(in, section + 4);
            long address = readU32(in, section + 12);
            long offset = readU32(in, section + 16);
            long size = readU32(in, section + 20);
            long entrySize = readU32(in, section + 36);
            String name = readSectionName(in, stringOffset, stringSize, nameOffset);
            if (!".init_array".equals(name) && type != 14) continue;
            if (size == 0 || size % 4 != 0 || (entrySize != 0 && entrySize != 4) ||
                    offset + size > fileLength || address + size > 0x100000000L)
                return new long[] {0, 0};
            boolean mapped = false;
            for (long[] range : loadRanges) {
                if (address >= range[0] && address + size <= range[0] + range[1]) {
                    mapped = true;
                    break;
                }
            }
            if (!mapped) return new long[] {0, 0};
            long count = size / 4;
            if (count > 10000) return new long[] {0, 0};
            return new long[] {address, count};
        }
        return new long[] {0, 0};
    }

    private static String readSectionName(RandomAccessFile in, long tableOffset,
                                          long tableSize, long nameOffset) throws IOException {
        if (nameOffset < 0 || nameOffset >= tableSize) return "";
        int max = (int)Math.min(128, tableSize - nameOffset);
        byte[] bytes = new byte[max];
        in.seek(tableOffset + nameOffset);
        in.readFully(bytes);
        int n = bytes.length;
        int length = 0;
        while (length < n && bytes[length] != 0) length++;
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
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
