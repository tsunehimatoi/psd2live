#!/usr/bin/env python3
"""Verify 4-language doc parity and local markdown relative links."""

from __future__ import annotations

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOCS = ROOT / "docs"
LANGS = ("zh", "en", "ja", "ko")
LINK_RE = re.compile(r"!?\[[^\]]*\]\(([^)]+)\)")
INLINE_CODE_RE = re.compile(r"`[^`]*`")
FENCE_RE = re.compile(r"^\s*```")


def check_parity() -> list[str]:
    errors: list[str] = []
    zh_files = sorted(
        p.relative_to(DOCS / "zh").as_posix()
        for p in (DOCS / "zh").rglob("*.md")
    )
    for lang in LANGS[1:]:
        lang_dir = DOCS / lang
        lang_files = sorted(
            p.relative_to(lang_dir).as_posix()
            for p in lang_dir.rglob("*.md")
            if p.name != "README.md" or p.parent != lang_dir
        )
        missing = sorted(set(zh_files) - set(lang_files))
        extra = sorted(set(lang_files) - set(zh_files))
        if missing:
            errors.append(f"docs/{lang}: missing files relative to docs/zh: {missing}")
        if extra:
            errors.append(f"docs/{lang}: extra files relative to docs/zh: {extra}")
    return errors


def check_links() -> list[str]:
    errors: list[str] = []
    targets: list[pathlib.Path] = []
    for pattern in ("README*.md", ".github/CONTRIBUTING.md", ".github/SECURITY.md", ".github/CODE_OF_CONDUCT.md"):
        targets.extend(sorted(ROOT.glob(pattern)))
    targets.extend(sorted(DOCS.rglob("*.md")))

    for md in targets:
        in_fence = False
        for lineno, line in enumerate(md.read_text(encoding="utf-8").splitlines(), start=1):
            if FENCE_RE.match(line):
                in_fence = not in_fence
                continue
            if in_fence:
                continue
            cleaned = INLINE_CODE_RE.sub("", line)
            for match in LINK_RE.finditer(cleaned):
                raw = match.group(1).strip()
                if not raw or raw.startswith(("#", "http://", "https://", "mailto:")):
                    continue
                path_part = raw.split("#", 1)[0].strip()
                if not path_part:
                    continue
                resolved = (md.parent / path_part).resolve()
                if not resolved.exists():
                    rel = md.relative_to(ROOT).as_posix()
                    errors.append(f"{rel}:{lineno}: broken link -> {raw}")
    return errors


def main() -> int:
    errors = check_parity() + check_links()
    if errors:
        for err in errors:
            print(err, file=sys.stderr)
        print(f"Documentation check failed with {len(errors)} error(s).", file=sys.stderr)
        return 1
    print("Documentation parity and link checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
