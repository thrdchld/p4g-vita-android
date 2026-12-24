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
            "module_path\tmodule_name\tlibrary\tfunction\tsymbol\tstub_address\tnid\n"
            ".\tmain\tSceLibc\tmemcpy\tvita_hle_memcpy\t0x1000\t0x1\n"
            ".\tmain\tSceKernel\tmissing\tvita_hle_sceKernelMissing\t0x1004\t0x2\n"
            ".\tmain\t?\t?\tvita_hle_nid_DEADBEEF\t0x1008\t0xDEADBEEF\n",
            encoding="utf-8",
        )
        (host / "hle.c").write_text(
            "void vita_hle_memcpy(void) { }\nvoid vita_hle_declared_only(void);\n",
            encoding="utf-8",
        )
        result = subprocess.run(
            ["python3", str(SCRIPT), "--module-dir", str(module), "--source-dir", str(host)],
            check=True, capture_output=True, text=True,
        )
        report = (module / "imports-coverage.tsv").read_text(encoding="utf-8")
        assert "IMPLEMENTED_SOURCE: 1" in result.stdout
        assert "MISSING_IMPLEMENTATION: 1" in result.stdout
        assert "UNRESOLVED_NID: 1" in result.stdout
        assert "vita_hle_memcpy" in report and "IMPLEMENTED_SOURCE" in report
        assert "vita_hle_sceKernelMissing" in report and "MISSING_IMPLEMENTATION" in report
        assert "vita_hle_nid_DEADBEEF" in report and "UNRESOLVED_NID" in report
    print("PASS: Vita import coverage audit distinguishes source implementations, missing HLE and unresolved NIDs")


if __name__ == "__main__":
    main()
