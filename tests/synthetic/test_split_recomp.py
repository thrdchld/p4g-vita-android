#!/usr/bin/env python3
"""Exercise the generated-C splitter without a game binary."""
from __future__ import annotations

import pathlib
import re
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPLITTER = ROOT / "vita" / "tools" / "split_recomp.py"


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="vita-split-") as temp:
        module = pathlib.Path(temp)
        source = """/* generated test module */
#include "vitarecomp/recomp_rt.h"
#include "vitarecomp/dispatch.h"
void vita_func_81000080(void);
void vita_func_81000084(void);
void vita_func_81000088(void);

void vita_func_81000080(void) {
    /* A brace in a comment must not end this function: { } */
    if (r0) { r0 = 1; }
    vita_trap_unimpl(0, 0, "a brace in a string: }");
}

void vita_func_81000084(void) {
    if (r1) { r1 = 2; }
}

void vita_func_81000088(void) { r2 = 3; }

static const struct vita_function_entry vita_functions[] = {
    { 0x81000080u, vita_func_81000080 },
    { 0x81000084u, vita_func_81000084 },
    { 0x81000088u, vita_func_81000088 },
};
void vita_register_functions(void) {
    vita_dispatch_init(vita_functions, 3);
}
"""
        (module / "recomp_funcs.c").write_text(source, encoding="utf-8")
        subprocess.run(
            [sys.executable, str(SPLITTER), str(module), "--functions-per-file", "2"],
            check=True,
        )
        parts = sorted((module / "recomp_funcs_parts").glob("*.c"))
        assert len(parts) == 2, parts
        definitions = 0
        for part in parts:
            text = part.read_text(encoding="utf-8")
            definitions += len(re.findall(r"(?m)^void vita_func_[0-9A-Fa-f]{8}\(void\)\s*\{", text))
            assert "void vita_func_81000088(void);" in text
            assert '#include "vitarecomp/recomp_rt.h"' in text
        assert definitions == 3, definitions
        manifest = (module / "recomp_funcs_parts.manifest").read_text(encoding="utf-8")
        assert "version=1" in manifest
        assert "functions_per_file=2" in manifest
        assert "functions=3" in manifest
        assert "parts=2" in manifest
        dispatch = (module / "recomp_funcs_dispatch.c").read_text(encoding="utf-8")
        assert "vita_functions[]" in dispatch
        assert "vita_register_functions" in dispatch
        assert not re.search(r"(?m)^void vita_func_[0-9A-Fa-f]{8}\(void\)\s*\{", dispatch)
        print("PASS: generated Vita C split into bounded function shards and dispatch table.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
