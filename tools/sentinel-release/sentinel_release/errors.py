"""Error codes shared with the test vectors in test-vectors/release-signing/.

Every rejection carries one of these codes, so the app, the mirror,
verify-release.sh and this tool can agree on why something failed.
"""


class ReleaseError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message

    def __str__(self):
        return "%s: %s" % (self.code, self.message)


# Signature files
SIZE = "size"
ENCODING = "encoding"
LINE_ENDINGS = "line-endings"
ARMOR = "armor"
LAYOUT = "layout"
DOCUMENT_MISMATCH = "document-mismatch"
UNKNOWN_CODE = "unknown-code"
SIGNER_MISMATCH = "signer-mismatch"
ADDRESS_MISMATCH = "address-mismatch"
SIGNATURE_ENCODING = "signature-encoding"
BAD_HEADER = "bad-header"
BAD_SIGNATURE = "bad-signature"
THRESHOLD = "threshold"

# Signed documents
DOCUMENT_FORMAT = "document-format"

# Signer list
SIGNER_LIST = "signer-list"

# Release checks
REPO = "repo"
CHANNEL = "channel"
EXPIRED = "expired"
NOT_YET_VALID = "not-yet-valid"
ISSUED_OLDER = "issued-older"
VERSION_LOWER = "version-lower"
VERSION_NOT_NEWER = "version-not-newer"
MESSAGE_HASH = "message-hash"
SUMS_HASH = "sums-hash"
SUMS_FORMAT = "sums-format"
CHAIN_MISMATCH = "chain-mismatch"
APK_HASH = "apk-hash"
APK_SIZE = "apk-size"
APK_FORMAT = "apk-format"
APK_PACKAGE = "apk-package"
APK_VERSION_CODE = "apk-version-code"
CERT = "cert"
ROTATION_UNSUPPORTED = "rotation-unsupported"
APKSIGNER_MISSING = "apksigner-missing"
SOURCE_ZIP = "source-zip"
TAG_COMMIT = "tag-commit"
EXTRA_APK = "extra-apk"
MISSING_FILE = "missing-file"
REMOTE = "remote"
REMOTE_MISMATCH = "remote-mismatch"
