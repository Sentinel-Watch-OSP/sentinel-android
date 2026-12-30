"""End to end: build a release with the commands, sign with throwaway keys,
verify it, then break it in the ways the tool must catch."""

import contextlib
import io
import json
import os
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest

import fixtures
from fixtures import ALICE, BOB, CAROL
from sentinel_release import cli, remote, verify
from sentinel_release.errors import ReleaseError

TAG = "v6.1.0"
APK = "Sentinel_v6.1.0_production.apk"
ZIP = "sentinel-android-v6.1.0-source.zip"
ONION = "http://" + "a" * 56 + ".onion"


def git(cwd, *args):
    env = dict(os.environ, GIT_AUTHOR_NAME="Test", GIT_AUTHOR_EMAIL="test@example.invalid",
               GIT_COMMITTER_NAME="Test", GIT_COMMITTER_EMAIL="test@example.invalid",
               GIT_AUTHOR_DATE="2027-01-01T00:00:00Z", GIT_COMMITTER_DATE="2027-01-01T00:00:00Z")
    return subprocess.run(["git", "-C", cwd] + list(args), check=True, capture_output=True, env=env).stdout.decode().strip()


def run(*argv):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = cli.main(list(argv))
    return code, out.getvalue() + err.getvalue()


class EndToEndTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        self.repo = os.path.join(self.tmp, "repo")
        os.makedirs(os.path.join(self.repo, "scripts"))
        with open(os.path.join(self.repo, "README.md"), "w") as f:
            f.write("Sentinel test source\n")
        with open(os.path.join(self.repo, "scripts", "run.sh"), "w") as f:
            f.write("#!/bin/sh\necho hi\n")
        os.chmod(os.path.join(self.repo, "scripts", "run.sh"), 0o755)
        git(self.tmp, "init", "-q", "repo")
        git(self.repo, "add", ".")
        git(self.repo, "commit", "-q", "-m", "release")
        git(self.repo, "tag", TAG)
        self.commit = git(self.repo, "rev-parse", "HEAD")
        self.rel = os.path.join(self.tmp, "release")
        os.makedirs(self.rel)
        git(self.repo, "archive", "--format=zip", "--prefix=sentinel-android-%s/" % TAG, "-o", os.path.join(self.rel, ZIP), TAG)
        with open(os.path.join(self.rel, APK), "wb") as f:
            f.write(fixtures.build_apk())
        self.signers_path = os.path.join(self.tmp, "signers.json")
        with open(self.signers_path, "w") as f:
            json.dump(fixtures.signer_list_json(), f)
        changelog = os.path.join(self.tmp, "changelog.txt")
        with open(changelog, "w") as f:
            f.write("- In-app updates\n- Fixes\n")
        p = lambda n: os.path.join(self.rel, n)  # noqa: E731
        self.assertEqual(run("sums", "--apk", p(APK), "--source-zip", p(ZIP), "-o", p("SHA256SUMS"))[0], 0)
        self.assertEqual(run("message", "--apk", p(APK), "--sums", p("SHA256SUMS"), "--tag", TAG, "--commit", self.commit, "-o", p("MESSAGE.txt"))[0], 0)
        code, out = run("notice", "--message", p("MESSAGE.txt"), "--sums", p("SHA256SUMS"), "--changelog", changelog,
                        "--issued", "2027-01-15T12:00:00Z", "-o", p("UPDATE-NOTICE.txt"))
        self.assertEqual(code, 0, out)

    def p(self, name):
        return os.path.join(self.rel, name)

    def read(self, name):
        with open(self.p(name), "rb") as f:
            return f.read()

    def put(self, name, data):
        with open(self.p(name), "wb") as f:
            f.write(data)

    def sign(self, who=(ALICE, BOB), layout="mobile"):
        for s in who:
            for prefix, doc in (("UPDATE-NOTICE-BIP47-SIGNATURE", "UPDATE-NOTICE.txt"), ("RELEASE-BIP47-SIGNATURE", "MESSAGE.txt")):
                self.put("%s.%s.txt" % (prefix, s.id), fixtures.sign_document(s, self.read(doc).decode(), layout))

    def verify(self, *extra):
        return run("verify", self.rel, "--signers", self.signers_path, "--cert", fixtures.TEST_CERT_SHA256,
                   "--now", "2027-02-01T00:00:00Z", "--metadata-only", *extra)

    def assertFails(self, code_name, *extra):
        code, out = self.verify(*extra)
        self.assertEqual(code, 1, out)
        self.assertIn("FAILED " + code_name + ":", out)

    def test_built_files(self):
        self.assertEqual(self.read("MESSAGE.txt").split(b"\n")[4], b"Commit: " + self.commit.encode())
        self.assertIn(b"Expires: 2027-07-14T12:00:00Z", self.read("UPDATE-NOTICE.txt"))
        self.assertIn(b"APK bytes: %d" % len(self.read(APK)), self.read("UPDATE-NOTICE.txt"))
        self.assertEqual(subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=self.rel, capture_output=True).returncode, 0)

    def test_prepare_before_signing_then_verify(self):
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 0, out)
        self.assertIn("source zip == tree at v6.1.0", out)
        lines = [l.strip() for l in out.splitlines()]
        self.assertNotIn("OK", lines)
        self.assertTrue(lines[-1].startswith("PREPARED: not verified"), out)
        self.assertIn("notice threshold: 0 of 2 needed (not met)", lines)
        self.assertFails("threshold")
        self.sign()
        code, out = self.verify()
        self.assertEqual(code, 0, out)
        self.assertIn("layout=mobile", out)

    def test_prepare_line_says_whether_the_threshold_is_met(self):
        lines_for = {}
        for signed in (False, True):
            if signed:
                self.sign()
            code, out = self.verify("--prepare", "--git-dir", self.repo)
            self.assertEqual(code, 0, out)
            lines_for[signed] = out.splitlines()[-1]
        self.assertNotIn("was not checked", lines_for[False] + lines_for[True])
        self.assertEqual(lines_for[False], "PREPARED: not verified (--prepare doesn't require the signature threshold, "
                                          "which isn't met: notice 0 of 2, message 0 of 2; "
                                          "run verify without --prepare once the release is signed)")
        self.assertEqual(lines_for[True], "PREPARED: not verified (--prepare doesn't require the signature threshold, "
                                          "which is met: notice 2 of 2, message 2 of 2; "
                                          "run verify without --prepare once the release is signed)")

    def test_prepare_is_never_reported_as_ok_or_full_verification(self):
        # The same apksigner-free run without --metadata-only, so only --prepare
        # stands between it and a full verification.
        self.fake_apksigner(fixtures.TEST_CERT_SHA256)
        base = ("verify", self.rel, "--signers", self.signers_path, "--cert", fixtures.TEST_CERT_SHA256,
                "--now", "2027-02-01T00:00:00Z", "--prepare", "--git-dir", self.repo)
        for signed in (False, True):
            if signed:
                self.sign()
            with self.subTest(signed=signed):
                code, out = run(*base, "--json")
                self.assertEqual(code, 0, out)
                report = json.loads(out)
                self.assertFalse(report["ok"])
                self.assertTrue(report["prepared"])
                self.assertFalse(report["fullVerification"])
                self.assertEqual(report["thresholdMet"], signed)
                self.assertEqual(report["thresholds"]["notice"], {"valid": 2 if signed else 0, "needed": 2, "met": signed})
                code, out = run(*base)
                self.assertEqual(code, 0, out)
                self.assertNotIn("OK", [l.strip() for l in out.splitlines()])
                self.assertIn("PREPARED: not verified", out)
        # Once signed, the same release without --prepare is a full verification.
        code, out = run(*base[:-3], "--json")
        report = json.loads(out)
        self.assertTrue(report["ok"])
        self.assertFalse(report["prepared"])
        self.assertTrue(report["thresholdMet"])
        self.assertTrue(report["fullVerification"])
        # A failed --prepare is neither prepared nor ok.
        git(self.repo, "commit", "-q", "--allow-empty", "-m", "later")
        git(self.repo, "tag", "-f", TAG)
        code, out = run(*base, "--json")
        self.assertEqual(code, 1, out)
        report = json.loads(out)
        self.assertFalse(report["ok"])
        self.assertFalse(report["prepared"])
        self.assertFalse(report["fullVerification"])

    def test_json_output_records_layouts(self):
        self.sign((ALICE,), "mobile")
        self.sign((CAROL,), "desktop")
        code, out = self.verify("--json")
        self.assertEqual(code, 0, out)
        report = json.loads(out)
        for doc in ("notice", "message"):
            got = {r["signer"]: r.get("layout") for r in report["signatures"][doc] if r["status"] == "valid"}
            self.assertEqual(got, {"alice": "mobile", "carol": "desktop"})
        code, out = run("verify", self.rel, "--signers", self.signers_path, "--json", "--metadata-only",
                        "--now", "2027-02-01T00:00:00Z")
        self.assertEqual(json.loads(out)["error"]["code"], "cert")

    def test_json_signed_only_is_not_full_verification(self):
        self.sign()
        base = ("verify", self.rel, "--signers", self.signers_path, "--cert", fixtures.TEST_CERT_SHA256,
                "--now", "2027-02-01T00:00:00Z", "--json")
        code, out = run(*base, "--signed-only")
        self.assertEqual(code, 0, out)
        report = json.loads(out)
        self.assertTrue(report["ok"])
        self.assertTrue(report["signedOnly"])
        self.assertFalse(report["metadataOnly"])
        self.assertFalse(report["fullVerification"])
        # --signed-only skips the APK, so it isn't metadata-only even when combined.
        code, out = run(*base, "--signed-only", "--metadata-only")
        report = json.loads(out)
        self.assertTrue(report["signedOnly"])
        self.assertFalse(report["fullVerification"])
        # Without --signed-only, the metadata-only path reports itself as before.
        code, out = run(*base, "--metadata-only")
        self.assertEqual(code, 0, out)
        report = json.loads(out)
        self.assertFalse(report["signedOnly"])
        self.assertTrue(report["metadataOnly"])
        self.assertFalse(report["fullVerification"])

    def test_plain_text_signed_only_is_not_ok(self):
        self.sign()
        base = ("verify", self.rel, "--signers", self.signers_path, "--cert", fixtures.TEST_CERT_SHA256,
                "--now", "2027-02-01T00:00:00Z")
        for extra in (("--signed-only",), ("--signed-only", "--metadata-only")):
            with self.subTest(extra=extra):
                code, out = run(*base, *extra)
                self.assertEqual(code, 0, out)
                lines = [l.strip() for l in out.splitlines()]
                self.assertNotIn("OK", lines)
                self.assertEqual(lines[-1], cli.SIGNED_ONLY_OK)
                self.assertNotIn("METADATA ONLY", out)

    def test_lowercase_tag_written_and_uppercase_or_rc_refused(self):
        self.assertIn(b"\nTag: v6.1.0\n", self.read("MESSAGE.txt"))
        self.assertIn(b"\nTag: v6.1.0\n", self.read("UPDATE-NOTICE.txt"))
        for tag in ("V6.1.0", "v6.1.0-dojobay.1", "V6.1.0-dojobay.1", "6.1.0"):
            code, out = run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", tag,
                            "--commit", self.commit, "-o", self.p("M-bad"), "--force")
            self.assertEqual(code, 1, (tag, out))
            self.assertIn("document-format", out, tag)
        self.assertFalse(os.path.exists(self.p("M-bad")))

    def test_reissue(self):
        code, out = run("notice", "--reissue", self.p("UPDATE-NOTICE.txt"), "--issued", "2027-06-13T12:00:00Z",
                        "-o", self.p("UPDATE-NOTICE.txt"), "--force")
        self.assertEqual(code, 0, out)
        self.sign()
        self.assertEqual(self.verify("--now", "2027-12-01T00:00:00Z")[0], 0)

    def test_wrong_source_zip(self):
        self.sign()
        with open(os.path.join(self.repo, "README.md"), "w") as f:
            f.write("changed\n")
        git(self.repo, "commit", "-qam", "after")
        git(self.repo, "archive", "--format=zip", "--prefix=sentinel-android-%s/" % TAG, "-o", os.path.join(self.tmp, "other.zip"), "HEAD")
        shutil.copy(os.path.join(self.tmp, "other.zip"), self.p(ZIP))
        self.assertFails("source-zip")

    def test_source_zip_content_differs_from_tag(self):
        # Rebuild the release around a zip of a different tree: hashes chain
        # correctly, so only --prepare's tree comparison can catch it.
        import zipfile
        with zipfile.ZipFile(self.p(ZIP), "a") as z:
            z.writestr("sentinel-android-%s/extra.txt" % TAG, "not in the tag\n")
        self._rebuild()
        self.sign()
        self.assertEqual(self.verify()[0], 0)
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertIn("FAILED source-zip:", out)

    def rewrite_zip(self, entries):
        """Replace the source zip with these (name under the prefix, bytes) entries, in order."""
        import warnings
        import zipfile
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")  # zipfile warns about a duplicate name
            with zipfile.ZipFile(self.p(ZIP), "w") as z:
                for name, data in entries:
                    info = zipfile.ZipInfo("sentinel-android-%s/%s" % (TAG, name), date_time=(2027, 1, 1, 0, 0, 0))
                    info.external_attr = (0o100755 if name.endswith(".sh") else 0o100644) << 16
                    z.writestr(info, data)
        self._rebuild()
        self.sign()

    def test_source_zip_with_a_duplicate_path_is_refused(self):
        good = [("README.md", b"Sentinel test source\n"), ("scripts/run.sh", b"#!/bin/sh\necho hi\n")]
        self.rewrite_zip(good)
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 0, out)
        # The first README.md differs from the tag and the last one matches it.
        self.rewrite_zip([("README.md", b"not the tagged source\n")] + good)
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 1, out)
        self.assertIn("FAILED source-zip: zip has more than one entry for sentinel-android-v6.1.0/README.md", out)

    def rewrite_zip_with_folders(self, entries):
        """Replace the source zip with (name under the prefix, bytes, is_folder) entries, in order."""
        import warnings
        import zipfile
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            with zipfile.ZipFile(self.p(ZIP), "w") as z:
                for name, data, folder in entries:
                    info = zipfile.ZipInfo("sentinel-android-%s/%s" % (TAG, name), date_time=(2027, 1, 1, 0, 0, 0))
                    info.external_attr = ((0o040755 << 16) | 0x10) if folder else ((0o100755 if name.endswith(".sh") else 0o100644) << 16)
                    z.writestr(info, data)
        self._rebuild()
        self.sign()

    def test_source_zip_folder_with_a_files_name_is_refused(self):
        readme = ("README.md", b"Sentinel test source\n", False)
        run_sh = ("scripts/run.sh", b"#!/bin/sh\necho hi\n", False)
        folder = ("README.md/", b"", True)
        scripts = ("scripts/", b"", True)
        # A real folder of the tag beside its files is fine.
        self.rewrite_zip_with_folders([scripts, readme, run_sh])
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 0, out)
        for entries in ([folder, readme, run_sh], [readme, folder, run_sh]):
            with self.subTest(order=[e[0] for e in entries]):
                self.rewrite_zip_with_folders(entries)
                code, out = self.verify("--prepare", "--git-dir", self.repo)
                self.assertEqual(code, 1, out)
                self.assertIn("FAILED source-zip:", out)
                if entries[0] is folder:
                    # The folder comes first, so it's refused as a folder named like a file.
                    self.assertIn("zip folder sentinel-android-v6.1.0/README.md/ isn't a folder in v6.1.0", out)
                else:
                    self.assertIn("zip has more than one entry for sentinel-android-v6.1.0/README.md", out)
        # A folder entry that names a file, even without the file beside it.
        self.rewrite_zip_with_folders([folder, run_sh])
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 1, out)
        self.assertIn("FAILED source-zip:", out)
        # A folder that isn't in the tag's tree.
        self.rewrite_zip_with_folders([("extra/", b"", True), readme, run_sh])
        code, out = self.verify("--prepare", "--git-dir", self.repo)
        self.assertEqual(code, 1, out)
        self.assertIn("isn't a folder in v6.1.0", out)

    def test_source_zip_paths_must_be_plain(self):
        for name in ("./README.md", "scripts/../README.md", "scripts//run.sh", "scripts\\run.sh"):
            with self.subTest(name=name):
                self.rewrite_zip([(name, b"x"), ("README.md", b"Sentinel test source\n")])
                code, out = self.verify("--prepare", "--git-dir", self.repo)
                self.assertEqual(code, 1, out)
                self.assertIn("isn't a plain relative path", out)

    def _rebuild(self):
        run("sums", "--apk", self.p(APK), "--source-zip", self.p(ZIP), "-o", self.p("SHA256SUMS"), "--force")
        run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", TAG, "--commit", self.commit, "-o", self.p("MESSAGE.txt"), "--force")
        changelog = os.path.join(self.tmp, "changelog.txt")
        run("notice", "--message", self.p("MESSAGE.txt"), "--sums", self.p("SHA256SUMS"), "--changelog", changelog,
            "--issued", "2027-01-15T12:00:00Z", "-o", self.p("UPDATE-NOTICE.txt"), "--force")

    def test_commit_does_not_match_tag(self):
        git(self.repo, "commit", "-q", "--allow-empty", "-m", "later")
        git(self.repo, "tag", "-f", TAG)
        self.sign()
        self.assertFails("tag-commit", "--prepare", "--git-dir", self.repo)

    def test_tampered_apk_bytes(self):
        self.sign()
        self.put(APK, fixtures.build_apk(filler=b"x"))
        code, out = self.verify()
        self.assertIn("FAILED apk-", out)

    def test_apk_signed_by_other_cert(self):
        self.put(APK, fixtures.build_apk(cert=fixtures.OTHER_CERT))
        self._rebuild()
        self.sign()
        self.assertFails("cert")

    def test_wrong_package_and_version_code(self):
        self.put(APK, fixtures.build_apk(package="com.example.other"))
        code, out = run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", TAG, "--commit", self.commit, "-o", self.p("M2"))
        self.assertIn("apk-", out)
        self.put(APK, fixtures.build_apk(version_code=60200000))
        run("sums", "--apk", self.p(APK), "--source-zip", self.p(ZIP), "-o", self.p("SHA256SUMS"), "--force")
        code, out = run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", TAG, "--commit", self.commit, "-o", self.p("M3"))
        self.assertIn("apk-version-code", out)

    def fake_apksigner(self, *digests):
        """Put an apksigner on PATH that verifies and prints these digests."""
        bindir = os.path.join(self.tmp, "bin")
        os.makedirs(bindir, exist_ok=True)
        tool = os.path.join(bindir, "apksigner")
        lines = "".join("echo 'Signer #%d certificate SHA-256 digest: %s'\n" % (i + 1, d) for i, d in enumerate(digests))
        with open(tool, "w") as f:
            f.write("#!/bin/sh\n" + lines)
        os.chmod(tool, 0o755)
        old = os.environ.get("PATH", "")
        os.environ["PATH"] = bindir + os.pathsep + old
        self.addCleanup(os.environ.__setitem__, "PATH", old)

    def test_every_apksigner_digest_is_compared(self):
        self.sign()
        full = ("verify", self.rel, "--signers", self.signers_path, "--cert", fixtures.TEST_CERT_SHA256,
                "--now", "2027-02-01T00:00:00Z")
        self.fake_apksigner(fixtures.TEST_CERT_SHA256)
        code, out = run(*full)
        self.assertEqual(code, 0, out)
        # A second signer certificate anywhere in apksigner's output is a rotation,
        # even when the first one matches.
        self.fake_apksigner(fixtures.TEST_CERT_SHA256, fixtures.OTHER_CERT_SHA256)
        code, out = run(*full)
        self.assertEqual(code, 1, out)
        self.assertIn("FAILED rotation-unsupported:", out)
        self.fake_apksigner(fixtures.OTHER_CERT_SHA256)
        code, out = run(*full)
        self.assertIn("FAILED cert:", out)

    def test_second_apk_in_release(self):
        self.sign()
        self.put("Sentinel_v6.1.0_production-unsigned.apk", fixtures.build_apk())
        self.assertFails("extra-apk")

    def test_remote_refuses_clearnet_before_connecting(self):
        for url in ("http://example.com", "https://" + "a" * 56 + ".onion", "http://" + "a" * 16 + ".onion",
                    "http://1.2.3.4", ONION + "/?x=1", "http://user@" + "a" * 56 + ".onion"):
            with self.assertRaises(ReleaseError):
                remote.parse_onion_url(url)
        with self.assertRaises(ReleaseError):
            remote.parse_socks("10.0.0.5:9050")
        self.sign()
        code, out = self.verify("--remote", "http://github.com/")
        self.assertIn("FAILED remote:", out)

    def test_remote_compare_through_socks(self):
        self.sign()
        served = {}
        for name in os.listdir(self.rel):
            data = self.read(name)
            served["/releases/%s/%s" % (TAG, name)] = data
            if name.startswith("UPDATE-NOTICE"):
                served["/updates/stable/" + name] = data
        server = FakeTorSocks(served)
        self.addCleanup(server.close)
        proxy = "127.0.0.1:%d" % server.port
        code, out = self.verify("--remote", ONION, "--tor-socks", proxy)
        self.assertEqual(code, 0, out)
        self.assertEqual(server.hosts, {"a" * 56 + ".onion"})
        served["/updates/stable/UPDATE-NOTICE.txt"] = served["/updates/stable/UPDATE-NOTICE.txt"] + b" "
        code, out = self.verify("--remote", ONION, "--tor-socks", proxy)
        self.assertIn("FAILED remote-mismatch:", out)
        served["/updates/stable/UPDATE-NOTICE.txt"] = self.read("UPDATE-NOTICE.txt")
        served["/releases/%s/RELEASE-BIP47-SIGNATURE.carol.txt" % TAG] = b"extra"
        code, out = self.verify("--remote", ONION, "--tor-socks", proxy)
        self.assertIn("FAILED remote-mismatch:", out)

    def rewrite_source_zip_bytes(self, data):
        self.put(ZIP, data)
        self._rebuild()
        self.sign()

    def assertCleanFailure(self, code, out, expect):
        self.assertEqual(code, 1, out)
        self.assertIn(expect, out)
        self.assertNotIn("Traceback", out)

    def test_corrupt_source_zip_is_a_clean_error(self):
        import zipfile
        good = self.read(ZIP)
        cases = {
            "not a zip": b"this is not a zip file\n",
            "truncated": good[:len(good) // 2],
            "empty": b"",
        }
        # The central directory names README.md differently from its local header.
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("sentinel-android-%s/README.md" % TAG, b"Sentinel test source\n")
            z.writestr("sentinel-android-%s/scripts/run.sh" % TAG, b"#!/bin/sh\necho hi\n")
        renamed = buf.getvalue().replace(b"PK\x01\x02", b"PK\x01\x02", 1)
        i = renamed.find(b"README.md", renamed.find(b"PK\x01\x02"))
        self.assertGreater(i, 0)
        cases["central directory name differs"] = renamed[:i] + b"READMD.md" + renamed[i + 9:]
        # A stored entry whose bytes were changed fails its CRC when read.
        crc = bytearray(good)
        j = crc.find(b"Sentinel test source")
        self.assertGreater(j, 0)
        crc[j] ^= 0x01
        cases["bad crc"] = bytes(crc)
        for name, data in cases.items():
            with self.subTest(name):
                self.rewrite_source_zip_bytes(data)
                code, out = self.verify("--prepare", "--git-dir", self.repo)
                self.assertCleanFailure(code, out, "FAILED source-zip:")

    def test_missing_tor_is_a_clean_error(self):
        self.sign()
        probe = socket.socket()
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
        probe.close()  # nothing listens on this port now
        code, out = self.verify("--remote", ONION, "--tor-socks", "127.0.0.1:%d" % port)
        self.assertCleanFailure(code, out, "FAILED remote: nothing is listening on the Tor SOCKS proxy")

    def test_stalled_mirror_is_a_clean_error(self):
        self.sign()
        server = FakeTorSocks({}, stall=True)
        self.addCleanup(server.close)
        old = (remote.TIMEOUT, remote.DEADLINE)
        remote.TIMEOUT, remote.DEADLINE = 1, 3
        self.addCleanup(lambda: setattr(remote, "TIMEOUT", old[0]))
        self.addCleanup(lambda: setattr(remote, "DEADLINE", old[1]))
        started = time.monotonic()
        code, out = self.verify("--remote", ONION, "--tor-socks", "127.0.0.1:%d" % server.port)
        self.assertLess(time.monotonic() - started, 30)
        self.assertCleanFailure(code, out, "FAILED remote:")
        self.assertTrue("didn't answer" in out or "took longer" in out, out)

    def test_unexpected_errors_are_reported_not_raised(self):
        self.sign()
        original = verify.verify_assets

        def boom(*a, **kw):
            raise RuntimeError("boom")
        verify.verify_assets = boom
        self.addCleanup(setattr, verify, "verify_assets", original)
        code, out = self.verify()
        self.assertCleanFailure(code, out, "FAILED unexpected-error: RuntimeError: boom")
        code, out = self.verify("--json")
        self.assertEqual(code, 1, out)
        self.assertEqual(json.loads(out)["error"]["code"], "unexpected-error")

    def test_remote_hostile_framing_is_a_clean_error(self):
        self.sign()
        name = "/releases/%s/MESSAGE.txt" % TAG
        for raw, expect in ((b"HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\nx", "malformed Content-Length"),
                            (b"HTTP/1.1 200 OK\r\nContent-Length: 1e9\r\n\r\nx", "malformed Content-Length"),
                            (b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nx\r\n0\r\n\r\n", "malformed chunk size")):
            with self.subTest(expect=expect, raw=raw[:40]):
                server = FakeTorSocks({name: Raw(raw)})
                self.addCleanup(server.close)
                code, out = self.verify("--remote", ONION, "--tor-socks", "127.0.0.1:%d" % server.port)
                self.assertEqual(code, 1, out)
                self.assertIn("FAILED remote:", out)
                self.assertIn(expect, out)
                self.assertNotIn("Traceback", out)
                self.assertNotIn("ValueError", out)


class Raw(bytes):
    """A complete HTTP response for FakeTorSocks to send as is."""


class FakeTorSocks:
    """A SOCKS5 server that answers HTTP GETs from a dict, recording the
    host names it was asked for (which must never be resolved locally)."""

    def __init__(self, files, stall=False):
        self.files = files
        self.stall = stall
        self.hosts = set()
        self.sock = socket.socket()
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(16)
        self.port = self.sock.getsockname()[1]
        self.running = True
        threading.Thread(target=self.loop, daemon=True).start()

    def close(self):
        self.running = False
        self.sock.close()

    def loop(self):
        while self.running:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            threading.Thread(target=self.handle, args=(conn,), daemon=True).start()

    def handle(self, conn):
        with conn:
            conn.recv(3)
            conn.sendall(b"\x05\x00")
            head = conn.recv(4)
            if head[3] != 3:
                conn.sendall(b"\x05\x08\x00\x01" + b"\0" * 6)
                return
            n = conn.recv(1)[0]
            self.hosts.add(conn.recv(n).decode())
            conn.recv(2)
            conn.sendall(b"\x05\x00\x00\x01" + b"\0" * 6)
            req = b""
            while b"\r\n\r\n" not in req:
                req += conn.recv(4096)
            path = req.split(b" ")[1].decode()
            body = self.files.get(path)
            if self.stall:
                # Answer the headers, then hold the connection open without sending more.
                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n")
                time.sleep(5)
            elif isinstance(body, Raw):
                conn.sendall(bytes(body))
            elif body is None:
                conn.sendall(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
            else:
                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(body) + body)


if __name__ == "__main__":
    unittest.main()
