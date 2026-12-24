#!/usr/bin/env python3
"""Exercise vitarecomp's ELF32 PT_LOAD loader with an original fixture only."""
from __future__ import annotations

import pathlib
import struct
import subprocess
import sys


def build_fixture(path: pathlib.Path) -> None:
    base = 0x81000000
    offset = 0x100
    payload = b"VITAELF!"
    ident = bytearray(16)
    ident[:7] = b"\x7fELF" + bytes((1, 1, 1))
    header = struct.pack(
        "<16sHHIIIIIHHHHHH", bytes(ident), 2, 40, 1, base, 52, 0, 0,
        52, 32, 1, 0, 0, 0
    )
    program_header = struct.pack(
        "<IIIIIIII", 1, offset, base, base, len(payload), 16, 5, 0x1000
    )
    image = bytearray(offset + len(payload))
    image[:len(header)] = header
    image[52:84] = program_header
    image[offset:] = payload
    path.write_bytes(image)


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: test_synthetic_loader.py UPSTREAM_ROOT OUTPUT_DIR", file=sys.stderr)
        return 2

    upstream, out_dir = map(pathlib.Path, sys.argv[1:])
    out_dir.mkdir(parents=True, exist_ok=True)
    elf = out_dir / "synthetic-loader.elf"
    harness = out_dir / "loader-test.c"
    executable = out_dir / "loader-test"
    build_fixture(elf)

    harness.write_text(r"""
#include "vitarecomp/loader.h"
#include "vitarecomp/mem.h"
#include <assert.h>
#include <stdint.h>
#include <stdio.h>

int main(int argc, char **argv) {
    assert(argc == 2);
    vita_load_info info = {0};
    assert(vita_probe_elf(argv[1], &info) == 0);
    assert(info.segments == 1);
    assert(info.lowest == 0x81000000u);
    assert(info.highest == 0x81000010u);
    assert(vita_mem_init(info.lowest, info.highest - info.lowest) == 0);
    assert(vita_load_elf(argv[1], &info) == 0);
    assert(vita_read32(0x81000000u) == 0x41544956u);
    assert(vita_read32(0x81000004u) == 0x21464C45u);
    assert(vita_read32(0x81000008u) == 0u);
    assert(vita_read32(0x8100000Cu) == 0u);
    assert(vita_mem_bad_access == 0);
    vita_mem_free();
    puts("PASS: ELF32 PT_LOAD mapping, file bytes, and zero-filled BSS");
    return 0;
}
""", encoding="utf-8")

    command = [
        "cc", "-std=c11", "-Wall", "-Wextra", "-Werror",
        "-I", str(upstream / "include"),
        str(harness), str(upstream / "src/mem.c"),
        str(upstream / "src/loader.c"), "-o", str(executable)
    ]
    subprocess.run(command, check=True)
    subprocess.run([str(executable), str(elf)], check=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
