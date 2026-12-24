#!/usr/bin/env python3
"""Test local-module preparation metadata using an original synthetic ELF."""
from __future__ import annotations
import importlib.util
import pathlib
import struct
import tempfile

SCRIPT = pathlib.Path(__file__).resolve().parents[2] / "vita/tools/prepare_module.py"
spec = importlib.util.spec_from_file_location("prepare_module", SCRIPT)
module = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(module)


def main() -> int:
    with tempfile.TemporaryDirectory() as td:
        path = pathlib.Path(td) / "fixture.elf"
        base, offset = 0x81000000, 0x100
        segment = bytearray(0x100)
        struct.pack_into("<H", segment, 0x02, 0x0101)
        segment[0x04:0x0D] = b"SYNTHETIC"
        struct.pack_into("<I", segment, 0x44, 0x81)
        ident = b"\x7fELF" + bytes((1, 1, 1)) + bytes(9)
        header = struct.pack("<16sHHIIIIIHHHHHH", ident, 0xFE00, 40, 1,
                             0, 52, 0, 0, 52, 32, 1, 0, 0, 0)
        phdr = struct.pack("<IIIIIIII", 1, offset, base, base,
                           len(segment), len(segment), 5, 0x1000)
        image = bytearray(offset + len(segment))
        image[:len(header)] = header
        image[52:84] = phdr
        image[offset:] = segment
        path.write_bytes(image)
        entry, name = module.read_module_entry(path)
        assert entry == 0x81000081, hex(entry)
        assert name == "SYNTHETIC", name
    print("PASS: module metadata parser resolves segment-relative module_start")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
