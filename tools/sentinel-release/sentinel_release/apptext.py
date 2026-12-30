"""Character rules shared with the app's Kotlin parser.

Kotlin's String.length counts UTF-16 code units, and its trim(), trimEnd()
and isBlank() use Char.isWhitespace(): Unicode space separators (Zs, which
includes U+00A0), line and paragraph separators (Zl, Zp), and tab, LF, VT,
FF, CR and U+001C..U+001F. Python's len() counts code points, and its
str.strip() and str.isspace() also treat U+0085 (NEL) as whitespace, so
the signed documents use these helpers wherever the app's parser does.

Controls: the app's parser rejects U+0000..U+001F and U+007F anywhere in a
signed document, and so does the tool (common.check_text). In the
changelog, the one free-text part of the notice, both also refuse C1
controls (U+0080..U+009F, including NEL) and the bidi controls (U+202A..
U+202E, U+2066..U+2069, U+200E, U+200F and U+061C), which can make the
text the app shows read differently from the text that was signed.
"""

import unicodedata

_EXTRA_WHITESPACE = frozenset("\t\n\x0b\x0c\r\x1c\x1d\x1e\x1f")
_WHITESPACE_CATEGORIES = ("Zs", "Zl", "Zp")


CHANGELOG_REFUSED = frozenset(
    [chr(c) for c in range(0x80, 0xA0)]
    + [chr(c) for c in range(0x202A, 0x202F)]
    + [chr(c) for c in range(0x2066, 0x206A)]
    + ["\u200e", "\u200f", "\u061c"]
)


def refused_changelog_char(text):
    """The first C1 or bidi control in text, or None."""
    for c in text:
        if c in CHANGELOG_REFUSED:
            return c
    return None


def is_whitespace(c):
    """Kotlin's Char.isWhitespace()."""
    return c in _EXTRA_WHITESPACE or unicodedata.category(c) in _WHITESPACE_CATEGORIES


def trim(text):
    """Kotlin's String.trim()."""
    start, end = 0, len(text)
    while start < end and is_whitespace(text[start]):
        start += 1
    while end > start and is_whitespace(text[end - 1]):
        end -= 1
    return text[start:end]


def trim_end(text):
    """Kotlin's String.trimEnd()."""
    end = len(text)
    while end > 0 and is_whitespace(text[end - 1]):
        end -= 1
    return text[:end]


def is_blank(text):
    """Kotlin's CharSequence.isBlank()."""
    return all(is_whitespace(c) for c in text)


def utf16_length(text):
    """Kotlin's String.length: UTF-16 code units, so a character outside the
    Basic Multilingual Plane, such as most emoji, counts as 2."""
    return len(text.encode("utf-16-le")) // 2
