#!/usr/bin/env python3
"""Fail if a NewApi suppression appears without a justification comment.

A suppression is allowed only when the same line or the previous line
carries a comment such as ``NewApi-ok: reason``. The reason must not be
empty. Scans app, library and CI sources. Build outputs are ignored.

An id matches NewApi when, after trimming, it is (case-insensitive)
``NewApi`` or the wildcard ``all``, or when it is the case-sensitive
IDE prefix ``AndroidLint`` followed by one of those ids, or when it is
the issue category ``Correctness``. These rules follow lint's own
matcher in LintDriver (case-insensitive id and ``all``, comma lists
trimmed) and Context (``//noinspection``, ``<!--suppress``,
``#suppress``, and the ``AndroidLint`` prefix).

Forms checked:

* ``@SuppressLint``, ``@SuppressWarnings`` and ``@Suppress`` (Java or
  Kotlin, including ``@file:``), and multi-argument lists
* ``//noinspection``, ``<!--suppress`` and ``#suppress`` comments
* ``tools:ignore`` (and the same attribute with any prefix bound to
  the tools namespace), including manifests and resources
* ``@TargetApi`` without a justification
* a lint baseline file, any ``lint.xml``, or a Gradle ``lintConfig``
  reference (each needs a ``NewApi-ok:`` justification, because any of
  them can silence NewApi)
* Gradle ``lint { disable/ignore += 'NewApi' }`` (and ``lintOptions``)
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

SKIP_DIRS = {".git", "build", ".gradle", ".idea", "__pycache__"}

# Source and config files where a suppression or baseline could be added.
TEXT_SUFFIXES = {".java", ".kt", ".kts", ".xml", ".gradle", ".properties", ".yml", ".yaml"}

# lint-baseline.xml, not res/drawable/ic_baseline_*.xml
BASELINE_NAME = re.compile(r"(^|[-_])lint-baseline(-.*)?\.xml$", re.I)
LINT_XML_NAME = re.compile(r"^lint\.xml$", re.I)

# SuppressLint / SuppressWarnings / Suppress, optional @file: and qualifier.
# Longer names come first so @Suppress does not consume @SuppressLint.
SUPPRESS_ANNOTATION = re.compile(
    r"@\s*(?:file\s*:\s*)?(?:\w+\s*\.\s*)*(?:SuppressLint|SuppressWarnings|Suppress)\b"
)
QUOTED = re.compile(r"""['"]([^'"]*)['"]""")
TOOLS_URI = "http://schemas.android.com/tools"
XMLNS_TOOLS = re.compile(
    r"""xmlns\s*:\s*(\w+)\s*=\s*['"]http://schemas\.android\.com/tools['"]""",
    re.I,
)
# tools:ignore, or any prefix:ignore (filtered later by namespace).
ATTR_IGNORE = re.compile(
    r"""(\w+)\s*:\s*ignore\s*=\s*(['"])(.*?)\2""",
    re.I | re.S,
)
TARGET_API = re.compile(r"@\s*(?:android\s*\.\s*annotation\s*\.\s*)?TargetApi\b")
BASELINE_ASSIGN = re.compile(r"\bbaseline(?:File)?\s*=")
LINT_CONFIG = re.compile(r"\blintConfig\b")
# disable/ignore as a lint option, not checkOnly or fatal.
DISABLE_IGNORE = re.compile(r"\b(?:disable|ignore)\b")
# lint comment suppressions: //noinspection, /* noinspection, <!--suppress, #suppress
SUPPRESS_COMMENT = re.compile(
    r"(?://|/\*)\s*noinspection\b(.*?)(?:\*/)?$|"
    r"<!--\s*suppress\b(.*?)-->|"
    r"#\s*suppress\b(.*)$",
    re.I,
)
JUSTIFIED = re.compile(r"NewApi-ok:\s*\S")

# Ids lint treats as suppressing NewApi, compared case-insensitively
# after the case-sensitive AndroidLint prefix is stripped.
IDE_PREFIX = "AndroidLint"
MATCHING_IDS = {"newapi", "all", "correctness"}


def should_skip(path: Path) -> bool:
    return any(part in SKIP_DIRS for part in path.parts)


def is_justified(lines: list[str], index: int) -> bool:
    for i in (index, index - 1):
        if i >= 0 and JUSTIFIED.search(lines[i]):
            return True
    return False


def id_token_matches_newapi(token: str) -> bool:
    """Return True if a single lint issue id would suppress NewApi."""
    text = token.strip()
    if not text:
        return False
    if text.lower() in MATCHING_IDS:
        return True
    # Lint's startsWith("AndroidLint") is case-sensitive; the remainder
    # is compared case-insensitively to the issue id (or all / category).
    if text.startswith(IDE_PREFIX) and text[len(IDE_PREFIX) :].lower() in MATCHING_IDS:
        return True
    return False


def id_list_matches_newapi(value: str) -> bool:
    """Return True if a comma-separated lint id list would suppress NewApi.

    Lint splits on commas and trims each result (Splitter.trimResults).
    """
    return any(id_token_matches_newapi(part) for part in value.split(","))


def comment_ids_match_newapi(value: str) -> bool:
    """Return True if a suppression comment would suppress NewApi.

    Comments are also matched as words (//noinspection all UnusedResources
    works in lint even without a comma).
    """
    if id_list_matches_newapi(value):
        return True
    return any(id_token_matches_newapi(part) for part in re.split(r"[\s,]+", value))


def quoted_values_match_newapi(block: str) -> bool:
    for match in QUOTED.finditer(block):
        if id_list_matches_newapi(match.group(1)):
            return True
    return False


def tools_prefixes(text: str) -> set[str]:
    prefixes = {"tools"}
    for match in XMLNS_TOOLS.finditer(text):
        prefixes.add(match.group(1))
    return prefixes


def iter_files() -> list[Path]:
    files: list[Path] = []
    for path in ROOT.rglob("*"):
        if not path.is_file() or should_skip(path):
            continue
        if (
            path.suffix.lower() in TEXT_SUFFIXES
            or BASELINE_NAME.search(path.name)
            or LINT_XML_NAME.search(path.name)
        ):
            files.append(path)
    return files


def check_justified_config_file(path: Path, kind: str) -> str | None:
    rel = path.relative_to(ROOT)
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        return f"{rel}: cannot read {kind} file: {exc}"
    head = "\n".join(text.splitlines()[:20])
    if JUSTIFIED.search(head):
        return None
    return (
        f"{rel}: {kind} file with no NewApi-ok: justification in the first 20 lines"
    )


def closable_span(lines: list[str], start: int, openers: str, closers: str) -> int:
    """Last line of a possibly multi-line construct starting at start."""
    counts = {c: 0 for c in openers + closers}
    opener_set = set(openers)
    closer_set = set(closers)
    pair = {")": "(", "]": "[", "}": "{"}
    seen_open = False
    for i in range(start, min(start + 20, len(lines))):
        for ch in lines[i]:
            if ch in opener_set:
                counts[ch] += 1
                seen_open = True
            elif ch in closer_set:
                counts[ch] += 1
        if not seen_open:
            return start
        balanced = True
        for closer, opener in pair.items():
            if closer in counts and counts[closer] < counts.get(opener, 0):
                balanced = False
                break
        if balanced:
            return i
    return min(start + 19, len(lines) - 1)


def closable_annotation_span(lines: list[str], start: int) -> int:
    return closable_span(lines, start, "(", ")")


def annotation_name(block: str) -> str:
    match = SUPPRESS_ANNOTATION.search(block)
    if not match:
        return "@Suppress"
    token = re.sub(r"\s+", "", match.group(0))
    for name in ("SuppressLint", "SuppressWarnings", "Suppress"):
        if token.endswith(name):
            if token.startswith("@file:"):
                return f"@file:{name}"
            return f"@{name}"
    return token


def gradle_lint_window(lines: list[str], index: int) -> str:
    return "\n".join(lines[max(0, index - 16) : index + 3])


def has_lint_context(window: str) -> bool:
    return re.search(r"\blint(?:Options)?\b", window, re.I) is not None


def line_index_of_offset(text: str, offset: int) -> int:
    return text[:offset].count("\n")


def check_file(path: Path) -> list[str]:
    rel = path.relative_to(ROOT)
    if BASELINE_NAME.search(path.name):
        msg = check_justified_config_file(path, "lint baseline")
        return [msg] if msg else []
    if LINT_XML_NAME.search(path.name):
        msg = check_justified_config_file(path, "lint.xml")
        return [msg] if msg else []

    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    lines = text.splitlines()
    hits: list[str] = []
    gradle_like = path.suffix.lower() in {".gradle", ".kts"}
    xml_like = path.suffix.lower() == ".xml"
    prefixes = tools_prefixes(text) if xml_like else set()

    i = 0
    while i < len(lines):
        line = lines[i]

        if SUPPRESS_ANNOTATION.search(line):
            end = closable_annotation_span(lines, i)
            block = "\n".join(lines[i : end + 1])
            if quoted_values_match_newapi(block):
                justified = any(is_justified(lines, j) for j in range(i, end + 1))
                if not justified:
                    name = annotation_name(block)
                    hits.append(
                        f"{rel}:{i + 1}: {name} mentions a NewApi suppression "
                        f"(NewApi, all, or AndroidLintNewApi) without a "
                        f"NewApi-ok: justification on this line or the previous line"
                    )
            i = end + 1
            continue

        comment = SUPPRESS_COMMENT.search(line)
        if comment:
            rest = next(g for g in comment.groups() if g is not None)
            if comment_ids_match_newapi(rest.replace("-->", "")) and not is_justified(lines, i):
                hits.append(
                    f"{rel}:{i + 1}: suppression comment mentions a NewApi "
                    f"suppression (NewApi, all, or AndroidLintNewApi) without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )

        if TARGET_API.search(line) and not is_justified(lines, i):
            hits.append(
                f"{rel}:{i + 1}: @TargetApi without a NewApi-ok: justification "
                f"on this line or the previous line"
            )

        if gradle_like and BASELINE_ASSIGN.search(line):
            window = gradle_lint_window(lines, i)
            if has_lint_context(window) and not is_justified(lines, i):
                hits.append(
                    f"{rel}:{i + 1}: lint baseline assignment without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )

        if gradle_like and LINT_CONFIG.search(line) and not is_justified(lines, i):
            hits.append(
                f"{rel}:{i + 1}: lintConfig reference without a "
                f"NewApi-ok: justification on this line or the previous line"
            )

        if gradle_like and DISABLE_IGNORE.search(line):
            end = closable_span(lines, i, "([", ")]")
            block = "\n".join(lines[i : end + 1])
            window = gradle_lint_window(lines, i) + "\n" + block
            if (
                has_lint_context(window)
                and quoted_values_match_newapi(block)
                and not any(is_justified(lines, j) for j in range(i, end + 1))
            ):
                hits.append(
                    f"{rel}:{i + 1}: lint disable/ignore mentions a NewApi "
                    f"suppression (NewApi, all, or AndroidLintNewApi) without a "
                    f"NewApi-ok: justification on this line or the previous line"
                )
            if end > i:
                i = end + 1
                continue

        i += 1

    # Attribute ignores can wrap across lines, so scan the whole file.
    if xml_like:
        for match in ATTR_IGNORE.finditer(text):
            prefix, _quote, value = match.group(1), match.group(2), match.group(3)
            if prefix not in prefixes or not id_list_matches_newapi(value):
                continue
            line_no = line_index_of_offset(text, match.start())
            if is_justified(lines, line_no):
                continue
            hits.append(
                f"{rel}:{line_no + 1}: {prefix}:ignore mentions a NewApi "
                f"suppression (NewApi, all, or AndroidLintNewApi) without a "
                f"NewApi-ok: justification on this line or the previous line"
            )

    return hits


def main() -> int:
    hits: list[str] = []
    for path in iter_files():
        hits.extend(check_file(path))
    if hits:
        print("Unjustified NewApi suppression(s):")
        for hit in hits:
            print(hit)
        print(
            "Add a comment on the same line or the previous line, for example "
            "// NewApi-ok: the call is guarded by an SDK_INT check."
        )
        return 1
    print("No unjustified NewApi suppressions.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
