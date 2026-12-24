#!/usr/bin/env python3
"""Generate an original Vita-style ELF and test emitted C on host and Android ARM64."""
from __future__ import annotations
import pathlib
import struct
import subprocess
import sys

RUNTIME_SOURCES = [
    "src/cpu.c", "src/mem.c", "src/trap.c", "src/loader.c",
    "src/dispatch.c", "src/vfp.c", "src/hle_libc.c",
]

def build_fixture(path: pathlib.Path) -> None:
    base, segment_offset, segment_size, function_offset = 0x81000000, 0x100, 0x82, 0x80
    segment = bytearray(segment_size)
    name = b"P4G_SYNTHETIC"
    segment[0x04:0x04 + len(name)] = name
    struct.pack_into("<H", segment, 0x02, 0x0101)
    struct.pack_into("<I", segment, 0x44, function_offset)
    struct.pack_into("<I", segment, 0x48, 0xFFFFFFFF)
    # One-instruction Thumb leaf at the end of the executable segment. This
    # isolates register semantics from guest BX/LR dispatch, tested separately.
    struct.pack_into("<H", segment, function_offset, 0x202A)  # movs r0, #42

    ident = bytearray(16)
    ident[0:4] = b"\x7fELF"
    ident[4:7] = bytes((1, 1, 1))
    header = struct.pack("<16sHHIIIIIHHHHHH", bytes(ident), 0xFE00, 40, 1,
                         0, 52, 0, 0, 52, 32, 1, 0, 0, 0)
    phdr = struct.pack("<IIIIIIII", 1, segment_offset, base, base,
                       segment_size, segment_size, 5, 0x1000)
    image = bytearray(segment_offset + segment_size)
    image[:len(header)] = header
    image[52:52 + len(phdr)] = phdr
    image[segment_offset:] = segment
    path.write_bytes(image)

def run(command: list[str], label: str) -> str:
    result = subprocess.run(command, check=False, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(f"--- {label} ---")
    print(result.stdout)
    if result.returncode:
        raise SystemExit(result.returncode)
    return result.stdout

def main() -> int:
    if len(sys.argv) != 5:
        print("usage: test_synthetic_emit.py ARMRECOMP UPSTREAM_ROOT OUTPUT_DIR ANDROID_CLANG",
              file=sys.stderr)
        return 2
    tool, upstream, out_dir, android_clang = map(pathlib.Path, sys.argv[1:])
    out_dir.mkdir(parents=True, exist_ok=True)
    elf, generated = out_dir / "synthetic-vita-module.elf", out_dir / "synthetic-recomp.c"
    harness, host_exe = out_dir / "synthetic-main.c", out_dir / "synthetic-host"
    android_exe = out_dir / "synthetic-android-arm64"

    build_fixture(elf)
    run([str(tool), "emit", str(elf), str(generated)], "ARM/Thumb to C")
    if not generated.is_file() or generated.stat().st_size == 0:
        raise SystemExit("armrecomp did not create generated C")
    if "void vita_func_81000080(void);" not in generated.read_text(encoding="utf-8"):
        raise SystemExit("expected emitted Thumb function declaration not found")

    harness.write_text(
        '#include "vitarecomp/cpu.h"\n'
        '#include "vitarecomp/dispatch.h"\n'
        'void vita_register_functions(void);\n'
        'int main(void) { r0 = 0; vita_register_functions(); '
        'vita_dispatch(0, 0x81000080u); return r0 == 42 ? 0 : 1; }\n',
        encoding="utf-8")
    sources = [str(upstream / p) for p in RUNTIME_SOURCES]
    common = ["-std=c11", "-I", str(upstream / "include")]
    run(["cc", *common, str(generated), str(harness), *sources,
         "-lm", "-o", str(host_exe)], "Compile generated C for host")
    run([str(host_exe)], "Execute generated function and verify r0 == 42")

    run([str(android_clang), "-std=c11", "-fPIE", "-pie",
         "-I", str(upstream / "include"), str(generated), str(harness),
         *sources, "-lm", "-o", str(android_exe)],
        "Cross-compile generated C and runtime for Android arm64-v8a")
    elf_header = run(["readelf", "-h", str(android_exe)], "Inspect Android ELF")
    if "AArch64" not in elf_header:
        raise SystemExit("Android output is not an AArch64 ELF executable")
    print("PASS: synthetic Thumb -> C -> host execution (r0=42) -> Android ARM64 ELF")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
