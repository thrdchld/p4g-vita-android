#!/usr/bin/env python3
"""Synthetic tests for Vita import/export metadata and NID-based link planning."""
from __future__ import annotations
import importlib.util
import pathlib
import struct
import tempfile

SCRIPT = pathlib.Path(__file__).resolve().parents[2] / "vita/tools/module_link_plan.py"
spec = importlib.util.spec_from_file_location("module_link_plan", SCRIPT)
module = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(module)


def fixture(path: pathlib.Path, name: str, is_provider: bool):
    base, file_off = 0x81000000, 0x100
    data_base, data_off = 0x82000000, 0x500
    image = bytearray(0x700)
    ident = b"\x7fELF" + bytes((1, 1, 1)) + bytes(9)
    header = struct.pack("<16sHHIIIIIHHHHHH", ident, 0xFE00, 40, 1, 0x20,
                         52, 0, 0, 52, 32, 2, 0, 0, 0)
    ph = struct.pack("<IIIIIIII", 1, file_off, base, base,
                     0x400, 0x400, 5, 1)
    ph_data = struct.pack("<IIIIIIII", 1, data_off, data_base, data_base,
                          0x100, 0x100, 6, 1)
    image[:52] = header
    image[52:84] = ph
    image[84:116] = ph_data
    seg = memoryview(image)[file_off:file_off + 0x400]
    data = memoryview(image)[data_off:data_off + 0x100]
    # module info at segment offset 0x20; import/export records at 0x100.
    struct.pack_into("<H", seg, 0x22, 0x0101)
    seg[0x24:0x24 + len(name)] = name.encode()
    struct.pack_into("<I", seg, 0x44, 0x200 if is_provider else 0x100)  # export_top
    struct.pack_into("<I", seg, 0x48, 0x220 if is_provider else 0x100)  # export_end
    struct.pack_into("<I", seg, 0x4C, 0x100 if is_provider else 0x200)  # import_top
    struct.pack_into("<I", seg, 0x50, 0x100 if is_provider else 0x234)  # import_end
    struct.pack_into("<I", seg, 0x64, 0x80)  # module_start
    # Library name and parallel NID/address arrays.
    seg[0x300:0x308] = b"SceTest\0"
    if is_provider:
        struct.pack_into("<I", data, 0x20, 0x11111111) # function NID
        struct.pack_into("<I", data, 0x24, base + 0x180)
        struct.pack_into("<HHHHI", seg, 0x200, 0x20, 1, 0, 1, 0)
        struct.pack_into("<IIIII", seg, 0x20C, 0xAABBCCDD, data_base + 0x10,
                         data_base + 0x20, 0, data_base + 0x24)
    else:
        struct.pack_into("<I", data, 0x20, 0x11111111)
        struct.pack_into("<I", data, 0x24, base + 0x190)
        struct.pack_into("<HHHHI", seg, 0x200, 0x34, 1, 0, 1, 0)
        # 0x34 import layout: library NID/name/NID table/stub table.
        struct.pack_into("<I", seg, 0x210, 0xAABBCCDD)
        struct.pack_into("<I", seg, 0x214, data_base + 0x10)
        struct.pack_into("<I", seg, 0x21C, data_base + 0x20)
        struct.pack_into("<I", seg, 0x220, data_base + 0x24)
    path.write_bytes(image)


def main():
    with tempfile.TemporaryDirectory() as td:
        root = pathlib.Path(td)
        provider = root / "provider.elf"
        consumer = root / "consumer.elf"
        fixture(provider, "provider", True)
        fixture(consumer, "consumer", False)
        pdir, cdir = root / "provider", root / "consumer"
        assert module.extract(provider, pdir) == (1, 0)
        assert module.extract(consumer, cdir) == (0, 1)
        counts, total = module.build_plan(root, root / "plan.tsv")
        assert total == 1
        assert counts == {"RESOLVED_MODULE_EXPORT": 1}, counts
        row = (root / "plan.tsv").read_text().splitlines()[1]
        assert "RESOLVED_MODULE_EXPORT" in row and "provider" in row, row
    print("PASS: module import/export tables resolve by library NID + function NID")


if __name__ == "__main__":
    main()
