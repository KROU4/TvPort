#!/usr/bin/env python3
"""Create a native self-contained TvPort distribution using jlink."""

import argparse
import os
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile
import zipfile
from pathlib import Path

from build import ROOT, build, java_tool

VERSION = "2.0.0"
RIDS = ("win-x64", "win-arm64", "linux-x64", "linux-arm64", "osx-x64", "osx-arm64")


def normalize_architecture(machine):
    machine = machine.lower()
    return {"amd64": "x64", "x86_64": "x64", "aarch64": "arm64", "arm64": "arm64"}.get(machine, machine)


def validate_rid(rid):
    system = {"Windows": "win", "Linux": "linux", "Darwin": "osx"}.get(platform.system())
    machine = normalize_architecture(platform.machine())
    if system == "win":
        machine = normalize_architecture(os.environ.get("PROCESSOR_ARCHITEW6432", platform.machine()))
    host = f"{system}-{machine}"
    if rid != host:
        raise SystemExit(f"Cannot package {rid} on {host}. Run on the target system and architecture.")

    properties = subprocess.run(
        [java_tool("java"), "-XshowSettings:properties", "-version"],
        text=True, capture_output=True, check=True,
    ).stderr
    jvm_arch = re.search(r"^\s*os\.arch\s*=\s*(\S+)", properties, re.MULTILINE)
    if jvm_arch is None or normalize_architecture(jvm_arch.group(1)) != machine:
        raise SystemExit(f"The selected JDK does not match the target architecture {machine}.")


def write_launcher(staging, windows):
    if windows:
        launcher = staging / "tvport.cmd"
        launcher.write_bytes(
            b'@echo off\r\n'
            b'"%~dp0runtime\\bin\\java.exe" -jar "%~dp0tvport.jar" %*\r\n'
            b'exit /b %ERRORLEVEL%\r\n'
        )
    else:
        launcher = staging / "tvport"
        launcher.write_text(
            '#!/bin/sh\n'
            'set -e\n'
            'base=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)\n'
            'exec "$base/runtime/bin/java" -jar "$base/tvport.jar" "$@"\n',
            encoding="utf-8", newline="\n",
        )
        launcher.chmod(0o755)
    return launcher


def verify_launcher(launcher):
    command = [str(launcher), "--version"]
    result = subprocess.run(command, shell=os.name == "nt", text=True, capture_output=True, check=True)
    if result.stdout.strip() != VERSION:
        raise SystemExit(f"Unexpected packaged version: {result.stdout.strip()}")


def package(rid):
    validate_rid(rid)
    windows = rid.startswith("win-")
    extension = "zip" if windows else "tar.gz"
    artifacts = ROOT / "artifacts"
    artifacts.mkdir(exist_ok=True)
    destination = artifacts / f"tvport-{VERSION}-{rid}.{extension}"

    # Keep temporary files on the destination filesystem for an atomic replacement.
    with tempfile.TemporaryDirectory(prefix="tvport-package-", dir=artifacts) as directory:
        temporary = Path(directory)
        staging = temporary / "distribution with spaces"
        staging.mkdir()
        build(staging / "tvport.jar")
        subprocess.run(
            [java_tool("jlink"), "--add-modules", "java.base,java.xml,java.desktop",
             "--strip-debug", "--no-header-files", "--no-man-pages", "--output", str(staging / "runtime")],
            check=True,
        )
        shutil.copy2(ROOT / "LICENSE", staging / "LICENSE")
        launcher = write_launcher(staging, windows)
        verify_launcher(launcher)

        archive = temporary / destination.name
        if windows:
            with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as output:
                for path in sorted(staging.rglob("*")):
                    if path.is_file():
                        output.write(path, path.relative_to(staging).as_posix())
        else:
            with tarfile.open(archive, "w:gz") as output:
                for path in sorted(staging.iterdir()):
                    output.add(path, arcname=path.name)
        archive.replace(destination)
    return destination


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rid", required=True, choices=RIDS)
    args = parser.parse_args()
    print(package(args.rid))
