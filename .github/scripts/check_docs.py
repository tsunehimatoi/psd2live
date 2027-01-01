#!/usr/bin/env python3
"""Verify 4-language doc parity, local markdown relative links and the sections they point at."""

from __future__ import annotations

import functools
import html
import pathlib
import re
import sys
import unicodedata
import urllib.parse

ROOT = pathlib.Path(__file__).resolve().parents[2]
DOCS = ROOT / "docs"
LANGS = ("zh", "en", "ja", "ko")
IMAGE_RE = re.compile(r"!\[[^\]]*\]\(([^)]+)\)")
LINK_RE = re.compile(r"\[[^\]]*\]\(([^)]+)\)")
INLINE_CODE_RE = re.compile(r"`[^`]*`")
FENCE_RE = re.compile(r"^\s*```")
HEADING_RE = re.compile(r"^ {0,3}#{1,6}[ \t]+(.+?)(?:[ \t]+#+)?[ \t]*$")
HEADING_LINK_RE = re.compile(r"(!?)\[([^\]]*)\]\([^)]*\)")
CODE_OR_TAG_RE = re.compile(r"`([^`]*)`|<[^>]+>")
ANCHOR_TAG_RE = re.compile(r"<a\s[^>]*?\b(?:id|name)=\"([^\"]+)\"")
# The READMEs of the runtime's own repository. Their paths lead there, so only links within the page are checked.
TEMPLATES = "packaging/runtime-dist/README*.md.in"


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


def heading_anchor(heading: str) -> str:
    """The anchor GitHub gives a heading: its text in lower case, without punctuation, spaces as hyphens."""
    text = HEADING_LINK_RE.sub(lambda m: "" if m.group(1) else m.group(2), heading)
    text = html.unescape(CODE_OR_TAG_RE.sub(lambda m: m.group(1) or "", text)).lower()
    kept = (c for c in text if c in " -" or unicodedata.category(c)[0] in "LM" or unicodedata.category(c) in ("Nd", "Pc"))
    return "".join(kept).replace(" ", "-")


@functools.cache
def anchors_of(md: pathlib.Path) -> frozenset[str]:
    anchors: set[str] = set()
    repeats: dict[str, int] = {}
    in_fence = False
    for line in md.read_text(encoding="utf-8").splitlines():
        if FENCE_RE.match(line):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        anchors.update(ANCHOR_TAG_RE.findall(INLINE_CODE_RE.sub("", line)))
        if heading := HEADING_RE.match(line):
            anchor = heading_anchor(heading.group(1))
            repeat = repeats.get(anchor, 0)
            repeats[anchor] = repeat + 1
            anchors.add(f"{anchor}-{repeat}" if repeat else anchor)
    return frozenset(anchors)


def check_links() -> list[str]:
    errors: list[str] = []
    templates = sorted(ROOT.glob(TEMPLATES))
    targets: list[pathlib.Path] = list(templates)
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
            # Images first and then the links without them: a badge is an image inside a link.
            for match in [*IMAGE_RE.finditer(cleaned), *LINK_RE.finditer(IMAGE_RE.sub("", cleaned))]:
                raw = match.group(1).strip()
                if not raw or raw.startswith(("http://", "https://", "mailto:")):
                    continue
                path_part, _, anchor = (part.strip() for part in raw.partition("#"))
                if path_part and md in templates:
                    continue
                resolved = (md.parent / path_part).resolve() if path_part else md
                rel = md.relative_to(ROOT).as_posix()
                if not resolved.exists():
                    errors.append(f"{rel}:{lineno}: broken link -> {raw}")
                elif anchor and (resolved == md or resolved.suffix == ".md"):
                    if urllib.parse.unquote(anchor) not in anchors_of(resolved):
                        errors.append(f"{rel}:{lineno}: no such section -> {raw}")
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
