"""Read the package name, versionCode and signing certificate from an APK.

This reads the binary AndroidManifest.xml and the APK Signing Block: the
v2, v3 and v3.1 blocks. It does not check the APK's signatures
cryptographically; apksigner does that, and verify runs it when it's on
PATH.

Key rotation is unsupported. An APK counts as rotated when its v2, v3 and
v3.1 blocks don't all name one and the same signer certificate (every
signer in every block is compared), or when a v3 or v3.1 signer carries a
proof-of-rotation lineage or a rotation minimum SDK attribute. apksigner
puts a rotated signer in v3.1 by default and keeps the old one in v2 and
v3, so reading v2 and v3 alone misses the default layout.
"""

import hashlib
import struct
import zipfile

from . import errors
from .errors import ReleaseError

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A
V3_BLOCK_ID = 0xF05368C0
V31_BLOCK_ID = 0x1B93AD61
# Additional attributes in v3 and v3.1 signed data that only a rotated
# signing setup writes.
PROOF_OF_ROTATION_ATTR_ID = 0x3BA06F8C
ROTATION_MIN_SDK_VERSION_ATTR_ID = 0x559F8B02
ROTATION_ATTRS = {
    PROOF_OF_ROTATION_ATTR_ID: "a proof-of-rotation lineage",
    ROTATION_MIN_SDK_VERSION_ATTR_ID: "a rotation minimum SDK version",
}
SCHEMES = (("v2", V2_BLOCK_ID), ("v3", V3_BLOCK_ID), ("v3.1", V31_BLOCK_ID))

RES_STRING_POOL = 0x0001
RES_XML = 0x0003
RES_XML_START_ELEMENT = 0x0102
RES_XML_RESOURCE_MAP = 0x0180
ATTR_VERSION_CODE = 0x0101021B
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11
UTF8_FLAG = 0x100


class ApkInfo:
    def __init__(self, package, version_code, cert_sha256, scheme, v2_cert_sha256=None, signers=None, rotation=None):
        self.package = package
        self.version_code = version_code
        self.cert_sha256 = cert_sha256
        self.scheme = scheme
        self.v2_cert_sha256 = v2_cert_sha256
        # scheme -> list of signer certificate SHA-256 digests, one per signer.
        self.signers = signers or {}
        # None, or why the APK counts as rotated.
        self.rotation = rotation

    @property
    def cert_digests(self):
        """Every signer certificate digest in every block, distinct, sorted."""
        return sorted({d for digests in self.signers.values() for d in digests})


def check_no_rotation(info):
    """Refuse a rotated APK, whatever else matches."""
    if info.rotation:
        raise ReleaseError(errors.ROTATION_UNSUPPORTED, "rotation unsupported: %s" % info.rotation)


def _fail(msg):
    raise ReleaseError(errors.APK_FORMAT, msg)


def _string_pool(buf, off):
    _, header_size, size = struct.unpack_from("<HHI", buf, off)
    count, _styles, flags, strings_start, _ = struct.unpack_from("<IIIII", buf, off + 8)
    offsets = struct.unpack_from("<%dI" % count, buf, off + header_size)
    base = off + strings_start
    utf8 = bool(flags & UTF8_FLAG)
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            n = buf[p]
            p += 2 if n & 0x80 else 1
            n = buf[p]
            if n & 0x80:
                n = ((n & 0x7F) << 8) | buf[p + 1]
                p += 2
            else:
                p += 1
            out.append(buf[p:p + n].decode("utf-8"))
        else:
            (n,) = struct.unpack_from("<H", buf, p)
            p += 2
            if n & 0x8000:
                (low,) = struct.unpack_from("<H", buf, p)
                n = ((n & 0x7FFF) << 16) | low
                p += 2
            out.append(buf[p:p + 2 * n].decode("utf-16-le"))
    return out


def parse_manifest(buf):
    """Return (package, versionCode) from a binary AndroidManifest.xml."""
    try:
        kind, header_size, total = struct.unpack_from("<HHI", buf, 0)
        if kind != RES_XML:
            _fail("AndroidManifest.xml isn't binary XML")
        strings, res_ids = [], []
        off = header_size
        while off < min(total, len(buf)):
            ctype, chead, csize = struct.unpack_from("<HHI", buf, off)
            if csize < 8:
                _fail("bad chunk size in AndroidManifest.xml")
            if ctype == RES_STRING_POOL:
                strings = _string_pool(buf, off)
            elif ctype == RES_XML_RESOURCE_MAP:
                res_ids = list(struct.unpack_from("<%dI" % ((csize - chead) // 4), buf, off + chead))
            elif ctype == RES_XML_START_ELEMENT:
                ext = off + chead
                _ns, name, attr_start, attr_size, attr_count = struct.unpack_from("<iiHHH", buf, ext)
                if strings[name] == "manifest":
                    package = version_code = None
                    for i in range(attr_count):
                        a = ext + attr_start + i * attr_size
                        ans, aname, raw, _vsize, _res0, dtype, data = struct.unpack_from("<iiiHBBI", buf, a)
                        res_id = res_ids[aname] if 0 <= aname < len(res_ids) else None
                        label = strings[aname] if 0 <= aname < len(strings) else ""
                        if label == "package" and ans == -1:
                            package = strings[raw] if raw >= 0 else (strings[data] if dtype == TYPE_STRING else None)
                        elif res_id == ATTR_VERSION_CODE or (label == "versionCode" and ans != -1):
                            if dtype not in (TYPE_INT_DEC, TYPE_INT_HEX):
                                _fail("versionCode isn't an integer")
                            version_code = data
                    if package is None or version_code is None:
                        _fail("manifest has no package or versionCode")
                    return package, version_code
            off += csize
    except (struct.error, IndexError, UnicodeDecodeError):
        _fail("malformed AndroidManifest.xml")
    _fail("no <manifest> element")


def _lp(buf, off):
    """Length-prefixed (uint32) slice: returns (bytes, next offset)."""
    (n,) = struct.unpack_from("<I", buf, off)
    end = off + 4 + n
    if end > len(buf):
        raise struct.error("length prefix runs past the end")
    return buf[off + 4:end], end


def _seq(buf):
    items, off = [], 0
    while off < len(buf):
        item, off = _lp(buf, off)
        items.append(item)
    return items


def signing_block(data):
    """Return {block id: value} from the APK Signing Block."""
    eocd = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
    if eocd < 0:
        _fail("not a zip file")
    (cd_offset,) = struct.unpack_from("<I", data, eocd + 16)
    if cd_offset < 32 or data[cd_offset - 16:cd_offset] != APK_SIG_BLOCK_MAGIC:
        _fail("no APK Signing Block (v2/v3 signature required)")
    (size,) = struct.unpack_from("<Q", data, cd_offset - 24)
    start = cd_offset - size - 8
    if start < 0 or struct.unpack_from("<Q", data, start)[0] != size:
        _fail("corrupt APK Signing Block")
    pairs, off, end = {}, start + 8, cd_offset - 24
    while off < end:
        (plen,) = struct.unpack_from("<Q", data, off)
        (pid,) = struct.unpack_from("<I", data, off + 8)
        # apksigner and Android use the first pair with an ID, this reader
        # would keep the last, so a repeated ID is refused rather than read
        # differently from them.
        if pid in pairs:
            _fail("APK Signing Block repeats block ID 0x%08x" % pid)
        pairs[pid] = data[off + 12:off + 8 + plen]
        off += 8 + plen
    return pairs


class _Signer:
    def __init__(self, cert_sha256, rotation_attrs):
        self.cert_sha256 = cert_sha256
        self.rotation_attrs = rotation_attrs


def _signers(block, scheme):
    """Each signer's certificate digest (the first certificate, which is the
    signer's own) and any rotation attributes in its signed data."""
    signers = _seq(_lp(block, 0)[0])
    if not signers:
        _fail("APK %s block has no signer" % scheme)
    if scheme == "v2" and len(signers) != 1:
        _fail("APK must have exactly one signer, has %d" % len(signers))
    out = []
    for raw in signers:
        signed_data, _ = _lp(raw, 0)
        _digests, off = _lp(signed_data, 0)
        certs_seq, off = _lp(signed_data, off)
        certs = _seq(certs_seq)
        if not certs:
            _fail("APK signer has no certificate")
        attrs = []
        if scheme != "v2" and off < len(signed_data):
            # v3 and v3.1: minSdkVersion, maxSdkVersion, then the additional attributes.
            struct.unpack_from("<II", signed_data, off)
            for attr in _seq(_lp(signed_data, off + 8)[0]):
                (attr_id,) = struct.unpack_from("<I", attr, 0)
                if attr_id in ROTATION_ATTRS:
                    attrs.append(ROTATION_ATTRS[attr_id])
        out.append(_Signer(hashlib.sha256(certs[0]).hexdigest(), attrs))
    return out


def _rotation(signers):
    """Why the APK counts as rotated, or None."""
    digests = {s.cert_sha256 for found in signers.values() for s in found}
    if len(digests) > 1:
        parts = ["%s %s" % (scheme, "/".join(s.cert_sha256 for s in found)) for scheme, found in signers.items()]
        return "the APK's signer certificates differ across its signature blocks (%s)" % ", ".join(parts)
    for scheme, found in signers.items():
        for s in found:
            if s.rotation_attrs:
                return "the APK's %s signer carries %s" % (scheme, s.rotation_attrs[0])
    return None


def read_apk(path):
    with open(path, "rb") as f:
        data = f.read()
    try:
        pairs = signing_block(data)
        found = {}
        for scheme, block_id in SCHEMES:
            if block_id in pairs:
                found[scheme] = _signers(pairs[block_id], scheme)
    except struct.error:
        _fail("corrupt APK Signing Block")
    if "v2" not in found and "v3" not in found:
        _fail("APK has no v2 or v3 signature")
    try:
        with zipfile.ZipFile(path) as z:
            manifest = z.read("AndroidManifest.xml")
    except (zipfile.BadZipFile, KeyError):
        _fail("APK has no AndroidManifest.xml")
    package, version_code = parse_manifest(manifest)
    scheme = "v3" if "v3" in found else "v2"
    cert = found[scheme][0].cert_sha256
    v2 = found["v2"][0].cert_sha256 if "v2" in found else None
    digests = {k: [s.cert_sha256 for s in v] for k, v in found.items()}
    return ApkInfo(package, version_code, cert, scheme, v2, digests, _rotation(found))
