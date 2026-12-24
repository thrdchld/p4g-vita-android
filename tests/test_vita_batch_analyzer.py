#!/usr/bin/env python3
"""Compile and exercise the Java batch analyzer with a deterministic fake armrecomp CLI."""
from __future__ import annotations
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
STUB = r"""package io.github.p4grecomp;
final class VitaGameInstaller {
    static final class Result { java.util.List<String> modules = new java.util.ArrayList<>(); }
}
"""

def main() -> int:
    with tempfile.TemporaryDirectory(prefix="vita-batch-test-") as td:
        tmp = pathlib.Path(td)
        src = tmp / "src/io/github/p4grecomp"
        src.mkdir(parents=True)
        (src / "VitaGameInstaller.java").write_text(STUB, encoding="utf-8")
        sources = [
            str(src / "VitaGameInstaller.java"),
            str(ROOT / "games/p4g/java/io/github/p4grecomp/VitaModuleConfig.java"),
            str(ROOT / "games/p4g/java/io/github/p4grecomp/VitaModuleSymbols.java"),
            str(ROOT / "games/p4g/java/io/github/p4grecomp/VitaBatchAnalyzer.java"),
            str(ROOT / "games/p4g/java/io/github/p4grecomp/VitaRecompSourceSplitter.java"),
            str(ROOT / "games/p4g/java/io/github/p4grecomp/VitaImportResolver.java"),
            str(ROOT / "tests/java/VitaBatchAnalyzerTest.java"),
            str(ROOT / "tests/java/VitaRecompSourceSplitterTest.java"),
            str(ROOT / "tests/java/VitaImportResolverTest.java"),
            str(ROOT / "tests/VitaModuleConfigTest.java"),
            str(ROOT / "tests/VitaModuleSymbolsTest.java"),
        ]
        classes = tmp / "classes"
        classes.mkdir()
        subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8",
                        "-d", str(classes), *sources], check=True)
        subprocess.run(["java", "-cp", str(classes),
                        "io.github.p4grecomp.VitaRecompSourceSplitterTest"], check=True)
        subprocess.run(["java", "-cp", str(classes),
                        "io.github.p4grecomp.VitaBatchAnalyzerTest",
                        str(tmp / "game"), str(tmp / "analysis")], check=True)
        subprocess.run(["java", "-cp", str(classes),
                        "io.github.p4grecomp.VitaImportResolverTest"], check=True)
        subprocess.run(["java", "-cp", str(classes),
                        "io.github.p4grecomp.VitaModuleConfigTest"], check=True)
        subprocess.run(["java", "-cp", str(classes),
                        "io.github.p4grecomp.VitaModuleSymbolsTest"], check=True)
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
