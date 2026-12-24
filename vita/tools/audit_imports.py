#!/usr/bin/env python3
"""Audit generated Vita imports against HLE definitions and source aliases."""
from __future__ import annotations
import argparse
import csv
import pathlib
import re
import sys

# Keep this deliberately source-level: it does not claim that a symbol is linked
# into the final .so or that its implementation has correct Vita semantics.
DEFINITION = re.compile(
    r"\\b(?:void|bool|char|short|int|unsigned|long|float|double|size_t|"
    r"u?int(?:8|16|32|64)_t|intptr_t|uintptr_t)\\s*\\*?\\s+"
    r"(vita_hle_[A-Za-z0-9_]+)\\s*\\([^;{}]*\\)\\s*\\{",
    re.DOTALL,
)
MACRO_ALIAS = re.compile(
    r"^[ \\t]*#[ \\t]*define[ \\t]+"
    r"(vita_hle_[A-Za-z0-9_]+)[ \\t]+"
    r"(vita_hle_[A-Za-z0-9_]+)(?:[ \\t]|$)",
    re.MULTILINE,
)
SOURCE_SUFFIXES = {".c", ".cc", ".cpp", ".cxx"}


def collect_implementations(roots: list[pathlib.Path]) -> tuple[dict[str, list[str]], dict[str, list[tuple[str, str]]]]:
    found: dict[str, list[str]] = {}
    aliases: dict[str, list[tuple[str, str]]] = {}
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
            for match in MACRO_ALIAS.finditer(source):
                aliases.setdefault(match.group(1), []).append((match.group(2), str(path)))
    return found, aliases


def resolve_alias(symbol: str, implementations: dict[str, list[str]],
                  aliases: dict[str, list[tuple[str, str]]]) -> tuple[list[str], list[str]] | None:
    """Resolve a simple #define alias chain while preventing cycles."""
    visited: set[str] = set()
    current = symbol
    alias_sources: list[str] = []
    while current not in visited:
        visited.add(current)
        if current in implementations:
            return implementations[current], alias_sources
        candidates = aliases.get(current, [])
        if not candidates:
            return None
        # Multiple definitions are ambiguous; do not claim coverage.
        targets = {target for target, _ in candidates}
        if len(targets) != 1:
            return None
        target = next(iter(targets))
        alias_sources.extend(source for _, source in candidates)
        current = target
    return None


def audit(module_dir: pathlib.Path, roots: list[pathlib.Path]) -> tuple[pathlib.Path, dict[str, int]]:
    manifest = module_dir / "imports.tsv"
    if not manifest.is_file():
        raise ValueError(f"missing import inventory: {manifest}")
    implementations, aliases = collect_implementations(roots)
    output = module_dir / "imports-coverage.tsv"
    counts = {
        "IMPLEMENTED_SOURCE": 0,
        "IMPLEMENTED_ALIAS_SOURCE": 0,
        "MISSING_IMPLEMENTATION": 0,
        "UNRESOLVED_NID": 0,
    }
    with manifest.open(encoding="utf-8", newline="") as source, output.open(
        "w", encoding="utf-8", newline=""
    ) as destination:
        reader = csv.DictReader(source, delimiter="\\t")
        required = {"module_path", "library", "function", "symbol", "nid"}
        if not reader.fieldnames or not required.issubset(reader.fieldnames):
            raise ValueError("imports.tsv does not have the expected Vita import columns")
        fields = list(reader.fieldnames) + ["coverage", "implementation_source", "alias_target"]
        writer = csv.DictWriter(destination, fieldnames=fields, delimiter="\\t", lineterminator="\\n")
        writer.writeheader()
        for row in reader:
            symbol = row.get("symbol", "")
            alias_target = ""
            if symbol.startswith("vita_hle_nid_") or row.get("function") == "?":
                status, locations = "UNRESOLVED_NID", []
            elif symbol in implementations:
                status, locations = "IMPLEMENTED_SOURCE", implementations[symbol]
            else:
                resolved = resolve_alias(symbol, implementations, aliases)
                if resolved:
                    locations, alias_sources = resolved
                    status = "IMPLEMENTED_ALIAS_SOURCE"
                    alias_target = next(
                        (target for target, _ in aliases.get(symbol, [])), ""
                    )
                    locations = sorted(set(locations + alias_sources))
                else:
                    status, locations = "MISSING_IMPLEMENTATION", []
            counts[status] += 1
            row["coverage"] = status
            row["implementation_source"] = ";".join(sorted(set(locations)))
            row["alias_target"] = alias_target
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
    print("Note: source coverage does not prove link inclusion, ABI compatibility, or runtime semantics.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
