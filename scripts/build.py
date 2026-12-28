#!/usr/bin/env python3
"""Build the Java 21 TvPort application without external dependencies."""

import os
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "build"
JAR = BUILD / "tvport.jar"


def java_tool(name):
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        tool = Path(java_home) / "bin" / (name + (".exe" if os.name == "nt" else ""))
        if tool.is_file():
            return str(tool)
        raise SystemExit(f"{name} was not found in JAVA_HOME.")
    tool = shutil.which(name)
    if tool is None:
        raise SystemExit(f"{name} was not found. Install JDK 21 or newer.")
    return tool


def build(target=JAR):
    sources = sorted((ROOT / "src" / "main" / "java").rglob("*.java"))
    if not sources:
        raise SystemExit("No Java sources found.")
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="tvport-build-", dir=target.parent) as directory:
        staging = Path(directory)
        classes = staging / "classes"
        classes.mkdir()
        subprocess.run(
            [java_tool("javac"), "--release", "21", "-encoding", "UTF-8", "-d", str(classes),
             *map(str, sources)],
            check=True,
        )
        temporary_jar = staging / "tvport.jar"
        subprocess.run(
            [java_tool("jar"), "--create", "--file", str(temporary_jar), "--main-class", "tvport.Main",
             "-C", str(classes), ".", "-C", str(ROOT / "src" / "main" / "resources"), "."],
            check=True,
        )
        temporary_jar.replace(target)
    return target


if __name__ == "__main__":
    print(build())
