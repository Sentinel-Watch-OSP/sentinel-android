"""Throwaway signers, a synthetic APK and helpers for tests and vectors.

TEST ONLY. The seeds below are derived from public strings so anyone can
reproduce the vectors. They are throwaway keys: never send funds to them
and never use them for a real release.
"""

import hashlib
import io
import os
import struct
import sys
import zipfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from sentinel_release import bip47, layouts, signedmsg  # noqa: E402

TOOL_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(os.path.dirname(TOOL_DIR))
VECTORS_DIR = os.path.join(REPO_ROOT, "test-vectors", "release-signing")


def throwaway_seed(label):
    return hashlib.sha256(("sentinel-release throwaway test signer %s (test only, never use for funds)" % label).encode()).digest()


class TestSigner:
    def __init__(self, signer_id, name, label):
        self.id = signer_id
        self.name = name
        self.seed = throwaway_seed(label)
        self.payment_code = bip47.payment_code_from_seed(self.seed)
        self.notification_address = bip47.notification_address(self.payment_code)
        self.testnet_address = bip47.notification_address(self.payment_code, bip47.TESTNET_P2PKH)

    def secret(self, index=0):
        return bip47.child_secret_from_seed(self.seed, index)

    def address(self, index=0):
        from sentinel_release import secp256k1
        return bip47.p2pkh_address(secp256k1.serialize(secp256k1.point_mul(self.secret(index))))

    def entry(self):
        return {"id": self.id, "name": self.name, "paymentCode": self.payment_code, "notificationAddress": self.notification_address}


ALICE = TestSigner("alice", "Alice (test)", "A")
BOB = TestSigner("bob", "Bob (test)", "B")
CAROL = TestSigner("carol", "Carol (test)", "C")
DAVE = TestSigner("dave", "Dave (test, not listed)", "D")
LISTED = (ALICE, BOB, CAROL)


def signer_list_json():
    return {"format": 1, "network": "mainnet", "threshold": 2, "signers": [s.entry() for s in LISTED]}


def sign_text(signer, signed_text, address=None, key_index=0, header=None):
    """Armored signature file (bytes) over signed_text."""
    sig = signedmsg.sign_for_tests(signer.secret(key_index), signed_text)
    if header is not None:
        sig = bytes([header]) + sig[1:]
    return signedmsg.format_armor(signed_text, address or signer.notification_address, sig).encode("utf-8")


def sign_document(signer, document, layout="mobile", **kw):
    return sign_text(signer, layouts.wrap(layout, document, signer.payment_code), **kw)


# --- synthetic APK -------------------------------------------------------

TEST_CERT = b"0\x82sentinel-release throwaway test certificate (not a real X.509 cert)"
OTHER_CERT = b"0\x82sentinel-release a different throwaway certificate"
TEST_CERT_SHA256 = hashlib.sha256(TEST_CERT).hexdigest()
OTHER_CERT_SHA256 = hashlib.sha256(OTHER_CERT).hexdigest()


def _string_pool(strings):
    data = b""
    offsets = []
    for s in strings:
        offsets.append(len(data))
        enc = s.encode("utf-16-le")
        data += struct.pack("<H", len(s)) + enc + b"\0\0"
    while len(data) % 4:
        data += b"\0"
    header_size = 28
    strings_start = header_size + 4 * len(strings)
    size = strings_start + len(data)
    return struct.pack("<HHIIIIII", 0x0001, header_size, size, len(strings), 0, 0, strings_start, 0) + struct.pack("<%dI" % len(strings), *offsets) + data


def build_manifest(package, version_code):
    strings = ["versionCode", "package", "manifest", "http://schemas.android.com/apk/res/android", package]
    pool = _string_pool(strings)
    resmap = struct.pack("<HHII", 0x0180, 8, 12, 0x0101021B)
    attrs = struct.pack("<iiiHBBI", 3, 0, -1, 8, 0, 0x10, version_code)
    attrs += struct.pack("<iiiHBBI", -1, 1, 4, 8, 0, 0x03, 4)
    ext = struct.pack("<iiHHHHHH", -1, 2, 20, 20, 2, 0, 0, 0)
    start = struct.pack("<HHIIi", 0x0102, 16, 16 + len(ext) + len(attrs), 1, -1) + ext + attrs
    end = struct.pack("<HHIIiii", 0x0103, 16, 24, 1, -1, -1, 2)
    body = pool + resmap + start + end
    return struct.pack("<HHI", 0x0003, 8, 8 + len(body)) + body


def _lp(b):
    return struct.pack("<I", len(b)) + b


def _signing_block(cert, block_id=0x7109871A):
    signed_data = _lp(b"") + _lp(_lp(cert)) + _lp(b"")
    signer = _lp(signed_data) + _lp(b"") + _lp(b"throwaway public key")
    value = _lp(_lp(signer))
    pairs = struct.pack("<QI", 4 + len(value), block_id) + value
    size = len(pairs) + 8 + 16
    return struct.pack("<Q", size) + pairs + struct.pack("<Q", size) + b"APK Sig Block 42"


V2 = 0x7109871A
V3 = 0xF05368C0
V31 = 0x1B93AD61


def _v3_signer(cert, min_sdk, max_sdk, attrs):
    attr_bytes = b"".join(_lp(struct.pack("<I", attr_id) + value) for attr_id, value in attrs)
    signed_data = _lp(b"") + _lp(_lp(cert)) + struct.pack("<II", min_sdk, max_sdk) + _lp(attr_bytes)
    return _lp(signed_data) + struct.pack("<II", min_sdk, max_sdk) + _lp(b"") + _lp(b"throwaway public key")


def signing_block_of(blocks):
    """An APK Signing Block from (block id, [signer]) pairs. A v2 signer is a
    certificate; a v3 or v3.1 signer is (certificate, minSdk, maxSdk, [(attribute id, value)])."""
    pairs = b""
    for block_id, signers in blocks:
        if block_id == V2:
            raw = [_lp(_lp(b"") + _lp(_lp(cert)) + _lp(b"")) + _lp(b"") + _lp(b"throwaway public key") for cert in signers]
        else:
            raw = [_v3_signer(*signer) for signer in signers]
        value = _lp(b"".join(_lp(r) for r in raw))
        pairs += struct.pack("<QI", 4 + len(value), block_id) + value
    size = len(pairs) + 8 + 16
    return struct.pack("<Q", size) + pairs + struct.pack("<Q", size) + b"APK Sig Block 42"


def build_apk(package="com.samourai.sentinel", version_code=60100000, cert=TEST_CERT, filler=b"", blocks=None):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        for name, data in (("AndroidManifest.xml", build_manifest(package, version_code)), ("classes.dex", b"dex\n035\0" + filler)):
            info = zipfile.ZipInfo(name, date_time=(2027, 1, 1, 0, 0, 0))
            z.writestr(info, data)
    data = buf.getvalue()
    eocd = data.rfind(b"PK\x05\x06")
    (cd_offset,) = struct.unpack_from("<I", data, eocd + 16)
    block = _signing_block(cert) if blocks is None else signing_block_of(blocks)
    new_eocd = data[eocd:eocd + 16] + struct.pack("<I", cd_offset + len(block)) + data[eocd + 20:]
    return data[:cd_offset] + block + data[cd_offset:eocd] + new_eocd


def build_source_zip(tag="v6.1.0", files=None):
    files = files or {"README.md": b"Sentinel (test source)\n"}
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        for name in sorted(files):
            info = zipfile.ZipInfo("sentinel-android-%s/%s" % (tag, name), date_time=(2027, 1, 1, 0, 0, 0))
            info.external_attr = 0o100644 << 16
            z.writestr(info, files[name])
    return buf.getvalue()
