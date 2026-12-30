"""Bitcoin signed messages from BIP47 payment codes: the shared core.

Nothing here knows about MESSAGE.txt or the update notice. Both documents
use the same verify_signature_file(), so a change to which documents are
signed doesn't touch this module.
"""

import base64
import hashlib
import re

from . import apptext, bip47, errors, layouts, secp256k1
from .errors import ReleaseError

BEGIN_MESSAGE = "-----BEGIN BITCOIN SIGNED MESSAGE-----"
BEGIN_SIGNATURE = "-----BEGIN BITCOIN SIGNATURE-----"
END_SIGNATURE = "-----END BITCOIN SIGNATURE-----"
VERSION_LINE = "Version: Bitcoin-qt (1.0)"
ADDRESS_PREFIX = "Address: "
ARMOR_LINES = (BEGIN_MESSAGE, BEGIN_SIGNATURE, END_SIGNATURE)

SIGNATURE_FILE_CAP = 4 * 1024
COMPRESSED_HEADERS = (31, 32, 33, 34)

_CODE_RE = re.compile(r"PM8T[1-9A-HJ-NP-Za-km-z]{100,120}")
_BASE64_RE = re.compile(r"[A-Za-z0-9+/]{86}==|[A-Za-z0-9+/]{87}=")


def _varint(n):
    if n < 0xFD:
        return bytes([n])
    if n <= 0xFFFF:
        return b"\xfd" + n.to_bytes(2, "little")
    if n <= 0xFFFFFFFF:
        return b"\xfe" + n.to_bytes(4, "little")
    return b"\xff" + n.to_bytes(8, "little")


def message_hash(text):
    data = text.encode("utf-8")
    payload = b"\x18Bitcoin Signed Message:\n" + _varint(len(data)) + data
    return hashlib.sha256(hashlib.sha256(payload).digest()).digest()


def recover_address(text, signature):
    """Mainnet P2PKH address of the key that made signature over text.

    Only compressed-key headers (31-34) are accepted.
    """
    if len(signature) != 65:
        raise ReleaseError(errors.SIGNATURE_ENCODING, "signature is %d bytes, not 65" % len(signature))
    header = signature[0]
    if header not in COMPRESSED_HEADERS:
        raise ReleaseError(
            errors.BAD_HEADER,
            "signature header %d is not a compressed-key header (31-34)" % header,
        )
    r = int.from_bytes(signature[1:33], "big")
    s = int.from_bytes(signature[33:], "big")
    point = secp256k1.recover(message_hash(text), header - 31, r, s)
    if point is None:
        raise ReleaseError(errors.BAD_SIGNATURE, "no public key can be recovered from the signature")
    return bip47.p2pkh_address(secp256k1.serialize(point))


def decode_text(data, what):
    """Bytes to str with the strict rules every signed file shares."""
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        raise ReleaseError(errors.ENCODING, "%s is not valid UTF-8" % what)
    if text.startswith("\ufeff"):
        raise ReleaseError(errors.ENCODING, "%s starts with a byte order mark" % what)
    if "\r" in text:
        raise ReleaseError(errors.LINE_ENDINGS, "%s contains a carriage return; LF line endings only" % what)
    return text


class Armor:
    def __init__(self, signed_text, address, signature_b64, signature):
        self.signed_text = signed_text
        self.address = address
        self.signature_b64 = signature_b64
        self.signature = signature


def parse_armor(data):
    """Strict, line-based parser for one armored block (no regexes over the
    whole file). A single LF after the END line is allowed, nothing else."""
    if len(data) > SIGNATURE_FILE_CAP:
        raise ReleaseError(errors.SIZE, "signature file is %d bytes, over the %d-byte cap" % (len(data), SIGNATURE_FILE_CAP))
    text = decode_text(data, "signature file")
    if text.endswith("\n"):
        text = text[:-1]
    lines = text.split("\n")
    if len(lines) < 8 or lines[0] != BEGIN_MESSAGE:
        raise ReleaseError(errors.ARMOR, "signature file must start with " + BEGIN_MESSAGE)
    try:
        sig_at = lines.index(BEGIN_SIGNATURE, 1)
    except ValueError:
        raise ReleaseError(errors.ARMOR, "missing " + BEGIN_SIGNATURE)
    tail = lines[sig_at + 1:]
    if len(tail) != 5:
        raise ReleaseError(errors.ARMOR, "signature section must be exactly 5 lines")
    version, address_line, blank, sig_line, end = tail
    if version != VERSION_LINE:
        raise ReleaseError(errors.ARMOR, "expected %r" % VERSION_LINE)
    if not address_line.startswith(ADDRESS_PREFIX):
        raise ReleaseError(errors.ARMOR, "expected an Address: line")
    if blank != "" or end != END_SIGNATURE:
        raise ReleaseError(errors.ARMOR, "malformed end of signature section")
    body_lines = lines[1:sig_at]
    for line in body_lines:
        if line in ARMOR_LINES:
            raise ReleaseError(errors.ARMOR, "armor line inside the signed text")
    if not _BASE64_RE.fullmatch(sig_line):
        raise ReleaseError(errors.SIGNATURE_ENCODING, "signature is not 65 bytes of base64")
    signature = base64.b64decode(sig_line, validate=True)
    if len(signature) != 65 or base64.b64encode(signature).decode() != sig_line:
        raise ReleaseError(errors.SIGNATURE_ENCODING, "signature is not 65 bytes of canonical base64")
    return Armor("\n".join(body_lines), address_line[len(ADDRESS_PREFIX):], sig_line, signature)


class Layout:
    def __init__(self, name, inner_text, code):
        self.name = name
        self.inner_text = inner_text
        self.code = code


def parse_layout(signed_text, document=None):
    """Split signed text into (layout, inner text, payment code).

    Raises LAYOUT for anything that isn't one of layouts.LAYOUTS, and
    DOCUMENT_MISMATCH when the layout is fine but the inner text isn't the
    released document.
    """
    lines = signed_text.split("\n")
    last = lines[-1]
    if last == "":
        raise ReleaseError(errors.LAYOUT, "trailing newline after the BIP47 line")
    if not last.startswith(layouts.BIP47_LINE_PREFIX):
        if len(lines) >= 2 and apptext.trim(lines[-2]) == "BIP47:" and _CODE_RE.fullmatch(last):
            raise ReleaseError(errors.LAYOUT, "the BIP47 line is split over two lines; it must be 'BIP47: <code>' on one line")
        raise ReleaseError(errors.LAYOUT, "the last line must be 'BIP47: <code>'")
    code = last[len(layouts.BIP47_LINE_PREFIX):]
    if not _CODE_RE.fullmatch(code):
        raise ReleaseError(errors.LAYOUT, "the BIP47 line doesn't hold a PM8T payment code")
    tail = layouts.BIP47_SEPARATOR + last
    if len(lines) < 3 or lines[-2] != "" or not signed_text.endswith(tail):
        raise ReleaseError(errors.LAYOUT, "the BIP47 line must follow exactly one blank line")
    body = signed_text[: -len(tail)]
    if body.endswith("\n"):
        raise ReleaseError(errors.LAYOUT, "more than one blank line before the BIP47 line")
    name, inner = layouts.split_prefix(body)
    if inner == "" or inner.startswith("\n"):
        raise ReleaseError(errors.LAYOUT, "blank line between the layout prefix and the text")
    if document is not None and inner != document:
        if body.endswith(document) or body.startswith(document) or inner.endswith(document):
            raise ReleaseError(errors.LAYOUT, "the text is wrapped in an unrecognized prefix or suffix")
        raise ReleaseError(errors.DOCUMENT_MISMATCH, "the signed text isn't the released file")
    return Layout(name, inner, code)


class SignatureResult:
    def __init__(self, signer, layout, header, address):
        self.signer = signer  # a signers.Signer
        self.layout = layout  # "mobile" or "desktop"
        self.header = header
        self.address = address


def verify_signature_file(data, document, signer_list, expected_signer_id=None):
    """Verify one signature file over document (str) against the pinned list.

    Order: armor, layout and text, pinned code, pinned mainnet address,
    then the signature itself. Returns a SignatureResult or raises
    ReleaseError with a code from errors.
    """
    armor = parse_armor(data)
    layout = parse_layout(armor.signed_text, document)
    signer = signer_list.by_code(layout.code)
    if signer is None:
        raise ReleaseError(errors.UNKNOWN_CODE, "payment code %s... isn't on the signer list" % layout.code[:12])
    if expected_signer_id is not None and signer.id != expected_signer_id:
        raise ReleaseError(
            errors.SIGNER_MISMATCH,
            "file is named for %s but carries %s's payment code" % (expected_signer_id, signer.id),
        )
    if armor.address != signer.notification_address:
        raise ReleaseError(
            errors.ADDRESS_MISMATCH,
            "Address %s isn't %s's pinned mainnet notification address" % (armor.address, signer.id),
        )
    recovered = recover_address(armor.signed_text, armor.signature)
    if recovered != signer.notification_address:
        raise ReleaseError(errors.BAD_SIGNATURE, "signature doesn't verify for %s" % signer.notification_address)
    return SignatureResult(signer, layout.name, armor.signature[0], recovered)


def format_armor(signed_text, address, signature):
    return "\n".join(
        [
            BEGIN_MESSAGE,
            signed_text,
            BEGIN_SIGNATURE,
            VERSION_LINE,
            ADDRESS_PREFIX + address,
            "",
            base64.b64encode(signature).decode(),
            END_SIGNATURE,
        ]
    ) + "\n"


def sign_for_tests(secret, text):
    """Recoverable compact signature over text. Throwaway test keys only."""
    recid, r, s = secp256k1.sign_recoverable(secret, message_hash(text))
    return bytes([31 + recid]) + r.to_bytes(32, "big") + s.to_bytes(32, "big")
