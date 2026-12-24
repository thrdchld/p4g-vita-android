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
        final long[][] fileSegments;
        Info(long startAddress, String name, long initArrayAddress, int initArrayCount,
             long moduleNid, long gpValue, long moduleStop,
             long exportTop, long exportEnd, long importTop, long importEnd, long[][] fileSegments) {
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
            this.fileSegments = fileSegments;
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
            List<long[]> fileSegments = new ArrayList<>();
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
                fileSegments.add(new long[] {vaddr, filesz, offset});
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
                    exportTop, exportEnd, importTop, importEnd,
                    fileSegments.toArray(new long[fileSegments.size()][]));
        }
    }

    static void write(File elf, File outputDir) throws IOException {
        Info info = read(elf);
        if (!outputDir.isDirectory() && !outputDir.mkdirs())
            throw new IOException("Tidak bisa membuat folder konfigurasi modul.");
        File header = new File(outputDir, "vita_module_config.h");
        String content = "#pragma once\n" +
                String.format(Locale.ROOT, "#define VITA_MODULE_START_ADDR 0x%08Xu\n", info.startAddress) +
                "#define VITA_MODULE_NAME \"" + info.name + "\"\n" +
                String.format(Locale.ROOT, "#define VITA_INIT_ARRAY_ADDR 0x%08Xu\n", info.initArrayAddress) +
                String.format(Locale.ROOT, "#define VITA_INIT_ARRAY_COUNT %du\n", info.initArrayCount);
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(header, false), StandardCharsets.UTF_8)) {
            out.write(content);
        }
        writeSymbolTables(elf, info, outputDir);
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



    private static void writeSymbolTables(File elf, Info info, File outputDir) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(elf, "r")) {
            List<String> exports = new ArrayList<>();
            List<String> imports = new ArrayList<>();
            exports.add("module\tmodule_nid\tlibrary_nid\tlibrary\tfunction_nid\tfunction_address");
            imports.add("module\tmodule_nid\tlibrary_nid\tlibrary\tfunction_nid\tstub_address");
            readSymbolEntries(in, info, info.exportTop, info.exportEnd, false, exports);
            readSymbolEntries(in, info, info.importTop, info.importEnd, true, imports);
            writeLines(new File(outputDir, "vita_exports.tsv"), exports);
            writeLines(new File(outputDir, "vita_imports.tsv"), imports);
        }
    }

    private static void readSymbolEntries(RandomAccessFile in, Info info, long start, long end,
                                          boolean importing, List<String> rows) throws IOException {
        long cursor = start;
        while (cursor < end) {
            if (end - cursor < 4) throw new IOException("Tabel simbol Vita terpotong.");
            long record = info.fileSegments[0][2] + cursor;
            int size = readU16(in, record);
            int minimum = importing ? 0x24 : 0x20;
            if (size < minimum || cursor + size > end)
                throw new IOException("Ukuran entri tabel simbol Vita tidak valid.");
            int count = readU16(in, record + 6);
            long libraryNid, namePointer, nidPointer, addressPointer;
            if (importing && size >= 0x34) {
                libraryNid = readU32(in, record + 0x10);
                namePointer = readU32(in, record + 0x14);
                nidPointer = readU32(in, record + 0x1C);
                addressPointer = readU32(in, record + 0x20);
            } else {
                libraryNid = readU32(in, record + 0x0C);
                namePointer = readU32(in, record + 0x10);
                nidPointer = readU32(in, record + 0x14);
                addressPointer = readU32(in, record + (importing ? 0x18 : 0x1C));
            }
            String library = readSegmentString(in, info, namePointer);
            long nids = segmentFileOffset(info, nidPointer, (long)count * 4);
            long addresses = segmentFileOffset(info, addressPointer, (long)count * 4);
            for (int i = 0; i < count; i++) {
                long nid = readU32(in, nids + i * 4L);
                long address = readU32(in, addresses + i * 4L) & ~1L;
                rows.add(tsv(info.name) + "\t" + hex(info.moduleNid) + "\t" +
                    hex(libraryNid) + "\t" + tsv(library) + "\t" + hex(nid) +
                    "\t" + hex(address));
            }
            cursor += size;
        }
    }

    private static long segmentFileOffset(Info info, long address, long length) throws IOException {
        for (long[] segment : info.fileSegments) {
            long base = segment[0], size = segment[1], offset = segment[2];
            if (address < base) continue;
            long relative = address - base;
            if (relative <= size && length <= size - relative) return offset + relative;
        }
        throw new IOException("Pointer tabel simbol tidak berada dalam PT_LOAD yang terpetakan.");
    }

    private static String readSegmentString(RandomAccessFile in, Info info, long address)
            throws IOException {
        if (address == 0) return "";
        long offset = segmentFileOffset(info, address, 1);
        long remaining = 0;
        for (long[] segment : info.fileSegments) {
            if (address >= segment[0] && address - segment[0] < segment[1]) {
                remaining = segment[1] - (address - segment[0]);
                break;
            }
        }
        int limit = (int)Math.min(256, remaining);
        byte[] bytes = new byte[limit];
        in.seek(offset);
        in.readFully(bytes);
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) length++;
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }

    private static String hex(long value) {
        return String.format(Locale.ROOT, "0x%08X", value);
    }

    private static String tsv(String value) {
        return value == null ? "" : value.replace("\\", "/").replace("\t", " ")
            .replace("\r", " ").replace("\n", " ");
    }

    private static void writeLines(File file, List<String> lines) throws IOException {
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file, false), StandardCharsets.UTF_8)) {
            for (String line : lines) { out.write(line); out.write("\n"); }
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
