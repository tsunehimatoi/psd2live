#!/usr/bin/env python3
"""Validate release packages, write checksums and print the asset metadata for release notes."""

import argparse
import hashlib
import json
from pathlib import Path


EXPECTED_PACKAGES = {
    "windows-x64-setup.exe",
    "windows-x64-portable.zip",
    "windows-x64-setup-ffmpeg.exe",
    "windows-x64-portable-ffmpeg.zip",
    "windows-x64-headless.zip",
    "windows-arm64-setup.exe",
    "windows-arm64-portable.zip",
    "windows-arm64-headless.zip",
    "linux-x64.deb",
    "linux-x64.tar.gz",
    "linux-x64-headless.tar.gz",
    "linux-arm64.deb",
    "linux-arm64.tar.gz",
    "linux-arm64-headless.tar.gz",
    "macos-arm64.dmg",
    "macos-arm64-headless.tar.gz",
    "macos-x86_64.dmg",
    "macos-x86_64-headless.tar.gz",
    "headless.jar",
}


def assemble(version, directory):
    prefix = f"PSD2Live-{version}-"
    expected = {prefix + suffix for suffix in EXPECTED_PACKAGES}
    packages = {path.name: path for path in directory.iterdir() if path.name != "SHA256SUMS.txt"}
    if packages.keys() != expected:
        missing = sorted(expected - packages.keys())
        extra = sorted(packages.keys() - expected)
        raise ValueError(f"Unexpected package set (missing {missing}, extra {extra})")

    assets = []
    for name, path in packages.items():
        if not path.is_file() or path.is_symlink() or path.stat().st_size == 0:
            raise ValueError(f"Invalid package: {path}")
        with path.open("rb") as package:
            digest = hashlib.file_digest(package, "sha256").hexdigest()
        assets.append({"name": name, "size": path.stat().st_size, "sha256": digest})

    assets.sort(key=lambda asset: asset["name"])
    (directory / "SHA256SUMS.txt").write_text(
        "".join(f"{a['sha256']}  {a['name']}\n" for a in assets), encoding="utf-8", newline="\n"
    )
    return assets


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--directory", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(assemble(args.version, args.directory)))


if __name__ == "__main__":
    main()
