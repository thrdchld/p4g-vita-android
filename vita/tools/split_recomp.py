#!/usr/bin/env python3
"""Split armrecomp's generated C into bounded translation units."""
from __future__ import annotations

import argparse
import pathlib
import re
import shutil

FUNCTION_START = re.compile(r"(?m)^void vita_func_[0-9A-Fa-f]{8}\(void\)\s*\{")


def function_end(source: str, start: int) -> int:
    """Find a function's closing brace while ignoring comments and literals."""
    depth = 0
    state = "code"
    escaped = False
    index = start
    while index < len(source):
        char = source[index]
        next_char = source[index + 1] if index + 1 < len(source) else ""
        if state == "line_comment":
            if char == "\n":
                state = "code"
        elif state == "block_comment":
            if char == "*" and next_char == "/":
                state = "code"
                index += 1
        elif state in ("string", "character"):
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif (state == "string" and char == '"') or (
                state == "character" and char == "'"
            ):
                state = "code"
        else:
            if char == "/" and next_char == "/":
                state = "line_comment"
                index += 1
            elif char == "/" and next_char == "*":
                state = "block_comment"
                index += 1
            elif char == '"':
                state = "string"
            elif char == "'":
                state = "character"
            elif char == "{":
                depth += 1
            elif char == "}":
                depth -= 1
                if depth == 0:
                    return index + 1
                if depth < 0:
                    raise ValueError("unbalanced closing brace in generated function")
        index += 1
    raise ValueError("unterminated generated Vita function")


def split_source(source: str) -> tuple[str, list[str], str]:
    """Return shared declarations, complete Vita functions, and dispatch suffix."""
    matches: list[tuple[int, int]] = []
    position = 0
    while match := FUNCTION_START.search(source, position):
        end = function_end(source, match.start())
        matches.append((match.start(), end))
        position = end
    if not matches:
        raise ValueError("no vita_func_XXXXXXXX function definitions found")
    prefix = source[: matches[0][0]]
    functions = [source[start:end] for start, end in matches]
    suffix = source[matches[-1][1] :]
    return prefix, functions, suffix


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("module_dir", type=pathlib.Path)
    parser.add_argument("--functions-per-file", type=int, default=1000)
    args = parser.parse_args()
    if args.functions_per_file < 1:
        parser.error("--functions-per-file must be positive")

    root = args.module_dir.resolve()
    source_path = root / "recomp_funcs.c"
    if not source_path.is_file():
        raise SystemExit(f"missing {source_path}")
    source = source_path.read_text(encoding="utf-8")
    try:
        prefix, functions, suffix = split_source(source)
    except ValueError as exc:
        raise SystemExit(f"split_recomp: {exc}") from exc

    parts_dir = root / "recomp_funcs_parts"
    if parts_dir.is_symlink():
        raise SystemExit("split_recomp: parts directory must not be a symlink")
    if parts_dir.exists():
        shutil.rmtree(parts_dir)
    parts_dir.mkdir(parents=True)
    for index in range(0, len(functions), args.functions_per_file):
        chunk = functions[index : index + args.functions_per_file]
        part_path = parts_dir / f"recomp_funcs_{index // args.functions_per_file:03d}.c"
        part_path.write_text(prefix + "\n".join(chunk) + "\n", encoding="utf-8")

    dispatch_path = root / "recomp_funcs_dispatch.c"
    dispatch_path.write_text(prefix + suffix, encoding="utf-8")
    part_count = (len(functions) + args.functions_per_file - 1) // args.functions_per_file
    stat = source_path.stat()
    manifest = root / "recomp_funcs_parts.manifest"
    manifest.write_text(
        "version=1\\n"
        f"functions_per_file={args.functions_per_file}\\n"
        f"source_length={stat.st_size}\\n"
        f"source_mtime_ms={stat.st_mtime_ns // 1_000_000}\\n"
        f"functions={len(functions)}\\n"
        f"parts={part_count}\\n",
        encoding="utf-8",
    )
    print(
        f"Split {len(functions)} functions into {part_count} translation units; "
        "dispatch table isolated."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
