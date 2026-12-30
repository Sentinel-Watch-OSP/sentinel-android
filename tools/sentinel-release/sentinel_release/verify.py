"""Release verification with the in-app updater's rules (spec 4.4 and 8.3).

SIGNED_DOCUMENTS is the one place that says which texts need the
threshold. Under the current proposal that's the notice and MESSAGE.txt.
"""

import datetime
import hashlib
import os
import shutil
import subprocess
import lzma
import zipfile
import zlib

from . import apk, errors, pins, signedmsg, sums
from .documents import common, message, notice
from .errors import ReleaseError

SIGNED_DOCUMENTS = (
    ("notice", notice.FILE_NAME, notice.SIGNATURE_PREFIX),
    ("message", message.FILE_NAME, message.SIGNATURE_PREFIX),
)


def signature_file_name(prefix, signer_id):
    return "%s.%s.txt" % (prefix, signer_id)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


class Report:
    def __init__(self):
        self.signatures = {}  # document -> list of dicts
        self.thresholds = {}  # document -> {"valid": n, "needed": n, "met": bool}
        self.checks = []
        self.warnings = []

    def threshold_met(self):
        """True only if every signed document was checked and has the threshold."""
        return (all(doc in self.thresholds for doc, _, _ in SIGNED_DOCUMENTS)
                and all(t["met"] for t in self.thresholds.values()))

    def as_dict(self, ok, error=None):
        out = {"ok": ok, "signatures": self.signatures, "thresholds": self.thresholds,
               "checks": self.checks, "warnings": self.warnings}
        if error is not None:
            out["error"] = {"code": error.code, "message": error.message}
        return out


def check_signatures(files, doc_key, doc_name, prefix, document_text, signer_list, report, require_threshold=True):
    """Verify each pinned signer's file (fetched by fixed name). Returns the
    set of signer ids with a valid signature. A missing file means that
    signer hasn't signed; a present but invalid file is recorded and skipped."""
    results = []
    valid = set()
    for signer in signer_list.signers:
        name = signature_file_name(prefix, signer.id)
        data = files.get(name)
        if data is None:
            results.append({"file": name, "signer": signer.id, "status": "missing"})
            continue
        try:
            res = signedmsg.verify_signature_file(data, document_text, signer_list, expected_signer_id=signer.id)
        except ReleaseError as exc:
            results.append({"file": name, "signer": signer.id, "status": "invalid", "error": exc.code, "message": exc.message})
            continue
        if res.signer.id in valid:
            results.append({"file": name, "signer": signer.id, "status": "duplicate"})
            continue
        valid.add(res.signer.id)
        results.append({"file": name, "signer": res.signer.id, "name": res.signer.name, "status": "valid",
                        "layout": res.layout, "header": res.header, "address": res.address})
    report.signatures[doc_key] = results
    report.thresholds[doc_key] = {"valid": len(valid), "needed": signer_list.threshold,
                                  "met": len(valid) >= signer_list.threshold}
    if require_threshold and len(valid) < signer_list.threshold:
        raise ReleaseError(
            errors.THRESHOLD,
            "%s has valid signatures from %d different pinned payment codes; %d needed" % (doc_name, len(valid), signer_list.threshold),
        )
    return valid


def verify_signed_files(files, signer_list, now=None, min_issued=None, min_version=None, installed_version=None,
                        repo=pins.REPO, channel=pins.CHANNEL, expected_cert=pins.APK_CERT_SHA256,
                        require_threshold=True, report=None):
    """The checks that only need the small signed files, in the app's order.

    files maps file name -> bytes. Returns (notice, message, sums entries).
    """
    report = report or Report()
    now = now or datetime.datetime.now(datetime.timezone.utc)
    for _, name, _ in SIGNED_DOCUMENTS:
        if name not in files:
            raise ReleaseError(errors.MISSING_FILE, "%s is missing" % name)
    if sums.FILE_NAME not in files:
        raise ReleaseError(errors.MISSING_FILE, "SHA256SUMS is missing")

    # 1. The notice: format, then signatures from distinct pinned codes.
    note = notice.parse(files[notice.FILE_NAME])
    note_text = files[notice.FILE_NAME].decode("utf-8")
    check_signatures(files, "notice", notice.FILE_NAME, notice.SIGNATURE_PREFIX, note_text, signer_list, report, require_threshold)
    # 2. The notice fields.
    if note.repo != repo:
        raise ReleaseError(errors.REPO, "notice Repo is %s, expected %s" % (note.repo, repo))
    if note.channel != channel:
        raise ReleaseError(errors.CHANNEL, "notice Channel is %s, expected %s" % (note.channel, channel))
    if note.issued > now:
        raise ReleaseError(errors.NOT_YET_VALID, "notice Issued is in the future")
    if now >= note.expires:
        raise ReleaseError(errors.EXPIRED, "notice expired at %s" % note.fields["Expires"])
    if min_issued is not None and note.issued < min_issued:
        raise ReleaseError(errors.ISSUED_OLDER, "notice Issued is older than one already accepted")
    if min_version is not None and common.parse_version(note.version) < common.parse_version(min_version):
        raise ReleaseError(errors.VERSION_LOWER, "notice version %s is lower than %s" % (note.version, min_version))
    if installed_version is not None and common.parse_version(note.version) <= common.parse_version(installed_version):
        raise ReleaseError(errors.VERSION_NOT_NEWER, "notice version %s isn't above installed %s" % (note.version, installed_version))
    report.checks.append("notice fields")
    # 3. MESSAGE.txt by hash, then its own signatures.
    if sha256(files[message.FILE_NAME]) != note.message_sha256:
        raise ReleaseError(errors.MESSAGE_HASH, "MESSAGE.txt doesn't match SHA256(MESSAGE.txt) in the notice")
    msg = message.parse(files[message.FILE_NAME])
    msg_text = files[message.FILE_NAME].decode("utf-8")
    check_signatures(files, "message", message.FILE_NAME, message.SIGNATURE_PREFIX, msg_text, signer_list, report, require_threshold)
    # 4. Notice and MESSAGE.txt agree.
    for field in ("repo", "version", "tag", "commit"):
        if getattr(note, field) != getattr(msg, field):
            raise ReleaseError(errors.CHAIN_MISMATCH, "notice and MESSAGE.txt disagree on %s" % field)
    report.checks.append("notice -> MESSAGE.txt")
    # 5. SHA256SUMS.
    if sha256(files[sums.FILE_NAME]) != msg.sums_sha256:
        raise ReleaseError(errors.SUMS_HASH, "SHA256SUMS doesn't match SHA256(SHA256SUMS) in MESSAGE.txt")
    entries = sums.parse(files[sums.FILE_NAME])
    apk_name = sums.apk_entry(entries)
    if apk_name != note.apk_file:
        raise ReleaseError(errors.CHAIN_MISMATCH, "SHA256SUMS lists %s, the notice names %s" % (apk_name, note.apk_file))
    if entries[apk_name] != msg.apk_sha256:
        raise ReleaseError(errors.APK_HASH, "SHA256SUMS APK hash differs from APK SHA256 in MESSAGE.txt")
    if sums.zip_entry(entries) != sums.source_zip_name(msg.tag):
        raise ReleaseError(errors.CHAIN_MISMATCH, "source zip name doesn't match the tag")
    report.checks.append("MESSAGE.txt -> SHA256SUMS")
    # 6. The signing certificate named in MESSAGE.txt.
    if expected_cert is not None and msg.cert_sha256 != expected_cert:
        raise ReleaseError(errors.CERT, "Signing cert SHA256 is %s, expected %s" % (msg.cert_sha256, expected_cert))
    report.checks.append("signing cert pin")
    return note, msg, entries


def _apksigner_certs(path):
    """Every signer certificate SHA-256 digest apksigner prints, in order,
    or None when apksigner isn't on PATH. A rotated APK prints more than
    one (for example one per SDK range), so none of them is skipped."""
    tool = shutil.which("apksigner")
    if not tool:
        return None
    out = subprocess.run([tool, "verify", "--print-certs", path], capture_output=True, text=True)
    if out.returncode != 0:
        raise ReleaseError(errors.APK_FORMAT, "apksigner verify failed: %s" % (out.stderr.strip() or out.stdout.strip()))
    digests = []
    for line in out.stdout.splitlines():
        if "certificate SHA-256 digest:" in line:
            digests.append(line.split(":", 1)[1].strip().lower())
    if not digests:
        raise ReleaseError(errors.APK_FORMAT, "apksigner printed no certificate digest")
    return digests


def verify_assets(release_dir, note, msg, entries, package=pins.PACKAGE, report=None, use_apksigner=True):
    """The checks on the APK and source zip bytes."""
    report = report or Report()
    apks = sorted(n for n in os.listdir(release_dir) if n.lower().endswith(".apk"))
    if len(apks) != 1:
        raise ReleaseError(errors.EXTRA_APK if len(apks) > 1 else errors.MISSING_FILE,
                           "the release must contain exactly one APK, found %d" % len(apks))
    apk_name = sums.apk_entry(entries)
    if apks[0] != apk_name:
        raise ReleaseError(errors.MISSING_FILE, "%s is missing" % apk_name)
    apk_path = os.path.join(release_dir, apk_name)
    if os.path.getsize(apk_path) != note.apk_bytes:
        raise ReleaseError(errors.APK_SIZE, "APK is %d bytes, the notice says %d" % (os.path.getsize(apk_path), note.apk_bytes))
    if sums.sha256_file(apk_path) != entries[apk_name]:
        raise ReleaseError(errors.APK_HASH, "APK doesn't match its SHA256SUMS entry")
    info = apk.read_apk(apk_path)
    if info.package != package:
        raise ReleaseError(errors.APK_PACKAGE, "APK package is %s, expected %s" % (info.package, package))
    if info.version_code != common.version_code(msg.version):
        raise ReleaseError(errors.APK_VERSION_CODE, "APK versionCode %d doesn't match %s" % (info.version_code, msg.version))
    # Rotation first, so a rotated APK is always refused as rotation-unsupported,
    # with or without --metadata-only, whichever certificate MESSAGE.txt names.
    apk.check_no_rotation(info)
    if info.cert_sha256 != msg.cert_sha256:
        raise ReleaseError(errors.CERT, "APK is signed by %s, MESSAGE.txt names %s" % (info.cert_sha256, msg.cert_sha256))
    if use_apksigner:
        certs = _apksigner_certs(apk_path)
        if certs is None:
            raise ReleaseError(errors.APKSIGNER_MISSING,
                               "apksigner isn't on PATH, so the APK's signatures can't be checked; "
                               "install Android build-tools, or use --metadata-only for a check that doesn't verify them")
        if len(set(certs)) > 1:
            raise ReleaseError(errors.ROTATION_UNSUPPORTED,
                               "rotation unsupported: apksigner reports %d different signer certificates (%s)"
                               % (len(set(certs)), ", ".join(sorted(set(certs)))))
        if certs[0] != info.cert_sha256:
            raise ReleaseError(errors.CERT, "apksigner reports a different signer certificate")
        report.checks.append("APK bytes, package, versionCode, cert, apksigner verify")
    else:
        report.checks.append("APK bytes, package, versionCode, cert (metadata only)")
        report.warnings.append("metadata only: the APK's signatures were not checked with apksigner")
    zip_name = sums.zip_entry(entries)
    zip_path = os.path.join(release_dir, zip_name)
    if not os.path.exists(zip_path):
        raise ReleaseError(errors.MISSING_FILE, "%s is missing" % zip_name)
    if sums.sha256_file(zip_path) != entries[zip_name]:
        raise ReleaseError(errors.SOURCE_ZIP, "source zip doesn't match its SHA256SUMS entry")
    report.checks.append("source zip hash")
    return info


def _git(git_dir, *args, binary=False):
    out = subprocess.run(["git", "-C", git_dir] + list(args), capture_output=True)
    if out.returncode != 0:
        raise ReleaseError(errors.TAG_COMMIT, "git %s failed: %s" % (" ".join(args), out.stderr.decode(errors="replace").strip()))
    return out.stdout if binary else out.stdout.decode()


def verify_source(git_dir, msg, zip_path, report=None):
    """--prepare: the tag resolves to Commit, and the zip holds exactly the
    tree at that commit under sentinel-android-<tag>/."""
    report = report or Report()
    resolved = _git(git_dir, "rev-parse", "--verify", "refs/tags/%s^{commit}" % msg.tag).strip()
    if resolved != msg.commit:
        raise ReleaseError(errors.TAG_COMMIT, "tag %s points at %s, MESSAGE.txt says %s" % (msg.tag, resolved, msg.commit))
    algo = hashlib.sha1 if len(msg.commit) == 40 else hashlib.sha256
    tree = {}
    dirs = set()
    for entry in _git(git_dir, "ls-tree", "-r", "-z", "--full-tree", msg.commit, binary=True).split(b"\0"):
        if not entry:
            continue
        meta, path = entry.split(b"\t", 1)
        mode, kind, oid = meta.decode().split()
        name = path.decode("utf-8", "surrogateescape")
        if kind == "blob":
            tree[name] = (mode, oid)
        dirs.update(name.rsplit("/", i)[0] for i in range(1, name.count("/") + 1))
    prefix = "sentinel-android-%s/" % msg.tag
    seen = {}
    names = set()
    try:
        archive = zipfile.ZipFile(zip_path)
    except (zipfile.BadZipFile, zipfile.LargeZipFile, OSError, EOFError, ValueError, NotImplementedError) as exc:
        raise ReleaseError(errors.SOURCE_ZIP, "source zip can't be read: %s" % exc)
    with archive as z:
        comment = z.comment.decode(errors="replace")
        if comment and comment != msg.commit:
            raise ReleaseError(errors.SOURCE_ZIP, "zip comment names commit %s" % comment)
        for info in z.infolist():
            # A repeated path is ambiguous: extractors disagree on which copy
            # wins, so the zip must not hold one, even if the last copy matches.
            # Names are compared without a trailing slash, so a folder entry
            # README.md/ beside the file README.md counts as a repeat too.
            key = info.filename.rstrip("/")
            if key in names:
                raise ReleaseError(errors.SOURCE_ZIP, "zip has more than one entry for %s" % key)
            names.add(key)
            if not info.filename.startswith(prefix):
                raise ReleaseError(errors.SOURCE_ZIP, "zip entry %s is outside %s" % (info.filename, prefix))
            rel = info.filename[len(prefix):]
            if rel and ("\\" in rel or any(part in ("", ".", "..") for part in rel.rstrip("/").split("/"))):
                raise ReleaseError(errors.SOURCE_ZIP, "zip entry %s isn't a plain relative path" % info.filename)
            if info.is_dir():
                # A folder entry must be a folder of the tag's tree, not a file
                # or a folder that isn't there.
                if rel and rel.rstrip("/") not in dirs:
                    raise ReleaseError(errors.SOURCE_ZIP, "zip folder %s isn't a folder in %s" % (info.filename, msg.tag))
                continue
            if rel == "":
                continue
            try:
                data = z.read(info)
            except (zipfile.BadZipFile, OSError, EOFError, ValueError, NotImplementedError,
                    zlib.error, lzma.LZMAError) as exc:
                raise ReleaseError(errors.SOURCE_ZIP, "zip entry %s can't be read: %s" % (info.filename, exc))
            unix = info.external_attr >> 16
            if unix & 0o170000 == 0o120000:
                mode = "120000"
            else:
                mode = "100755" if unix & 0o111 else "100644"
            oid = algo(b"blob %d\0" % len(data) + data).hexdigest()
            seen[rel] = (mode, oid)
    if seen != tree:
        missing = sorted(set(tree) - set(seen))[:3]
        extra = sorted(set(seen) - set(tree))[:3]
        changed = sorted(p for p in set(seen) & set(tree) if seen[p] != tree[p])[:3]
        raise ReleaseError(errors.SOURCE_ZIP, "source zip doesn't match %s (missing %s, extra %s, changed %s)" % (msg.tag, missing, extra, changed))
    report.checks.append("source zip == tree at %s" % msg.tag)


def read_release_dir(release_dir, signer_list):
    files = {}
    names = [notice.FILE_NAME, message.FILE_NAME, sums.FILE_NAME]
    for _, _, prefix in SIGNED_DOCUMENTS:
        names += [signature_file_name(prefix, s.id) for s in signer_list.signers]
    for name in names:
        path = os.path.join(release_dir, name)
        if os.path.exists(path):
            with open(path, "rb") as f:
                files[name] = f.read(64 * 1024 + 1)
    return files
