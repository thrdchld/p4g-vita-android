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
        data_segment = bytearray(0x20)
        executable = bytearray(0x100)
        struct.pack_into("<H", executable, 0x02, 0x0101)
        executable[0x04:0x0D] = b"SYNTHETIC"
        struct.pack_into("<I", executable, 0x20, 0x81000010)
        struct.pack_into("<I", executable, 0x44, 0x81)
        ident = b"\x7fELF" + bytes((1, 1, 1)) + bytes(9)
        header = struct.pack("<16sHHIIIIIHHHHHH", ident, 0xFE00, 40, 1,
                             0, 52, 0, 0, 52, 32, 2, 0, 0, 0)
        data_phdr = struct.pack("<IIIIIIII", 1, 0x100, 0x81200000, 0x81200000,
                                len(data_segment), len(data_segment), 6, 0x1000)
        exec_phdr = struct.pack("<IIIIIIII", 1, 0x200, 0x81000000, 0x81000000,
                                len(executable), len(executable), 5, 0x1000)
        image = bytearray(0x200 + len(executable))
        image[:len(header)] = header
        image[52:84] = data_phdr
        image[84:116] = exec_phdr
        image[0x100:0x120] = data_segment
        image[0x200:] = executable
        path.write_bytes(image)
        entry, name, gp_value = module.read_module_entry(path)
        assert entry == 0x81000081, hex(entry)
        assert name == "SYNTHETIC", name
        assert gp_value == 0x81000010, hex(gp_value)
    print("PASS: module metadata parser resolves segment-relative module_start")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
