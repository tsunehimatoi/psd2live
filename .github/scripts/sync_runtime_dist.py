#!/usr/bin/env python3
"""Stage and audit the standalone MIT `p2l-runtime` distribution repository from `psd2live`.

Whitelist-only copy: never copies GPL modules, `local/`, `log_md/`, `runtime/viewer/`, or any
Cubism SDK binaries. Validates that the requested version matches `P2L_ABI_VERSION_MAJOR.MINOR`
in `runtime/include/p2l_runtime.h`, renders templates, updates `Cargo.toml` / `Cargo.lock` for
crates.io publishing, and runs a strict MIT/SDK compliance audit.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import sys
from pathlib import Path

FORBIDDEN_NAME_PATTERNS = (
    re.compile(r"live2dcubismcore", re.IGNORECASE),
    re.compile(r"umamo", re.IGNORECASE),
    re.compile(r"skiko", re.IGNORECASE),
    re.compile(r"QDPREVIEW", re.IGNORECASE),
    re.compile(r"desktop-host", re.IGNORECASE),
    re.compile(r"editor-canvas", re.IGNORECASE),
    re.compile(r"p2l_line_", re.IGNORECASE),
    re.compile(r"p2l_point_", re.IGNORECASE),
)

FORBIDDEN_TEXT_PATTERNS = (
    re.compile(r"GNU General Public License", re.IGNORECASE),
    re.compile(r"GPLv[23]", re.IGNORECASE),
    re.compile(r"skiko", re.IGNORECASE),
    re.compile(r"QDPREVIEW", re.IGNORECASE),
    re.compile(r"desktop-host", re.IGNORECASE),
    re.compile(r"editor-canvas", re.IGNORECASE),
    re.compile(r"p2l_line_", re.IGNORECASE),
    re.compile(r"p2l_point_", re.IGNORECASE),
)

EXCLUDED_DIRS = {
    "target",
    ".cubism-sdk",
    "__pycache__",
    ".git",
    "node_modules",
}

EXCLUDED_FILES = {
    ".DS_Store",
    "Thumbs.db",
}


def parse_abi_version(header_path: Path) -> tuple[int, int]:
    text = header_path.read_text(encoding="utf-8")
    major_m = re.search(r"^#define\s+P2L_ABI_VERSION_MAJOR\s+(\d+)", text, re.MULTILINE)
    minor_m = re.search(r"^#define\s+P2L_ABI_VERSION_MINOR\s+(\d+)", text, re.MULTILINE)
    if not major_m or not minor_m:
        raise RuntimeError(f"Could not parse P2L_ABI_VERSION_MAJOR/MINOR from {header_path}")
    return int(major_m.group(1)), int(minor_m.group(1))


def validate_version(version: str, abi_major: int, abi_minor: int) -> None:
    m = re.match(r"^(\d+)\.(\d+)\.(\d+)([.-][0-9A-Za-z.-]+)?$", version)
    if not m:
        raise RuntimeError(f"Invalid semver version: {version!r}")
    major, minor = int(m.group(1)), int(m.group(2))
    if (major, minor) != (abi_major, abi_minor):
        raise RuntimeError(
            f"Version {version} does not match header ABI {abi_major}.{abi_minor}.x "
            f"(from runtime/include/p2l_runtime.h)"
        )


def copy_tree_filtered(src: Path, dst: Path) -> None:
    for root, dirs, files in os.walk(src):
        dirs[:] = [d for d in dirs if d not in EXCLUDED_DIRS]
        rel = Path(root).relative_to(src)
        target_dir = dst / rel
        target_dir.mkdir(parents=True, exist_ok=True)
        for fname in files:
            if fname in EXCLUDED_FILES:
                continue
            shutil.copy2(Path(root) / fname, target_dir / fname)


def render_template(src: Path, dst: Path, replacements: dict[str, str]) -> None:
    text = src.read_text(encoding="utf-8")
    for key, val in replacements.items():
        text = text.replace(key, val)
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(text, encoding="utf-8", newline="\n")


def patch_cargo_toml(cargo_toml: Path, version: str, dist_repo: str) -> None:
    text = cargo_toml.read_text(encoding="utf-8")
    text = re.sub(r'(?m)^version\s*=\s*"[^"]+"', f'version = "{version}"', text, count=1)
    text = re.sub(r"(?m)^publish\s*=\s*false\s*\n?", "", text)
    if "repository =" not in text:
        repo_block = (
            f'repository = "https://github.com/{dist_repo}"\n'
            f'readme = "README.md"\n'
            f'keywords = ["live2d", "2d", "rig", "animation", "p2lrt"]\n'
            f'categories = ["game-development", "graphics", "multimedia"]\n'
            f'exclude = ["godot/", "bindings/", "web/", "cmake/", "pkg-config/", ".github/", "examples/", "assets/", "README.zh.md", "README.ja.md", "README.ko.md"]\n'
        )
        text = re.sub(r'(?m)^(license\s*=\s*"MIT"\s*\n)', rf"\1{repo_block}", text, count=1)
    cargo_toml.write_text(text, encoding="utf-8", newline="\n")


def patch_cargo_lock(cargo_lock: Path, version: str) -> None:
    if not cargo_lock.exists():
        return
    text = cargo_lock.read_text(encoding="utf-8")
    pattern = re.compile(r'(\[\[package\]\]\nname = "p2l-runtime"\nversion = )"[^"]+"')
    text, count = pattern.subn(rf'\1"{version}"', text, count=1)
    if count != 1:
        raise RuntimeError("Failed to update p2l-runtime version in Cargo.lock")
    cargo_lock.write_text(text, encoding="utf-8", newline="\n")


def _parse_lock_packages(cargo_lock: Path) -> dict[str, set[str]]:
    packages: dict[str, set[str]] = {}
    for block in cargo_lock.read_text(encoding="utf-8").split("[[package]]\n")[1:]:
        name_m = re.search(r'^name = "([^"]+)"', block, re.MULTILINE)
        ver_m = re.search(r'^version = "([^"]+)"', block, re.MULTILINE)
        if name_m and ver_m:
            packages.setdefault(name_m.group(1), set()).add(ver_m.group(1))
    return packages


def verify_godot_lock_alignment(root_lock: Path, godot_lock: Path) -> None:
    if not root_lock.exists() or not godot_lock.exists():
        return
    root_pkgs = _parse_lock_packages(root_lock)
    godot_pkgs = _parse_lock_packages(godot_lock)
    mismatches = [
        f"{name}: runtime/Cargo.lock={sorted(vers)} vs runtime/godot/Cargo.lock={sorted(godot_pkgs.get(name, set()))}"
        for name, vers in sorted(root_pkgs.items())
        if not vers.issubset(godot_pkgs.get(name, set()))
    ]
    if mismatches:
        raise RuntimeError(
            "runtime/godot/Cargo.lock is out of sync with runtime/Cargo.lock "
            "(run `cargo metadata --manifest-path runtime/godot/Cargo.toml --format-version 1`):\n  - "
            + "\n  - ".join(mismatches)
        )


def audit_staged_tree(out_dir: Path) -> None:
    license_file = out_dir / "LICENSE"
    if not license_file.exists() or "MIT License" not in license_file.read_text(encoding="utf-8"):
        raise RuntimeError("Compliance audit failed: root LICENSE is missing or not MIT")

    errors: list[str] = []
    for path in out_dir.rglob("*"):
        rel = path.relative_to(out_dir).as_posix()
        for pat in FORBIDDEN_NAME_PATTERNS:
            if pat.search(rel):
                errors.append(f"Forbidden path name: {rel}")
        if path.is_file() and path.suffix.lower() in {
            ".rs", ".h", ".c", ".cs", ".js", ".ts", ".md", ".toml", ".json", ".yml", ".yaml", ".txt",
            ".sh", ".ps1", ".cmake", ".in", ".gdextension", ".asmdef", ".hlsl", ".metal", ".wgsl", ".glsl", ""
        }:
            try:
                content = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue
            for pat in FORBIDDEN_TEXT_PATTERNS:
                if pat.search(content):
                    errors.append(f"Forbidden license/text ({pat.pattern}) in {rel}")
    if errors:
        raise RuntimeError("Compliance audit failed:\n  - " + "\n  - ".join(errors))


def stage_distribution(
    repo_root: Path,
    out_dir: Path,
    version: str,
    dist_repo: str,
    main_repo: str,
    check_abi: bool,
) -> None:
    runtime_dir = repo_root / "runtime"
    templates_dir = repo_root / "packaging" / "runtime-dist"
    web_player_js = repo_root / "modules" / "targets" / "web" / "src" / "main" / "resources" / "io" / "github" / "psd2live" / "targets" / "web" / "p2l.js"

    abi_major, abi_minor = parse_abi_version(runtime_dir / "include" / "p2l_runtime.h")
    if check_abi:
        validate_version(version, abi_major, abi_minor)

    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. Core runtime whitelist
    for fname in (
        "LICENSE",
        "Cargo.toml",
        "Cargo.lock",
        "build.rs",
        "build_android.sh",
        "install_external_sdk.ps1",
        "install_external_sdk.sh",
        ".gitignore",
    ):
        src = runtime_dir / fname
        if src.exists():
            shutil.copy2(src, out_dir / fname)

    for dirname in ("src", "include", "bindings", "godot"):
        copy_tree_filtered(runtime_dir / dirname, out_dir / dirname)
    copy_tree_filtered(runtime_dir / "examples" / "c", out_dir / "examples" / "c")

    # 2. Web player JS
    (out_dir / "web").mkdir(parents=True, exist_ok=True)
    shutil.copy2(web_player_js, out_dir / "web" / "p2l.js")

    # 3. Distribution templates & metadata
    replacements = {
        "@VERSION@": version,
        "@DIST_REPO@": dist_repo,
        "@MAIN_REPO@": main_repo,
    }
    for readme_name in ("README.md", "README.zh.md", "README.ja.md", "README.ko.md"):
        render_template(templates_dir / f"{readme_name}.in", out_dir / readme_name, replacements)
    (out_dir / "assets").mkdir(parents=True, exist_ok=True)
    shutil.copy2(repo_root / "docs" / "branding" / "psd2live.svg", out_dir / "assets" / "psd2live.svg")
    shutil.copy2(templates_dir / ".gitattributes", out_dir / ".gitattributes")
    shutil.copy2(templates_dir / "THIRD_PARTY_NOTICES.md", out_dir / "THIRD_PARTY_NOTICES.md")
    shutil.copy2(templates_dir / "cmake" / "P2lRuntimeConfig.cmake.in", (out_dir / "cmake").mkdir(exist_ok=True) or out_dir / "cmake" / "P2lRuntimeConfig.cmake.in")
    shutil.copy2(templates_dir / "pkg-config" / "p2l_runtime.pc.in", (out_dir / "pkg-config").mkdir(exist_ok=True) or out_dir / "pkg-config" / "p2l_runtime.pc.in")
    shutil.copy2(templates_dir / "godot" / "p2l.gdextension", out_dir / "godot" / "p2l.gdextension")

    render_template(templates_dir / "unity" / "package.json.in", out_dir / "bindings" / "unity" / "package.json", replacements)
    copy_tree_filtered(templates_dir / "unity" / "Runtime", out_dir / "bindings" / "unity" / "Runtime")
    copy_tree_filtered(templates_dir / "unity" / "Editor", out_dir / "bindings" / "unity" / "Editor")

    render_template(templates_dir / "web" / "package.json.in", out_dir / "web" / "package.json", replacements)
    shutil.copy2(templates_dir / "web" / "index.d.ts", out_dir / "web" / "index.d.ts")

    # 4. Distribution repo .github files
    gh_dst = out_dir / ".github"
    render_template(templates_dir / "github" / "PULL_REQUEST_TEMPLATE.md.in", gh_dst / "PULL_REQUEST_TEMPLATE.md", replacements)
    copy_tree_filtered(templates_dir / "github" / "workflows", gh_dst / "workflows")

    # 5. Patch Cargo.toml & Cargo.lock (root + godot) for crates.io & version alignment
    patch_cargo_toml(out_dir / "Cargo.toml", version, dist_repo)
    patch_cargo_lock(out_dir / "Cargo.lock", version)
    patch_cargo_lock(out_dir / "godot" / "Cargo.lock", version)
    verify_godot_lock_alignment(out_dir / "Cargo.lock", out_dir / "godot" / "Cargo.lock")

    # 6. Audit staged tree
    audit_staged_tree(out_dir)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True, help="Release version without leading v (e.g. 1.7.0)")
    parser.add_argument("--out", required=True, type=Path, help="Output staging directory")
    parser.add_argument("--dist-repo", default="tsunehimatoi/p2l-runtime", help="Target GitHub distribution repo (owner/name)")
    parser.add_argument("--main-repo", default="tsunehimatoi/psd2live", help="Source GitHub main repo (owner/name)")
    parser.add_argument("--skip-abi-check", action="store_true", help="Skip checking version against P2L_ABI_VERSION")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parents[2]
    stage_distribution(
        repo_root=repo_root,
        out_dir=args.out.resolve(),
        version=args.version.lstrip("v"),
        dist_repo=args.dist_repo,
        main_repo=args.main_repo,
        check_abi=not args.skip_abi_check,
    )
    print(f"Staged clean MIT p2l-runtime v{args.version.lstrip('v')} to {args.out.resolve()} (audit passed).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
