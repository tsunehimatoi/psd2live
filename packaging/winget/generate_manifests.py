#!/usr/bin/env python3
"""Generate and optionally validate WinGet multi-file manifests for tsunehimatoi.p2l (PSD2Live).

Supports reading installer SHA-256 hashes from:
  - a local SHA256SUMS.txt (--checksums-file)
  - a GitHub Release tag (--from-release, fetches SHA256SUMS.txt over HTTPS)
  - explicit --x64-sha256 / --arm64-sha256 flags
  - local built .exe files (--x64-exe / --arm64-exe) for offline validation
"""

from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import urllib.request

PACKAGE_ID = "tsunehimatoi.p2l"
PUBLISHER = "PSD2Live"
PACKAGE_NAME = "PSD2Live"
MONIKER = "p2l"
PRODUCT_CODE = "{D4FE9F65-F78D-46BB-8927-24BE9617E4AC}_is1"
REPO = "tsunehimatoi/psd2live"
SCHEMA_VERSION = "1.9.0"

SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+(?:[.-][0-9A-Za-z.-]+)?$")


def parse_checksums(text: str) -> dict[str, str]:
    checksums: dict[str, str] = {}
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        digest = parts[0].strip().lower()
        name = parts[-1].strip().lstrip("*")
        if SHA256_RE.match(digest):
            checksums[name] = digest.upper()
    return checksums


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def fetch_release_checksums(version: str, repo: str = REPO) -> dict[str, str]:
    url = f"https://github.com/{repo}/releases/download/v{version}/SHA256SUMS.txt"
    req = urllib.request.Request(url, headers={"User-Agent": "p2l-winget-manifest-generator"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        body = resp.read().decode("utf-8")
    return parse_checksums(body)


def validate_sha256(label: str, digest: str) -> str:
    cleaned = digest.strip().upper()
    if not SHA256_RE.match(cleaned):
        raise ValueError(f"Invalid SHA-256 for {label}: {digest!r}")
    return cleaned


def render_version_manifest(version: str) -> str:
    return (
        f"# Created using packaging/winget/generate_manifests.py\n"
        f"# yaml-language-server: $schema=https://aka.ms/winget-manifest.version.{SCHEMA_VERSION}.schema.json\n"
        f"\n"
        f"PackageIdentifier: {PACKAGE_ID}\n"
        f"PackageVersion: {version}\n"
        f"DefaultLocale: en-US\n"
        f"ManifestType: version\n"
        f"ManifestVersion: {SCHEMA_VERSION}\n"
    )


def render_installer_manifest(
    version: str,
    *,
    x64_sha256: str | None,
    arm64_sha256: str | None,
    repo: str = REPO,
    release_date: str | None = None,
) -> str:
    if not x64_sha256 and not arm64_sha256:
        raise ValueError("At least one installer SHA-256 (x64 or arm64) is required.")

    lines = [
        "# Created using packaging/winget/generate_manifests.py",
        f"# yaml-language-server: $schema=https://aka.ms/winget-manifest.installer.{SCHEMA_VERSION}.schema.json",
        "",
        f"PackageIdentifier: {PACKAGE_ID}",
        f"PackageVersion: {version}",
        "Platform:",
        "- Windows.Desktop",
        "MinimumOSVersion: 10.0.17763.0",
        "InstallerType: inno",
        "UpgradeBehavior: install",
        "Commands:",
        "- p2l",
        "- p2l-desktop",
        "- p2l-cli",
        "- p2l-mcp",
        "- psd2live",
        "FileExtensions:",
        "- psd2live",
        "- p2l",
    ]
    if release_date:
        lines.append(f"ReleaseDate: {release_date}")
    lines += [
        "AppsAndFeaturesEntries:",
        f"- DisplayName: {PACKAGE_NAME}",
        f"  Publisher: {PUBLISHER}",
        f"  DisplayVersion: {version}",
        f"  ProductCode: '{PRODUCT_CODE}'",
        "  InstallerType: inno",
        "Installers:",
    ]

    def add_arch(arch: str, sha: str) -> None:
        url = f"https://github.com/{repo}/releases/download/v{version}/PSD2Live-{version}-windows-{arch}-setup.exe"
        for scope, scope_flag in (("user", "/CURRENTUSER"), ("machine", "/ALLUSERS")):
            lines.extend(
                [
                    f"- Architecture: {arch}",
                    f"  Scope: {scope}",
                    f"  InstallerUrl: {url}",
                    f"  InstallerSha256: {sha}",
                    "  InstallerSwitches:",
                    f"    Custom: {scope_flag} /MERGETASKS=\"addtopath\"",
                ]
            )

    if x64_sha256:
        add_arch("x64", validate_sha256("x64", x64_sha256))
    if arm64_sha256:
        add_arch("arm64", validate_sha256("arm64", arm64_sha256))

    lines.extend(
        [
            "ManifestType: installer",
            f"ManifestVersion: {SCHEMA_VERSION}",
            "",
        ]
    )
    return "\n".join(lines)


def render_default_locale_manifest(version: str, repo: str = REPO) -> str:
    return (
        f"# Created using packaging/winget/generate_manifests.py\n"
        f"# yaml-language-server: $schema=https://aka.ms/winget-manifest.defaultLocale.{SCHEMA_VERSION}.schema.json\n"
        f"\n"
        f"PackageIdentifier: {PACKAGE_ID}\n"
        f"PackageVersion: {version}\n"
        f"PackageLocale: en-US\n"
        f"Publisher: {PUBLISHER}\n"
        f"PublisherUrl: https://github.com/{repo}\n"
        f"PublisherSupportUrl: https://github.com/{repo}/issues\n"
        f"Author: tsunehimatoi\n"
        f"PackageName: {PACKAGE_NAME}\n"
        f"PackageUrl: https://github.com/{repo}\n"
        f"License: GPL-3.0-only\n"
        f"LicenseUrl: https://github.com/{repo}/blob/master/LICENSE\n"
        f"Copyright: Copyright (c) 2026 PSD2Live\n"
        f"ShortDescription: Free and open-source 2D rigging, cloth simulation, and animation suite with headless CLI and MCP (p2l).\n"
        f"Description: >-\n"
        f"  PSD2Live (p2l) is a free and open-source 2D rigging and animation suite for creators, AI agents,\n"
        f"  and developers. Author standalone in the desktop editor or drive the full headless engine via\n"
        f"  p2l CLI and MCP, exporting to .p2lrt (MIT p2l-runtime), Cubism (.moc3/.cmo3), WebGL, video, and more.\n"
        f"Moniker: {MONIKER}\n"
        f"Tags:\n"
        f"- p2l\n"
        f"- psd2live\n"
        f"- live2d\n"
        f"- 2d-rigging\n"
        f"- animation\n"
        f"- vtuber\n"
        f"- mcp\n"
        f"- p2lrt\n"
        f"- psd\n"
        f"ReleaseNotesUrl: https://github.com/{repo}/releases/tag/v{version}\n"
        f"Documentations:\n"
        f"- DocumentLabel: Documentation\n"
        f"  DocumentUrl: https://github.com/{repo}/blob/master/docs/en/README.md\n"
        f"ManifestType: defaultLocale\n"
        f"ManifestVersion: {SCHEMA_VERSION}\n"
    )


def render_extra_locales(version: str, repo: str = REPO) -> dict[str, str]:
    locales = {
        "zh-CN": (
            "自由开源的 2D 绑定、布料模拟与动画套件，内置无头 CLI 与 MCP 引擎（p2l）。",
            "PSD2Live（p2l）是面向创作者、AI Agent 与开发者的自由开源 2D 绑定与动画套件。"
            "既可在桌面编辑器中独立创作，也可通过 p2l CLI / MCP 驱动完整无头引擎，"
            "导出至 .p2lrt（MIT 开源运行时）、Cubism（.moc3/.cmo3）、WebGL 与视频。",
            "文档",
            f"https://github.com/{repo}/blob/master/docs/README.md",
        ),
        "ja-JP": (
            "自由なオープンソース 2D リギング・布シミュレーション・アニメーションスイート（p2l CLI / MCP 対応）。",
            "PSD2Live（p2l）はクリエイター・AI エージェント・開発者向けのオープンソース 2D リギング＆アニメーションスイートです。"
            "デスクトップエディタでの制作から p2l CLI / MCP による自動化、.p2lrt や Cubism（.moc3/.cmo3）書き出しまで一貫対応します。",
            "ドキュメント",
            f"https://github.com/{repo}/blob/master/docs/ja/README.md",
        ),
        "ko-KR": (
            "헤드리스 CLI 및 MCP(p2l)를 지원하는 자유 오픈소스 2D 리깅·천 시뮬레이션·애니메이션 스위트.",
            "PSD2Live(p2l)는 크리에이터·AI 에이전트·개발자를 위한 자유 오픈소스 2D 리깅 및 애니메이션 스위트입니다."
            "데스크톱 편집기 작업과 p2l CLI / MCP 자동화, .p2lrt 및 Cubism(.moc3/.cmo3) 내보내기를 모두 지원합니다.",
            "문서",
            f"https://github.com/{repo}/blob/master/docs/ko/README.md",
        ),
    }
    rendered: dict[str, str] = {}
    for locale, (short_desc, desc, doc_label, doc_url) in locales.items():
        rendered[locale] = (
            f"# Created using packaging/winget/generate_manifests.py\n"
            f"# yaml-language-server: $schema=https://aka.ms/winget-manifest.locale.{SCHEMA_VERSION}.schema.json\n"
            f"\n"
            f"PackageIdentifier: {PACKAGE_ID}\n"
            f"PackageVersion: {version}\n"
            f"PackageLocale: {locale}\n"
            f"Publisher: {PUBLISHER}\n"
            f"PublisherUrl: https://github.com/{repo}\n"
            f"PublisherSupportUrl: https://github.com/{repo}/issues\n"
            f"PackageName: {PACKAGE_NAME}\n"
            f"PackageUrl: https://github.com/{repo}\n"
            f"ShortDescription: {short_desc}\n"
            f"Description: {desc}\n"
            f"ReleaseNotesUrl: https://github.com/{repo}/releases/tag/v{version}\n"
            f"Documentations:\n"
            f"- DocumentLabel: {doc_label}\n"
            f"  DocumentUrl: {doc_url}\n"
            f"ManifestType: locale\n"
            f"ManifestVersion: {SCHEMA_VERSION}\n"
        )
    return rendered


def generate_manifests(
    version: str,
    output_root: Path,
    *,
    x64_sha256: str | None,
    arm64_sha256: str | None,
    repo: str = REPO,
    release_date: str | None = None,
) -> Path:
    if not SEMVER_RE.match(version):
        raise ValueError(f"Invalid version: {version!r}")
    publisher_segment, package_segment = PACKAGE_ID.split(".", 1)
    manifest_dir = output_root / publisher_segment[0].lower() / publisher_segment / package_segment / version
    manifest_dir.mkdir(parents=True, exist_ok=True)

    (manifest_dir / f"{PACKAGE_ID}.yaml").write_text(
        render_version_manifest(version), encoding="utf-8", newline="\n"
    )
    (manifest_dir / f"{PACKAGE_ID}.installer.yaml").write_text(
        render_installer_manifest(
            version,
            x64_sha256=x64_sha256,
            arm64_sha256=arm64_sha256,
            repo=repo,
            release_date=release_date,
        ),
        encoding="utf-8",
        newline="\n",
    )
    (manifest_dir / f"{PACKAGE_ID}.locale.en-US.yaml").write_text(
        render_default_locale_manifest(version, repo=repo), encoding="utf-8", newline="\n"
    )
    for locale, content in render_extra_locales(version, repo=repo).items():
        (manifest_dir / f"{PACKAGE_ID}.locale.{locale}.yaml").write_text(
            content, encoding="utf-8", newline="\n"
        )
    return manifest_dir


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True, help="Release version without leading v (e.g. 4.0.1)")
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path(__file__).resolve().parent / "manifests",
        help="Root manifests/ directory (default: packaging/winget/manifests)",
    )
    parser.add_argument("--repo", default=REPO, help=f"GitHub owner/repo (default: {REPO})")
    parser.add_argument("--checksums-file", type=Path, help="Local SHA256SUMS.txt file")
    parser.add_argument("--from-release", action="store_true", help="Fetch SHA256SUMS.txt from GitHub Release")
    parser.add_argument("--x64-sha256", help="Explicit SHA-256 hex digest for windows-x64-setup.exe")
    parser.add_argument("--arm64-sha256", help="Explicit SHA-256 hex digest for windows-arm64-setup.exe")
    parser.add_argument("--x64-exe", type=Path, help="Local windows-x64-setup.exe to hash")
    parser.add_argument("--arm64-exe", type=Path, help="Local windows-arm64-setup.exe to hash")
    parser.add_argument("--release-date", help="Optional YYYY-MM-DD release date")
    parser.add_argument("--validate", action="store_true", help="Run `winget validate --manifest` after generating")
    args = parser.parse_args(argv)

    version = args.version.lstrip("v")
    checksums: dict[str, str] = {}
    if args.checksums_file:
        checksums.update(parse_checksums(args.checksums_file.read_text(encoding="utf-8")))
    elif args.from_release:
        checksums.update(fetch_release_checksums(version, repo=args.repo))

    x64_name = f"PSD2Live-{version}-windows-x64-setup.exe"
    arm64_name = f"PSD2Live-{version}-windows-arm64-setup.exe"

    x64_sha = args.x64_sha256 or (sha256_file(args.x64_exe) if args.x64_exe else checksums.get(x64_name))
    arm64_sha = args.arm64_sha256 or (sha256_file(args.arm64_exe) if args.arm64_exe else checksums.get(arm64_name))

    manifest_dir = generate_manifests(
        version,
        args.output_dir,
        x64_sha256=x64_sha,
        arm64_sha256=arm64_sha,
        repo=args.repo,
        release_date=args.release_date,
    )
    print(f"Generated WinGet manifests in {manifest_dir}")

    if args.validate:
        result = subprocess.run(["winget", "validate", "--manifest", str(manifest_dir)], check=False)
        return result.returncode
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
