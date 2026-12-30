"""UPDATE-NOTICE.txt, the signed update notice (spec section 7.2, proposed).

Strict: UTF-8, LF, exactly these keys in this order, the changelog last.
No trailing newline, for the same reason as MESSAGE.txt.
"""

import datetime

from .. import apptext, errors, signedmsg
from ..errors import ReleaseError
from . import common

FILE_NAME = "UPDATE-NOTICE.txt"
SIGNATURE_PREFIX = "UPDATE-NOTICE-BIP47-SIGNATURE"
TITLE = "Sentinel update notice"
CAP = 16 * 1024
CHANGELOG_MAX_LINES = 20
CHANGELOG_MAX_CHARS = 1500
APK_BYTES_MAX_DIGITS = 12  # the app's limit; 13 digits would be 1 TB or more
VALIDITY = datetime.timedelta(days=180)
CHANNELS = ("stable",)
KEYS = (
    "Repo",
    "Channel",
    "Version",
    "Tag",
    "Commit",
    "SHA256(MESSAGE.txt)",
    "APK file",
    "APK bytes",
    "Issued",
    "Expires",
    "Security fix",
    "Minimum supported version",
    "Signer list",
)
# Worst-case bytes a signature file adds around the notice text (armor,
# blank line, BIP47 line, the Desktop prefix and the longest address). The
# signature file cap is 4 KiB, so this is the real ceiling on the notice.
SIGNATURE_OVERHEAD = (
    len(signedmsg.BEGIN_MESSAGE) + 1
    + len("Ashigaru BIP47 signed message:\n")
    + len("\n\nBIP47: ") + 120 + 1
    + len(signedmsg.BEGIN_SIGNATURE) + 1
    + len(signedmsg.VERSION_LINE) + 1
    + len(signedmsg.ADDRESS_PREFIX) + 34 + 1
    + 1 + 88 + 1
    + len(signedmsg.END_SIGNATURE) + 1
)
SIGNABLE_CAP = signedmsg.SIGNATURE_FILE_CAP - SIGNATURE_OVERHEAD


def parse_time(value, what):
    common.require(common.TIMESTAMP, value, what)
    try:
        return datetime.datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)
    except ValueError:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: %r isn't a valid UTC time" % (what, value))


def format_time(when):
    return when.astimezone(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class Notice:
    def __init__(self, fields, changelog):
        self.fields = dict(fields)
        self.changelog = list(changelog)

    def __getattr__(self, name):
        mapping = {
            "repo": "Repo", "channel": "Channel", "version": "Version", "tag": "Tag",
            "commit": "Commit", "message_sha256": "SHA256(MESSAGE.txt)", "apk_file": "APK file",
            "security_fix": "Security fix", "min_supported": "Minimum supported version",
            "signer_list": "Signer list",
        }
        if name in mapping:
            return self.fields[mapping[name]]
        raise AttributeError(name)

    @property
    def apk_bytes(self):
        return int(self.fields["APK bytes"])

    @property
    def issued(self):
        return parse_time(self.fields["Issued"], "Issued")

    @property
    def expires(self):
        return parse_time(self.fields["Expires"], "Expires")

    def render(self):
        lines = [TITLE] + ["%s: %s" % (k, self.fields[k]) for k in KEYS] + ["Changelog:"] + self.changelog
        return "\n".join(lines)


def build(repo, channel, version, commit, message_sha256, apk_file, apk_bytes, issued,
          security_fix, min_supported, signer_list, changelog, tag=None):
    fields = {
        "Repo": repo,
        "Channel": channel,
        "Version": version,
        "Tag": common.tag_for(version) if tag is None else tag,
        "Commit": commit,
        "SHA256(MESSAGE.txt)": message_sha256,
        "APK file": apk_file,
        "APK bytes": str(apk_bytes),
        "Issued": format_time(issued),
        "Expires": format_time(issued + VALIDITY),
        "Security fix": security_fix,
        "Minimum supported version": min_supported,
        "Signer list": signer_list,
    }
    notice = Notice(fields, changelog)
    data = notice.render().encode("utf-8")
    parse(data)
    if len(data) > SIGNABLE_CAP:
        raise ReleaseError(
            errors.SIZE,
            "notice is %d bytes; its signature files would exceed the 4 KiB cap (limit %d bytes)" % (len(data), SIGNABLE_CAP),
        )
    return notice


def reissue(old, issued):
    """Keep everything but the dates (the heartbeat)."""
    if issued <= old.issued:
        raise ReleaseError(errors.ISSUED_OLDER, "a re-issued notice must have a later Issued date")
    fields = dict(old.fields)
    fields["Issued"] = format_time(issued)
    fields["Expires"] = format_time(issued + VALIDITY)
    notice = Notice(fields, old.changelog)
    parse(notice.render().encode("utf-8"))
    return notice


def parse_changelog(lines):
    if not lines:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "the changelog needs at least one line")
    if len(lines) > CHANGELOG_MAX_LINES:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "the changelog is over %d lines" % CHANGELOG_MAX_LINES)
    # Counted in UTF-16 code units, as the app's String.length does.
    if apptext.utf16_length("\n".join(lines)) > CHANGELOG_MAX_CHARS:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "the changelog is over %d UTF-16 code units" % CHANGELOG_MAX_CHARS)
    for line in lines:
        if not line.startswith("- ") or apptext.is_blank(line[2:]) or line != apptext.trim_end(line):
            raise ReleaseError(errors.DOCUMENT_FORMAT, "changelog lines must be '- text' with no blank lines")
        bad = apptext.refused_changelog_char(line)
        if bad is not None:
            raise ReleaseError(errors.DOCUMENT_FORMAT, "the changelog contains a C1 or bidi control (U+%04X)" % ord(bad))
    return lines


def parse(data):
    text = common.check_text(data, FILE_NAME, CAP)
    lines = text.split("\n")
    if lines[0] != TITLE:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s must start with %r" % (FILE_NAME, TITLE))
    head = lines[1:1 + len(KEYS)]
    v = common.parse_fields(head, KEYS, FILE_NAME)
    rest = lines[1 + len(KEYS):]
    if not rest or rest[0] != "Changelog:":
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: expected 'Changelog:' after the fields" % FILE_NAME)
    changelog = parse_changelog(rest[1:])
    if v["Channel"] not in CHANNELS:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "unknown channel %r" % v["Channel"])
    common.parse_version(v["Version"])
    if not common.tag_matches_version(v["Tag"], v["Version"]):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: Tag doesn't match Version" % FILE_NAME)
    common.require(common.COMMIT, v["Commit"], "Commit")
    common.require(common.HEX64, v["SHA256(MESSAGE.txt)"], "SHA256(MESSAGE.txt)")
    common.require(common.APK_NAME, v["APK file"], "APK file")
    if not common.is_ascii_digits(v["APK bytes"], APK_BYTES_MAX_DIGITS) or v["APK bytes"].startswith("0"):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "APK bytes must be a positive integer of at most %d ASCII digits" % APK_BYTES_MAX_DIGITS)
    issued = parse_time(v["Issued"], "Issued")
    expires = parse_time(v["Expires"], "Expires")
    if not issued < expires <= issued + VALIDITY:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "Expires must be after Issued and at most 180 days later")
    if v["Security fix"] not in ("yes", "no"):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "Security fix must be yes or no")
    if common.parse_version(v["Minimum supported version"]) > common.parse_version(v["Version"]):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "Minimum supported version is above Version")
    if v["Signer list"] not in ("unchanged", "changed"):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "Signer list must be unchanged or changed")
    return Notice(v, changelog)
