#!/usr/bin/env python3
"""Extract bounded Vita module import/export symbol tables and build a static link plan.

This is metadata-only: it never loads executable code or claims that an import is
callable at runtime. Addresses remain guest virtual addresses from the ELF.
"""
from __future__ import annotations
import argparse
import csv
import pathlib
import struct
import sys

PT_LOAD = 1
PF_X = 1
EXPORT_FIELDS = ["module", "module_nid", "library_nid", "library", "function_nid", "function_address"]
IMPORT_FIELDS = ["module", "module_nid", "library_nid", "library", "function_nid", "stub_address"]
PLAN_FIELDS = ["importer", "library_nid", "library", "function_nid", "stub_address",
               "status", "provider", "function_address", "candidate_count"]


def u16(data: bytes, off: int) -> int:
    return struct.unpack_from("<H", data, off)[0]


def u32(data: bytes, off: int) -> int:
    return struct.unpack_from("<I", data, off)[0]


class Module:
    def __init__(self, path: pathlib.Path):
        self.path = path
        self.data = path.read_bytes()
        d = self.data
        if len(d) < 52 or d[:4] != b"\x7fELF" or d[4:7] != bytes((1, 1, 1)):
            raise ValueError(f"{path}: expected ELF32 little-endian")
        if u16(d, 18) != 40:
            raise ValueError(f"{path}: expected EM_ARM")
        phoff, phentsize, phnum = u32(d, 28), u16(d, 42), u16(d, 44)
        if phentsize < 32 or phnum == 0 or phoff + phentsize * phnum > len(d):
            raise ValueError(f"{path}: invalid program-header table")
        self.segments = []
        self.exec = None
        for i in range(phnum):
            p = phoff + i * phentsize
            typ, off, va, _, filesz, memsz, flags, align = struct.unpack_from("<IIIIIIII", d, p)
            if typ != PT_LOAD:
                continue
            if filesz > memsz or off + filesz > len(d) or va + memsz > 0xFFFFFFFF:
                raise ValueError(f"{path}: PT_LOAD {i} has invalid bounds")
            seg = (off, va, filesz, memsz, flags)
            self.segments.append(seg)
            if flags & PF_X and self.exec is None:
                self.exec = seg
        if self.exec is None:
            raise ValueError(f"{path}: no executable PT_LOAD")
        self.file_off, self.base, self.seg_len, _, _ = self.exec
        entry = u32(d, 24)
        if entry >> 30:
            raise ValueError(f"{path}: module info is not in segment 0")
        info_off = entry & 0x3FFFFFFF
        if info_off + 0x5C > self.seg_len:
            raise ValueError(f"{path}: .sce_module_info outside executable segment")
        mi = self.file_off + info_off
        version = u16(d, mi + 2)
        if version >> 8 != 1:
            raise ValueError(f"{path}: unsupported .sce_module_info version 0x{version:04X}")
        raw_name = d[mi + 4:mi + 31].split(b"\0", 1)[0]
        self.name = raw_name.decode("ascii", "replace") or path.stem
        self.module_nid = u32(d, mi + 0x34)
        self.export_top, self.export_end = u32(d, mi + 0x24), u32(d, mi + 0x28)
        self.import_top, self.import_end = u32(d, mi + 0x2C), u32(d, mi + 0x30)
        if (self.export_top > self.export_end or self.import_top > self.import_end or
                self.export_end > self.seg_len or self.import_end > self.seg_len):
            raise ValueError(f"{path}: import/export ranges outside executable segment")

    def segment_for_va(self, address: int, size: int, executable: bool = False):
        if address < 0 or size < 0 or address + size > 0x100000000:
            return None
        for seg in self.segments:
            file_off, va, filesz, _, flags = seg
            if executable and not (flags & PF_X):
                continue
            delta = address - va
            if delta >= 0 and delta + size <= filesz:
                return seg
        return None

    def va(self, address: int, size: int, executable: bool = False) -> int:
        seg = self.segment_for_va(address, size, executable)
        if seg is None:
            kind = "executable " if executable else ""
            raise ValueError(f"{self.path}: {kind}pointer 0x{address:08X} outside file-backed PT_LOAD segments")
        return seg[0] + (address - seg[1])

    def name_at(self, address: int) -> str:
        if not address:
            return ""
        seg = self.segment_for_va(address, 1)
        if seg is None:
            raise ValueError(f"{self.path}: library name pointer 0x{address:08X} is invalid")
        off = seg[0] + (address - seg[1])
        remaining = seg[2] - (address - seg[1])
        end = min(len(self.data), off + min(256, remaining))
        raw = self.data[off:end].split(bytes((0,)), 1)[0]
        return raw.decode("ascii", "replace")

    def entries(self, start: int, end: int, is_import: bool):
        p = start
        min_size = 0x24 if is_import else 0x20
        while p < end:
            if p + 4 > end:
                raise ValueError(f"{self.path}: truncated {'import' if is_import else 'export'} entry")
            off = self.file_off + p
            size = u16(self.data, off)
            if size < min_size or p + size > end:
                raise ValueError(f"{self.path}: invalid table entry size 0x{size:X} at 0x{p:X}")
            e = self.data[off:off + size]
            nfunc = u16(e, 6)
            if is_import and size < 0x34:
                libnid, nameptr, nidptr, addrptr = u32(e, 0x0C), u32(e, 0x10), u32(e, 0x14), u32(e, 0x18)
            else:
                libnid, nameptr, nidptr, addrptr = u32(e, 0x0C), u32(e, 0x10), u32(e, 0x14), u32(e, 0x1C)
                if is_import and size >= 0x34:
                    libnid, nameptr, nidptr, addrptr = u32(e, 0x10), u32(e, 0x14), u32(e, 0x1C), u32(e, 0x20)
            library = self.name_at(nameptr)
            if nfunc:
                nids_off = self.va(nidptr, nfunc * 4)
                addrs_off = self.va(addrptr, nfunc * 4)
                for i in range(nfunc):
                    nid = u32(self.data, nids_off + i * 4)
                    raw_address = u32(self.data, addrs_off + i * 4)
                    address = raw_address & ~1
                    if address:
                        self.va(address, 1, executable=True)
                    yield libnid, library, nid, address
            p += size


def extract(path: pathlib.Path, out: pathlib.Path):
    m = Module(path)
    out.mkdir(parents=True, exist_ok=True)
    exports = list(m.entries(m.export_top, m.export_end, False))
    imports = list(m.entries(m.import_top, m.import_end, True))
    def write(name, fields, rows):
        with (out / name).open("w", encoding="utf-8", newline="") as f:
            w = csv.writer(f, delimiter="\t", lineterminator="\n")
            w.writerow(fields)
            for row in rows:
                w.writerow(row)
    write("vita_exports.tsv", EXPORT_FIELDS,
          [(m.name, f"0x{m.module_nid:08X}", f"0x{l:08X}", n, f"0x{nid:08X}", f"0x{addr:08X}")
           for l, n, nid, addr in exports])
    write("vita_imports.tsv", IMPORT_FIELDS,
          [(m.name, f"0x{m.module_nid:08X}", f"0x{l:08X}", n, f"0x{nid:08X}", f"0x{addr:08X}")
           for l, n, nid, addr in imports])
    return len(exports), len(imports)


def build_plan(root: pathlib.Path, output: pathlib.Path):
    exports = {}
    imports = []
    for file in sorted(root.rglob("vita_exports.tsv")):
        with file.open(encoding="utf-8", newline="") as f:
            for row in csv.DictReader(f, delimiter="\t"):
                key = (row["library_nid"].upper(), row["function_nid"].upper())
                exports.setdefault(key, []).append(row)
    for file in sorted(root.rglob("vita_imports.tsv")):
        with file.open(encoding="utf-8", newline="") as f:
            for row in csv.DictReader(f, delimiter="\t"):
                row["_source"] = str(file.relative_to(root))
                imports.append(row)
    output.parent.mkdir(parents=True, exist_ok=True)
    counts = {}
    with output.open("w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=PLAN_FIELDS, delimiter="\t", lineterminator="\n")
        w.writeheader()
        for row in imports:
            key = (row["library_nid"].upper(), row["function_nid"].upper())
            candidates = exports.get(key, [])
            # A module cannot satisfy its own import through its own export.
            candidates = [e for e in candidates if e["module_nid"].upper() != row["module_nid"].upper()]
            if len(candidates) == 1:
                status, provider, address = "RESOLVED_MODULE_EXPORT", candidates[0]["module"], candidates[0]["function_address"]
            elif len(candidates) > 1:
                status, provider, address = "AMBIGUOUS_EXPORT", ";".join(sorted(e["module"] for e in candidates)), ""
            else:
                status, provider, address = "UNRESOLVED_EXTERNAL", "", ""
            counts[status] = counts.get(status, 0) + 1
            w.writerow({"importer": row["module"], "library_nid": row["library_nid"],
                        "library": row["library"], "function_nid": row["function_nid"],
                        "stub_address": row["stub_address"], "status": status,
                        "provider": provider, "function_address": address,
                        "candidate_count": len(candidates)})
    return counts, len(imports)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--elf", type=pathlib.Path, help="one already-decrypted ARM ELF")
    ap.add_argument("--out", type=pathlib.Path, help="module output directory")
    ap.add_argument("--scan-root", type=pathlib.Path, help="root containing module symbol TSVs")
    ap.add_argument("--plan", type=pathlib.Path, help="link-plan output TSV")
    args = ap.parse_args()
    try:
        if args.elf or args.out:
            if not args.elf or not args.out:
                ap.error("--elf and --out must be used together")
            ne, ni = extract(args.elf, args.out)
            print(f"Module symbol inventory: exports={ne} imports={ni}")
        if args.scan_root or args.plan:
            if not args.scan_root or not args.plan:
                ap.error("--scan-root and --plan must be used together")
            counts, total = build_plan(args.scan_root, args.plan)
            print(f"Static module link plan: imports={total} " +
                  " ".join(f"{k}={v}" for k, v in sorted(counts.items())))
            print("UNRESOLVED_EXTERNAL may be firmware/HLE; it is not proof of a missing implementation.")
    except (OSError, ValueError, struct.error, csv.Error) as exc:
        print(f"module_link_plan: {exc}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
