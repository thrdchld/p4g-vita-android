#!/usr/bin/env python3
"""Audit generated Vita imports against HLE function definitions in source trees."""
from __future__ import annotations
import argparse
import csv
import pathlib
import re
import sys

DEFINITION = re.compile(
    r"\b(?:void|int|unsigned|uint32_t|int32_t|long|size_t)\s+"
    r"(vita_hle_[A-Za-z0-9_]+)\s*\([^;{}]*\)\s*\{", re.DOTALL
)
SOURCE_SUFFIXES = {".c", ".cc", ".cpp", ".cxx"}


def collect_implementations(roots: list[pathlib.Path]) -> dict[str, list[str]]:
    found: dict[str, list[str]] = {}
    for root in roots:
        if not root.is_dir():
            raise ValueError(f"source directory does not exist: {root}")
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix.lower() not in SOURCE_SUFFIXES:
                continue
            try:
                source = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue
            for match in DEFINITION.finditer(source):
                found.setdefault(match.group(1), []).append(str(path))
    return found


def audit(module_dir: pathlib.Path, roots: list[pathlib.Path]) -> tuple[pathlib.Path, dict[str, int]]:
    manifest = module_dir / "imports.tsv"
    if not manifest.is_file():
        raise ValueError(f"missing import inventory: {manifest}")
    implementations = collect_implementations(roots)
    output = module_dir / "imports-coverage.tsv"
    counts = {"IMPLEMENTED_SOURCE": 0, "MISSING_IMPLEMENTATION": 0, "UNRESOLVED_NID": 0}
    with manifest.open(encoding="utf-8", newline="") as source, output.open(
        "w", encoding="utf-8", newline=""
    ) as destination:
        reader = csv.DictReader(source, delimiter="\t")
        required = {"module_path", "library", "function", "symbol", "nid"}
        if not reader.fieldnames or not required.issubset(reader.fieldnames):
            raise ValueError("imports.tsv does not have the expected Vita import columns")
        fields = list(reader.fieldnames) + ["coverage", "implementation_source"]
        writer = csv.DictWriter(destination, fieldnames=fields, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        for row in reader:
            symbol = row.get("symbol", "")
            if symbol.startswith("vita_hle_nid_") or row.get("function") == "?":
                status, locations = "UNRESOLVED_NID", []
            else:
                locations = implementations.get(symbol, [])
                status = "IMPLEMENTED_SOURCE" if locations else "MISSING_IMPLEMENTATION"
            counts[status] += 1
            row["coverage"] = status
            row["implementation_source"] = ";".join(locations)
            writer.writerow(row)
    return output, counts


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--module-dir", required=True, type=pathlib.Path)
    parser.add_argument("--source-dir", action="append", required=True, type=pathlib.Path)
    args = parser.parse_args()
    try:
        output, counts = audit(args.module_dir.resolve(), [p.resolve() for p in args.source_dir])
    except (OSError, ValueError) as error:
        print(f"vita import audit: {error}", file=sys.stderr)
        return 2
    print(f"Import coverage inventory: {output}")
    print(f"Total imports: {sum(counts.values())}")
    for status, count in counts.items():
        print(f"{status}: {count}")
    print("Note: IMPLEMENTED_SOURCE means a matching HLE definition exists in source; it does not prove runtime semantics.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
