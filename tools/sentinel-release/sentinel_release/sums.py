"""SHA256SUMS: one line per release asset, in sha256sum's format.

'<64 hex>  <file name>' lines, sorted by name, LF, with a final newline, so
'sha256sum -c SHA256SUMS' works as is. A release lists exactly one APK and
one source zip.
"""

import hashlib
import os
import re

from . import errors
from .errors import ReleaseError
from .documents.common import APK_NAME

FILE_NAME = "SHA256SUMS"
CAP = 4 * 1024
SOURCE_ZIP = re.compile(r"sentinel-android-[vV]([0-9]+\.[0-9]+\.[0-9]+)-source\.zip")  # capital V only for historical tags
_LINE = re.compile(r"([0-9a-f]{64})  ([A-Za-z0-9][A-Za-z0-9._-]{0,119})")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def source_zip_name(tag):
    return "sentinel-android-%s-source.zip" % tag


def render(entries):
    return "".join("%s  %s\n" % (entries[name], name) for name in sorted(entries))


def build(apk_path, source_zip_path):
    entries = {}
    for path in (apk_path, source_zip_path):
        entries[os.path.basename(path)] = sha256_file(path)
    text = render(entries)
    parse(text.encode("ascii"))
    return text


def parse(data):
    """Return {file name: sha256}. Checks exactly one APK and one source zip."""
    if len(data) > CAP:
        raise ReleaseError(errors.SIZE, "SHA256SUMS is over %d bytes" % CAP)
    try:
        text = data.decode("ascii")
    except UnicodeDecodeError:
        raise ReleaseError(errors.SUMS_FORMAT, "SHA256SUMS must be ASCII")
    if "\r" in text:
        raise ReleaseError(errors.LINE_ENDINGS, "SHA256SUMS contains a carriage return")
    if not text.endswith("\n") or text.endswith("\n\n"):
        raise ReleaseError(errors.SUMS_FORMAT, "SHA256SUMS must end with exactly one newline")
    entries = {}
    for line in text[:-1].split("\n"):
        m = _LINE.fullmatch(line)
        if not m:
            raise ReleaseError(errors.SUMS_FORMAT, "malformed SHA256SUMS line %r" % line[:80])
        if m.group(2) in entries:
            raise ReleaseError(errors.SUMS_FORMAT, "duplicate entry %s" % m.group(2))
        entries[m.group(2)] = m.group(1)
    if list(entries) != sorted(entries):
        raise ReleaseError(errors.SUMS_FORMAT, "SHA256SUMS entries must be sorted by name")
    apks = [n for n in entries if n.endswith(".apk")]
    if len(apks) != 1 or not APK_NAME.fullmatch(apks[0]):
        raise ReleaseError(errors.EXTRA_APK if len(apks) > 1 else errors.SUMS_FORMAT, "SHA256SUMS must list exactly one APK")
    zips = [n for n in entries if SOURCE_ZIP.fullmatch(n)]
    if len(zips) != 1 or len(entries) != 2:
        raise ReleaseError(errors.SUMS_FORMAT, "SHA256SUMS must list exactly the APK and one source zip")
    return entries


def apk_entry(entries):
    return [n for n in entries if n.endswith(".apk")][0]


def zip_entry(entries):
    return [n for n in entries if SOURCE_ZIP.fullmatch(n)][0]
