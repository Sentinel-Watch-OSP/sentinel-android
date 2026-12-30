"""MESSAGE.txt, the release attestation (spec section 7.1).

Exactly these lines and no others. The file has no trailing newline: the
signed text is the file, a blank line and the BIP47 line.
"""

from .. import errors
from ..errors import ReleaseError
from . import common

FILE_NAME = "MESSAGE.txt"
SIGNATURE_PREFIX = "RELEASE-BIP47-SIGNATURE"
TITLE = "Sentinel release attestation"
CAP = 4 * 1024
KEYS = (
    "Repo",
    "Version",
    "Tag",
    "Commit",
    "SHA256(SHA256SUMS)",
    "APK SHA256",
    "Signing cert SHA256",
)


class Message:
    def __init__(self, repo, version, tag, commit, sums_sha256, apk_sha256, cert_sha256):
        self.repo = repo
        self.version = version
        self.tag = tag
        self.commit = commit
        self.sums_sha256 = sums_sha256
        self.apk_sha256 = apk_sha256
        self.cert_sha256 = cert_sha256

    def render(self):
        values = (self.repo, self.version, self.tag, self.commit, self.sums_sha256, self.apk_sha256, self.cert_sha256)
        return "\n".join([TITLE] + ["%s: %s" % kv for kv in zip(KEYS, values)])


def build(repo, version, commit, sums_sha256, apk_sha256, cert_sha256):
    msg = Message(repo, version, common.tag_for(version), commit, sums_sha256, apk_sha256, cert_sha256)
    parse(msg.render().encode("utf-8"))  # never write what we wouldn't accept
    return msg


def parse(data):
    text = common.check_text(data, FILE_NAME, CAP)
    lines = text.split("\n")
    if lines[0] != TITLE:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s must start with %r" % (FILE_NAME, TITLE))
    v = common.parse_fields(lines[1:], KEYS, FILE_NAME)
    common.parse_version(v["Version"])
    if not common.tag_matches_version(v["Tag"], v["Version"]):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "%s: Tag %s doesn't match Version %s" % (FILE_NAME, v["Tag"], v["Version"]))
    common.require(common.COMMIT, v["Commit"], FILE_NAME + " Commit")
    for key in ("SHA256(SHA256SUMS)", "APK SHA256", "Signing cert SHA256"):
        common.require(common.HEX64, v[key], "%s %s" % (FILE_NAME, key))
    return Message(v["Repo"], v["Version"], v["Tag"], v["Commit"], v["SHA256(SHA256SUMS)"], v["APK SHA256"], v["Signing cert SHA256"])
