#!/usr/bin/env python3
"""Regression tests for the private Vita import coverage audit."""
from __future__ import annotations
import pathlib
import subprocess
import tempfile

SCRIPT = pathlib.Path(__file__).resolve().parents[2] / "vita/tools/audit_imports.py"


def main() -> None:
    with tempfile.TemporaryDirectory() as temporary:
        root = pathlib.Path(temporary)
        module, host = root / "module", root / "host"
        module.mkdir()
        host.mkdir()
        (module / "imports.tsv").write_text(
            "module_path\\tmodule_name\\tlibrary\\tfunction\\tsymbol\\tstub_address\\tnid\\n"
            ".\\tmain\\tSceLibc\\tmemcpy\\tvita_hle_memcpy\\t0x1000\\t0x1\\n"
            ".\\tmain\\tSceKernel\\talias\\tvita_hle_sceKernelAlias\\t0x1004\\t0x2\\n"
            ".\\tmain\\tSceKernel\\tmissing\\tvita_hle_sceKernelMissing\\t0x1008\\t0x3\\n"
            ".\\tmain\\t?\\t?\\tvita_hle_nid_DEADBEEF\\t0x100C\\t0xDEADBEEF\\n",
            encoding="utf-8",
        )
        (host / "hle.c").write_text(
            "void vita_hle_memcpy(void) { }\\n"
            "void vita_hle_declared_only(void);\\n"
            "#define vita_hle_sceKernelAlias vita_hle_sceKernelTarget\\n"
            "static uint64_t vita_hle_sceKernelTarget(void) { return 0; }\\n",
            encoding="utf-8",
        )
        result = subprocess.run(
            ["python3", str(SCRIPT), "--module-dir", str(module), "--source-dir", str(host)],
            check=True, capture_output=True, text=True,
        )
        report = (module / "imports-coverage.tsv").read_text(encoding="utf-8")
        assert "IMPLEMENTED_SOURCE: 1" in result.stdout
        assert "IMPLEMENTED_ALIAS_SOURCE: 1" in result.stdout
        assert "MISSING_IMPLEMENTATION: 1" in result.stdout
        assert "UNRESOLVED_NID: 1" in result.stdout
        assert "vita_hle_memcpy" in report and "IMPLEMENTED_SOURCE" in report
        assert "vita_hle_sceKernelAlias" in report and "IMPLEMENTED_ALIAS_SOURCE" in report
        assert "vita_hle_sceKernelMissing" in report and "MISSING_IMPLEMENTATION" in report
        assert "vita_hle_nid_DEADBEEF" in report and "UNRESOLVED_NID" in report
        assert "vita_hle_sceKernelTarget" in report
    print("PASS: Vita import audit distinguishes direct HLE, source aliases, missing imports and unresolved NIDs")


if __name__ == "__main__":
    main()
