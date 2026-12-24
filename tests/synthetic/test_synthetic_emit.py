#!/usr/bin/env python3
"""Generate a tiny original Vita-style ELF and verify ARM/Thumb-to-C emission.

The fixture is synthetic test data, not derived from any commercial game.
"""
from __future__ import annotations

import pathlib
import struct
import subprocess
import sys


def build_fixture(path: pathlib.Path) -> None:
    base = 0x81000000
    segment_offset = 0x100
    segment_size = 0x100
    module_info_offset = 0x00
    function_offset = 0x80

    segment = bytearray(segment_size)

    # Minimal 0x5c-byte SceModuleInfo. e_entry points here, not to code.
    name = b"P4G_SYNTHETIC"
    segment[0x04:0x04 + len(name)] = name
    segment[0x1F] = 0
    struct.pack_into("<H", segment, 0x00, 0)
    struct.pack_into("<H", segment, 0x02, 0x0101)
    struct.pack_into("<I", segment, 0x44, function_offset)
    struct.pack_into("<I", segment, 0x48, 0xFFFFFFFF)

    # Thumb-2 function: movs r0, #42 ; bx lr
    struct.pack_into("<HH", segment, function_offset, 0x202A, 0x4770)

    ident = bytearray(16)
    ident[0:4] = b"\x7fELF"
    ident[4] = 1  # ELFCLASS32
    ident[5] = 1  # little-endian
    ident[6] = 1  # ELF version

    elf_header = struct.pack(
        "<16sHHIIIIIHHHHHH",
        bytes(ident),
        0xFE00,       # ET_SCE_EXEC
        40,           # EM_ARM
        1,
        module_info_offset,  # Vita e_entry points to SceModuleInfo
        52,           # program-header table
        0,
        0,
        52,
        32,
        1,
        0,
        0,
        0,
    )
    program_header = struct.pack(
        "<IIIIIIII",
        1,                    # PT_LOAD
        segment_offset,
        base,
        base,
        segment_size,
        segment_size,
        5,                    # PF_R | PF_X
        0x1000,
    )

    image = bytearray(segment_offset + segment_size)
    image[:len(elf_header)] = elf_header
    image[52:52 + len(program_header)] = program_header
    image[segment_offset:] = segment
    path.write_bytes(image)


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: test_synthetic_emit.py ARMRECOMP OUTPUT_DIR", file=sys.stderr)
        return 2

    tool = pathlib.Path(sys.argv[1])
    out_dir = pathlib.Path(sys.argv[2])
    out_dir.mkdir(parents=True, exist_ok=True)
    elf = out_dir / "synthetic-vita-module.elf"
    generated = out_dir / "synthetic-recomp.c"

    build_fixture(elf)
    result = subprocess.run(
        [str(tool), "emit", str(elf), str(generated)],
        check=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
    )
    print(result.stdout)
    if result.returncode:
        raise SystemExit(result.returncode)

    if not generated.is_file() or generated.stat().st_size == 0:
        raise SystemExit("armrecomp did not create generated C")
    source = generated.read_text(encoding="utf-8")
    expected = "void vita_func_81000080(void);"
    if expected not in source:
        raise SystemExit(f"expected emitted Thumb function declaration not found: {expected}")

    print("PASS: synthetic Vita ELF -> Thumb function -> generated C")
    print(f"Generated source: {generated}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
