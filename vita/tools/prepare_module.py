#!/usr/bin/env python3
"""Prepare a locally owned, already-decrypted Vita ELF for Android recompilation.

This tool only parses ELF/module metadata and invokes armrecomp. It does not
decrypt SELF/NoNpDrm files, fetch keys, or copy game data into the repository.
"""
from __future__ import annotations
import argparse
import pathlib
import struct
import subprocess
import sys

PT_LOAD = 1
PF_X = 1


def read_module_entry(elf_path: pathlib.Path) -> tuple[int, str, int]:
    data = elf_path.read_bytes()
    if len(data) < 52 or data[:4] != b"\x7fELF":
        raise ValueError("input is not an ELF file")
    if data[4:7] != bytes((1, 1, 1)):
        raise ValueError("expected ELF32 little-endian with current ident version")
    machine = struct.unpack_from("<H", data, 18)[0]
    if machine != 40:
        raise ValueError(f"expected EM_ARM (40), got {machine}")
    entry = struct.unpack_from("<I", data, 24)[0]
    phoff = struct.unpack_from("<I", data, 28)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 42)
    if phentsize < 32 or phnum == 0 or phoff + phentsize * phnum > len(data):
        raise ValueError("invalid ELF program-header table")

    executable = None
    for i in range(phnum):
        p = phoff + i * phentsize
        p_type, p_offset, p_vaddr, _, p_filesz, p_memsz, p_flags, _ = struct.unpack_from("<IIIIIIII", data, p)
        if p_type != PT_LOAD or not (p_flags & PF_X):
            continue
        if p_offset + p_filesz > len(data) or p_filesz > p_memsz:
            raise ValueError(f"executable PT_LOAD segment {i} has invalid bounds")
        executable = (p_offset, p_vaddr, p_filesz)
        break  # Same rule as armrecomp: first executable PT_LOAD wins.
    if executable is None:
        raise ValueError("ELF has no executable PT_LOAD segment")

    seg_index, module_info_offset = entry >> 30, entry & 0x3FFFFFFF
    if seg_index != 0:
        raise ValueError("armrecomp currently supports module info in executable segment 0")
    file_off, vaddr, filesz = executable
    if module_info_offset + 0x5C > filesz:
        raise ValueError(".sce_module_info is outside the executable segment")
    mi = file_off + module_info_offset
    version = struct.unpack_from("<H", data, mi + 2)[0]
    if version >> 8 != 1:
        raise ValueError(f"unsupported .sce_module_info version 0x{version:04X}")
    raw_name = data[mi + 4:mi + 31].split(b"\0", 1)[0]
    name = raw_name.decode("ascii", errors="replace") or "unnamed"
    gp_value = struct.unpack_from("<I", data, mi + 0x20)[0]
    module_start = struct.unpack_from("<I", data, mi + 0x44)[0]
    if module_start == 0 or (module_start & 0x3FFFFFFE) >= filesz:
        raise ValueError("module_start is zero or outside executable segment")
    return ((vaddr + module_start) & 0xFFFFFFFF, name, gp_value)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--tool", required=True, type=pathlib.Path, help="built armrecomp executable")
    ap.add_argument("--elf", required=True, type=pathlib.Path, help="local decrypted ELF32 ARM module")
    ap.add_argument("--out", required=True, type=pathlib.Path, help="output directory")
    ap.add_argument("--nid-db", type=pathlib.Path, help="optional local vita-headers NID database directory")
    args = ap.parse_args()

    try:
        entry, name, gp_value = read_module_entry(args.elf)
        args.out.mkdir(parents=True, exist_ok=True)
        generated = args.out / "recomp_funcs.c"
        command = [str(args.tool), "emit", str(args.elf), str(generated), "0"]
        if args.nid_db:
            if not args.nid_db.is_dir():
                raise ValueError(f"NID database directory not found: {args.nid_db}")
            command.append(str(args.nid_db))
        subprocess.run(command, check=True)
        symbols = pathlib.Path(__file__).with_name("module_link_plan.py")
        subprocess.run([sys.executable, str(symbols), "--elf", str(args.elf), "--out", str(args.out)], check=True)
        splitter = pathlib.Path(__file__).with_name("split_recomp.py")
        subprocess.run([sys.executable, str(splitter), str(args.out)], check=True)
        imports = args.out / "recomp_funcs_imports"
        imports.mkdir(exist_ok=True)
        header = args.out / "vita_module_config.h"
        header.write_text(
            "#pragma once\n"
            f'#define VITA_MODULE_START_ADDR 0x{entry:08X}u\n'
            f'#define VITA_MODULE_GP_VALUE 0x{gp_value:08X}u\n'
            f'#define VITA_MODULE_NAME "{name}"\n',
            encoding="utf-8",
        )
        if not generated.is_file() or generated.stat().st_size == 0:
            raise ValueError("armrecomp did not produce generated C")
        print(f"Prepared module: {name}")
        print(f"module_start: 0x{entry:08X}")\n        print(f"module GP: 0x{gp_value:08X}")
        print(f"generated C: {generated}")
        print(f"import stubs: {imports}")
        print("No game files were copied into the repository.")
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        print(f"prepare_module: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
