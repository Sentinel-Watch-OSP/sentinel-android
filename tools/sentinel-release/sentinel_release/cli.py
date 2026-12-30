"""Command line for sentinel-release."""

import argparse
import datetime
import json
import os
import sys

from . import apk, errors, pins, remote, signers, sums, verify
from .documents import common, message, notice
from .errors import ReleaseError


def _now(value):
    if value:
        return notice.parse_time(value, "--now")
    return datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0)


def _write(path, text, force):
    if os.path.exists(path) and not force:
        raise ReleaseError(errors.MISSING_FILE, "%s exists; pass --force to overwrite" % path)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print("wrote %s" % path)


def _read(path):
    with open(path, "rb") as f:
        return f.read()


def cmd_sums(args):
    _write(args.output, sums.build(args.apk, args.source_zip), args.force)


def cmd_message(args):
    entries = sums.parse(_read(args.sums))
    apk_name = os.path.basename(args.apk)
    if entries.get(apk_name) != sums.sha256_file(args.apk):
        raise ReleaseError(errors.APK_HASH, "%s doesn't match its SHA256SUMS entry" % apk_name)
    if common.RC_SUFFIX in args.tag:
        raise ReleaseError(errors.DOCUMENT_FORMAT, "release candidates (%sN) are pre-releases and aren't signed for the stable channel" % common.RC_SUFFIX)
    if args.tag.startswith(common.HISTORICAL_TAG_PREFIX):
        raise ReleaseError(errors.DOCUMENT_FORMAT, "new releases use a lowercase v; tag must be v<major>.<minor>.<patch>")
    version, _ = common.parse_tag(args.tag)
    if sums.zip_entry(entries) != sums.source_zip_name(args.tag):
        raise ReleaseError(errors.CHAIN_MISMATCH, "SHA256SUMS source zip doesn't match the tag")
    info = apk.read_apk(args.apk)
    apk.check_no_rotation(info)
    if info.package != args.package:
        raise ReleaseError(errors.APK_PACKAGE, "APK package is %s, expected %s" % (info.package, args.package))
    if info.version_code != common.version_code(version):
        raise ReleaseError(errors.APK_VERSION_CODE, "APK versionCode %d doesn't match %s" % (info.version_code, args.tag))
    msg = message.build(args.repo, version, args.commit, sums.sha256_file(args.sums), entries[apk_name], info.cert_sha256)
    _write(args.output, msg.render(), args.force)
    print("package %s, versionCode %d, signer cert %s (%s)" % (info.package, info.version_code, info.cert_sha256, info.scheme))


def cmd_notice(args):
    issued = _now(args.issued)
    if args.reissue:
        old = notice.parse(_read(args.reissue))
        new = notice.reissue(old, issued)
    else:
        msg_data = _read(args.message)
        msg = message.parse(msg_data)
        entries = sums.parse(_read(args.sums))
        apk_name = sums.apk_entry(entries)
        apk_path = os.path.join(os.path.dirname(os.path.abspath(args.sums)), apk_name) if not args.apk else args.apk
        if sums.sha256_file(apk_path) != msg.apk_sha256:
            raise ReleaseError(errors.APK_HASH, "%s doesn't match APK SHA256 in MESSAGE.txt" % apk_path)
        with open(args.changelog, encoding="utf-8") as f:
            changelog = f.read().rstrip("\n").split("\n")
        new = notice.build(
            msg.repo, args.channel, msg.version, msg.commit, verify.sha256(msg_data), apk_name,
            os.path.getsize(apk_path), issued, args.security_fix, args.min_supported, args.signer_list, changelog,
            tag=msg.tag,
        )
    _write(args.output, new.render(), args.force)
    print("Issued %s, Expires %s" % (new.fields["Issued"], new.fields["Expires"]))


METADATA_ONLY_OK = "METADATA ONLY: not full verification (the APK's signatures were not checked with apksigner)"
SIGNED_ONLY_OK = "SIGNED FILES ONLY: not full verification (the APK and the source zip were not checked)"
def _prepared_ok(report):
    """The --prepare success line. It says what the signatures showed, because
    --prepare doesn't require the threshold, whether or not it is met."""
    counts = ", ".join("%s %d of %d" % (doc, t["valid"], t["needed"]) for doc, t in report.thresholds.items())
    state = "is met" if report.threshold_met() else "isn't met"
    return ("PREPARED: not verified (--prepare doesn't require the signature threshold, which %s: %s; "
            "run verify without --prepare once the release is signed)" % (state, counts))


def _print_report(report, as_json, ok, error=None, metadata_only=False, signed_only=False, prepared=False):
    # Full verification means the signed files with the signature threshold met,
    # and the APK, including apksigner. --prepare is a rehearsal, not a verification.
    full = bool(ok and not metadata_only and not signed_only and not prepared and report.threshold_met())
    if as_json:
        data = report.as_dict(bool(ok and not prepared), error)
        data["metadataOnly"] = bool(metadata_only)
        data["signedOnly"] = bool(signed_only)
        data["prepared"] = bool(ok and prepared)
        data["thresholdMet"] = report.threshold_met()
        data["fullVerification"] = full
        print(json.dumps(data, indent=2, sort_keys=True))
        return ok and (full or prepared or signed_only or metadata_only)
    for doc, results in report.signatures.items():
        print("%s signatures:" % doc)
        for r in results:
            if r["status"] == "valid":
                print("  ok       %-14s layout=%s header=%d %s" % (r["signer"], r["layout"], r["header"], r["address"]))
            elif r["status"] == "missing":
                print("  missing  %s" % r["signer"])
            else:
                print("  REJECTED %-14s %s: %s" % (r["signer"], r.get("error", r["status"]), r.get("message", "")))
    for c in report.checks:
        print("check: %s" % c)
    for doc, t in report.thresholds.items():
        print("%s threshold: %d of %d needed%s" % (doc, t["valid"], t["needed"], "" if t["met"] else " (not met)"))
    for w in report.warnings:
        print("warning: %s" % w)
    if not ok:
        print("FAILED %s" % error)
    elif prepared:
        print(_prepared_ok(report))
    elif signed_only:
        print(SIGNED_ONLY_OK)
    elif metadata_only:
        print(METADATA_ONLY_OK)
    elif full:
        print("OK")
    else:
        print("FAILED not full verification")
        return False
    return ok


def cmd_verify(args):
    signer_list = signers.load(args.signers)
    report = verify.Report()
    try:
        files = verify.read_release_dir(args.release_dir, signer_list)
        note, msg, entries = verify.verify_signed_files(
            files, signer_list, now=_now(args.now),
            min_issued=notice.parse_time(args.min_issued, "--min-issued") if args.min_issued else None,
            min_version=args.min_version, installed_version=args.installed_version,
            repo=args.repo, channel=args.channel, expected_cert=args.cert,
            require_threshold=not args.prepare, report=report,
        )
        if not args.signed_only:
            verify.verify_assets(args.release_dir, note, msg, entries, package=args.package, report=report,
                                 use_apksigner=not args.metadata_only)
        if args.prepare:
            if not args.git_dir:
                raise ReleaseError(errors.TAG_COMMIT, "--prepare needs --git-dir")
            verify.verify_source(args.git_dir, msg, os.path.join(args.release_dir, sums.zip_entry(entries)), report)
        if args.remote:
            local = {}
            for name in os.listdir(args.release_dir):
                if name in files or name in entries:
                    local[name] = _read(os.path.join(args.release_dir, name))
            for _, _, prefix in verify.SIGNED_DOCUMENTS:
                for s in signer_list.signers:
                    local.setdefault(verify.signature_file_name(prefix, s.id), None)
            notice_files = [notice.FILE_NAME] + [verify.signature_file_name(notice.SIGNATURE_PREFIX, s.id) for s in signer_list.signers]
            caps = {sums.apk_entry(entries): note.apk_bytes, sums.zip_entry(entries): 512 * 1024 * 1024}
            for path, status in remote.compare(args.remote, remote.parse_socks(args.tor_socks), local, msg.tag, notice_files, caps):
                report.checks.append("remote %s: %s" % (path, status))
    except ReleaseError as exc:
        _print_report(report, args.json, False, exc, args.metadata_only, args.signed_only, args.prepare)
        return 1
    except Exception as exc:  # never a traceback: report it as a failed verification
        unexpected = ReleaseError("unexpected-error", "%s: %s" % (type(exc).__name__, exc))
        _print_report(report, args.json, False, unexpected, args.metadata_only, args.signed_only, args.prepare)
        return 1
    shown = _print_report(report, args.json, True, metadata_only=args.metadata_only and not args.signed_only,
                          signed_only=args.signed_only, prepared=args.prepare)
    return 0 if shown else 1


def cmd_signers(args):
    signer_list = signers.load(args.signers)
    print("threshold %d of %d" % (signer_list.threshold, len(signer_list.signers)))
    for s in signer_list.signers:
        print("%-14s %s %s" % (s.id, s.notification_address, s.payment_code))


def build_parser():
    p = argparse.ArgumentParser(prog="sentinel-release", description="Build and verify Sentinel release files. Runs offline; holds no keys.")
    sub = p.add_subparsers(dest="command", required=True)

    s = sub.add_parser("sums", help="write SHA256SUMS for the APK and the source zip")
    s.add_argument("--apk", required=True)
    s.add_argument("--source-zip", required=True)
    s.add_argument("-o", "--output", default="SHA256SUMS")
    s.add_argument("--force", action="store_true")
    s.set_defaults(func=cmd_sums)

    m = sub.add_parser("message", help="write MESSAGE.txt (spec 7.1)")
    m.add_argument("--apk", required=True)
    m.add_argument("--sums", default="SHA256SUMS")
    m.add_argument("--tag", required=True, help="for example v6.1.0")
    m.add_argument("--commit", required=True, help="full commit hash the tag points at")
    m.add_argument("--repo", default=pins.REPO)
    m.add_argument("--package", default=pins.PACKAGE)
    m.add_argument("-o", "--output", default=message.FILE_NAME)
    m.add_argument("--force", action="store_true")
    m.set_defaults(func=cmd_message)

    n = sub.add_parser("notice", help="write UPDATE-NOTICE.txt (spec 7.2)")
    n.add_argument("--message", default=message.FILE_NAME)
    n.add_argument("--sums", default="SHA256SUMS")
    n.add_argument("--apk", help="defaults to the APK named in SHA256SUMS, next to it")
    n.add_argument("--changelog", help="file of '- ' lines")
    n.add_argument("--channel", default=pins.CHANNEL, choices=notice.CHANNELS)
    n.add_argument("--security-fix", default="no", choices=("yes", "no"))
    n.add_argument("--min-supported", default="6.0.0")
    n.add_argument("--signer-list", default="unchanged", choices=("unchanged", "changed"))
    n.add_argument("--issued", help="UTC, YYYY-MM-DDTHH:MM:SSZ (default: now)")
    n.add_argument("--reissue", metavar="OLD_NOTICE", help="heartbeat: keep everything but the dates")
    n.add_argument("-o", "--output", default=notice.FILE_NAME)
    n.add_argument("--force", action="store_true")
    n.set_defaults(func=cmd_notice)

    v = sub.add_parser("verify", help="verify a release directory with the app's rules")
    v.add_argument("release_dir")
    v.add_argument("--signers", help="signer list (default: docs/release-signers.md)")
    v.add_argument("--prepare", action="store_true", help="before signing: skip the threshold, check the source zip against the tag. "
                        "Reported as PREPARED, never as OK or full verification")
    v.add_argument("--git-dir", help="repository to check the tag and source zip against (--prepare)")
    v.add_argument("--signed-only", action="store_true", help="check only the signed files and SHA256SUMS. Never reported as OK; not full verification")
    v.add_argument("--remote", metavar="ONION_URL", help="also compare with the onion mirror over Tor")
    v.add_argument("--tor-socks", default="127.0.0.1:9050")
    v.add_argument("--now", help="UTC time to check expiry against (default: now)")
    v.add_argument("--min-issued", help="reject a notice issued before this UTC time")
    v.add_argument("--min-version", help="reject a release below this version")
    v.add_argument("--installed-version", help="require a release above this version")
    v.add_argument("--repo", default=pins.REPO)
    v.add_argument("--channel", default=pins.CHANNEL)
    v.add_argument("--package", default=pins.PACKAGE)
    v.add_argument("--cert", default=pins.APK_CERT_SHA256, help="expected APK signing cert SHA-256")
    v.add_argument("--metadata-only", action="store_true",
                   help="skip apksigner: check the APK's metadata only. Never reported as OK; not full verification")
    v.add_argument("--json", action="store_true")
    v.set_defaults(func=cmd_verify)

    g = sub.add_parser("signers", help="check and print the pinned signer list")
    g.add_argument("--signers")
    g.set_defaults(func=cmd_signers)
    return p


def main(argv=None):
    args = build_parser().parse_args(argv)
    if args.command == "notice" and not args.reissue and not args.changelog:
        print("error: notice needs --changelog (or --reissue)", file=sys.stderr)
        return 2
    try:
        return args.func(args) or 0
    except ReleaseError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1
