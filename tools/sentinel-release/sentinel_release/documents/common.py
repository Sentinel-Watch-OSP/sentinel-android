"""Field parsing shared by the signed documents."""

import re

from .. import apptext, errors
from ..errors import ReleaseError
from ..signedmsg import ARMOR_LINES, decode_text

HEX64 = re.compile(r"[0-9a-f]{64}")
COMMIT = re.compile(r"[0-9a-f]{40}|[0-9a-f]{64}")
VERSION = re.compile(r"(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)")
TAG_PREFIX = "v"  # Release tags use a lowercase v (settled in #823), for example v6.1.0.
HISTORICAL_TAG_PREFIX = "V"  # Accepted when verifying, for tags written with a capital V, as V6.0.0 was.
RC_SUFFIX = "-dojobay."  # Release candidates: v<major>.<minor>.<patch>-dojobay.N
APK_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}\.apk")
# ASCII digits only, as the app's parser: Python's \d also matches other
# scripts' digits, such as Arabic-Indic, and strptime accepts them.
TIMESTAMP = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
REPO = "github.com/Sentinel-Watch-OSP/sentinel-android"


def is_ascii_digits(text, max_len):
    """1 to max_len ASCII digits, the only digits the app accepts."""
    return 0 < len(text) <= max_len and all("0" <= c <= "9" for c in text)


def parse_version(text):
    m = VERSION.fullmatch(text)
    if not m:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "version %r isn't MAJOR.MINOR.PATCH" % text)
    major, minor, patch = (int(g) for g in m.groups())
    if major > 200:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "major version above 200 doesn't fit a versionCode")
    return major, minor, patch


def version_code(version):
    """The versionCode app/build.gradle gives a release tag."""
    major, minor, patch = parse_version(version)
    return major * 10000000 + minor * 100000 + patch * 1000


def tag_for(version):
    parse_version(version)
    return TAG_PREFIX + version


def parse_tag(tag):
    """Check a release tag: v<major>.<minor>.<patch>, or the same with the
    historical capital V. Returns (version, historical).

    Release candidates (v<major>.<minor>.<patch>-dojobay.N) are published as
    pre-releases and never appear in a stable notice, so they're rejected.
    """
    for prefix, historical in ((TAG_PREFIX, False), (HISTORICAL_TAG_PREFIX, True)):
        if tag.startswith(prefix):
            version = tag[len(prefix):]
            try:
                parse_version(version)
            except ReleaseError:
                break
            return version, historical
    raise ReleaseError(errors.DOCUMENT_FORMAT, "tag %r must be v<major>.<minor>.<patch>" % tag)


def tag_matches_version(tag, version):
    """True if tag is the version with a lowercase v, or the historical capital V."""
    try:
        return parse_tag(tag)[0] == version
    except ReleaseError:
        return False


def check_text(data, what, cap):
    """Strict checks for a signed document: size cap, UTF-8, LF only,
    no trailing newline (the signature appends the blank line itself)."""
    if len(data) > cap:
        raise ReleaseError(errors.SIZE, "%s is %d bytes, over the %d-byte cap" % (what, len(data), cap))
    text = decode_text(data, what)
    if text == "":
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s is empty" % what)
    if text.endswith("\n"):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s must not end with a newline" % what)
    for line in text.split("\n"):
        if line in ARMOR_LINES:
            raise ReleaseError(errors.DOCUMENT_FORMAT, "%s contains a signed-message armor line" % what)
        # The app's rule exactly. C1 and bidi controls are refused in the
        # changelog only (notice.parse_changelog, see apptext).
        if any(ord(c) < 0x20 or ord(c) == 0x7F for c in line):
            raise ReleaseError(errors.DOCUMENT_FORMAT, "%s contains a control character" % what)
    return text


def parse_fields(lines, keys, what):
    """Exactly these 'Key: value' lines, in this order, nothing else."""
    if len(lines) != len(keys):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s must have exactly %d field lines" % (what, len(keys)))
    values = {}
    for line, key in zip(lines, keys):
        prefix = key + ": "
        if not line.startswith(prefix):
            raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: expected %r, got %r" % (what, prefix.strip(), line[:40]))
        value = line[len(prefix):]
        if value == "" or value != apptext.trim(value):
            raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: %s has an empty value or stray spaces" % (what, key))
        values[key] = value
    return values


def require(pattern, value, what):
    if not pattern.fullmatch(value):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: %r is malformed" % (what, value))
    return value
