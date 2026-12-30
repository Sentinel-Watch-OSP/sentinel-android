"""APK signature checks: apksigner is required for full verification,
rotation (any signer difference across v2, v3 and v3.1, including
apksigner's default v3.1 rotation) is refused, and a bad APK signature fails.

The signed APKs are built at test time with throwaway keys made by keytool,
and signed with apksigner. The tests are skipped when keytool or apksigner
isn't available; CI installs both and fails if any test is skipped."""

import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile

import fixtures
from fixtures import ALICE, BOB
from sentinel_release import apk, pins, sums, verify
from sentinel_release.documents import message
from test_cli import APK, TAG, ZIP, git, run

# The tool looks for apksigner on PATH only, so these tests need it there too.
APKSIGNER = shutil.which("apksigner")
KEYTOOL = shutil.which("keytool")
HAVE_TOOLS = bool(APKSIGNER and KEYTOOL)
PASSWORD = "throwaway"


def keystore(directory, name):
    path = os.path.join(directory, name + ".p12")
    subprocess.run([KEYTOOL, "-genkeypair", "-keystore", path, "-storetype", "PKCS12", "-storepass", PASSWORD,
                    "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
                    "-dname", "CN=Throwaway " + name], check=True, capture_output=True)
    return path


def unsigned_apk():
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        z.writestr("AndroidManifest.xml", fixtures.build_manifest("com.samourai.sentinel", 60100000))
        z.writestr("classes.dex", b"dex\n035\0")
    return buf.getvalue()


def sign(src, dst, ks, *extra):
    subprocess.run([APKSIGNER, "sign", "--ks", ks, "--ks-pass", "pass:" + PASSWORD, *extra, "--out", dst, src],
                   check=True, capture_output=True)
    if os.path.exists(dst + ".idsig"):
        os.remove(dst + ".idsig")


def path_without_apksigner():
    keep = []
    for d in os.environ.get("PATH", "").split(os.pathsep):
        if d and not os.path.exists(os.path.join(d, "apksigner")):
            keep.append(d)
    return os.pathsep.join(keep)


@unittest.skipUnless(HAVE_TOOLS, "needs keytool and apksigner to build signed test APKs")
class ApkSignatureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.keys = tempfile.mkdtemp()
        cls.ks1 = keystore(cls.keys, "one")
        cls.ks2 = keystore(cls.keys, "two")
        raw = os.path.join(cls.keys, "unsigned.apk")
        with open(raw, "wb") as f:
            f.write(unsigned_apk())
        cls.signed = os.path.join(cls.keys, "signed.apk")
        # v1 too, so apksigner verify passes whatever minSdk the manifest implies.
        sign(raw, cls.signed, cls.ks1, "--v1-signing-enabled", "true")
        lineage = os.path.join(cls.keys, "lineage.bin")
        subprocess.run([APKSIGNER, "rotate", "--out", lineage,
                        "--old-signer", "--ks", cls.ks1, "--ks-pass", "pass:" + PASSWORD,
                        "--new-signer", "--ks", cls.ks2, "--ks-pass", "pass:" + PASSWORD],
                       check=True, capture_output=True)
        cls.rotated = os.path.join(cls.keys, "rotated.apk")
        sign(raw, cls.rotated, cls.ks1, "--next-signer", "--ks", cls.ks2, "--ks-pass", "pass:" + PASSWORD,
             "--lineage", lineage, "--rotation-min-sdk-version", "28", "--v1-signing-enabled", "false")
        # apksigner's default rotation: no --rotation-min-sdk-version, so the old
        # signer stays in v2 and v3 and the new one goes in the v3.1 block (SDK 33+).
        # v1 too, so apksigner verify passes and only the rotation rules refuse it.
        cls.default_rotated = os.path.join(cls.keys, "default-rotated.apk")
        sign(raw, cls.default_rotated, cls.ks1, "--next-signer", "--ks", cls.ks2, "--ks-pass", "pass:" + PASSWORD,
             "--lineage", lineage, "--v1-signing-enabled", "true")

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.keys)

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        self.repo = os.path.join(self.tmp, "repo")
        os.makedirs(self.repo)
        with open(os.path.join(self.repo, "README.md"), "w") as f:
            f.write("Sentinel test source\n")
        git(self.tmp, "init", "-q", "repo")
        git(self.repo, "add", ".")
        git(self.repo, "commit", "-q", "-m", "release")
        git(self.repo, "tag", TAG)
        self.commit = git(self.repo, "rev-parse", "HEAD")
        self.rel = os.path.join(self.tmp, "release")
        os.makedirs(self.rel)
        git(self.repo, "archive", "--format=zip", "--prefix=sentinel-android-%s/" % TAG, "-o", self.p(ZIP), TAG)
        self.signers_path = os.path.join(self.tmp, "signers.json")
        with open(self.signers_path, "w") as f:
            json.dump(fixtures.signer_list_json(), f)
        self.changelog = os.path.join(self.tmp, "changelog.txt")
        with open(self.changelog, "w") as f:
            f.write("- In-app updates\n")

    def p(self, name):
        return os.path.join(self.rel, name)

    def build_release(self, apk_path):
        shutil.copy(apk_path, self.p(APK))
        info = apk.read_apk(self.p(APK))
        cert = info.cert_sha256
        self.assertEqual(run("sums", "--apk", self.p(APK), "--source-zip", self.p(ZIP), "-o", self.p("SHA256SUMS"))[0], 0)
        if info.rotation:
            # The message command refuses a rotated APK, so write MESSAGE.txt
            # directly, naming the certificate the old v2/v3 signer uses.
            msg = message.build(pins.REPO, TAG[1:], self.commit, sums.sha256_file(self.p("SHA256SUMS")),
                                sums.sha256_file(self.p(APK)), cert)
            with open(self.p("MESSAGE.txt"), "w", encoding="utf-8", newline="\n") as f:
                f.write(msg.render())
        else:
            code, out = run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", TAG,
                            "--commit", self.commit, "-o", self.p("MESSAGE.txt"))
            self.assertEqual(code, 0, out)
        code, out = run("notice", "--message", self.p("MESSAGE.txt"), "--sums", self.p("SHA256SUMS"),
                        "--changelog", self.changelog, "--issued", "2027-01-15T12:00:00Z", "-o", self.p("UPDATE-NOTICE.txt"))
        self.assertEqual(code, 0, out)
        for s in (ALICE, BOB):
            for prefix, doc in (("UPDATE-NOTICE-BIP47-SIGNATURE", "UPDATE-NOTICE.txt"), ("RELEASE-BIP47-SIGNATURE", "MESSAGE.txt")):
                with open(self.p(doc), "rb") as f:
                    text = f.read().decode()
                with open(self.p("%s.%s.txt" % (prefix, s.id)), "wb") as f:
                    f.write(fixtures.sign_document(s, text))
        return cert

    def verify(self, *extra):
        with open(self.p(APK), "rb") as f:
            pass
        cert = apk.read_apk(self.p(APK)).cert_sha256
        return run("verify", self.rel, "--signers", self.signers_path, "--cert", cert,
                   "--now", "2027-02-01T00:00:00Z", *extra)

    def with_path(self, value):
        old = os.environ.get("PATH", "")
        os.environ["PATH"] = value
        self.addCleanup(os.environ.__setitem__, "PATH", old)

    def assertNotSuccess(self, code, out):
        self.assertNotEqual(code, 0, out)
        lines = [l.strip() for l in out.splitlines()]
        self.assertNotIn("OK", lines, out)
        self.assertFalse(any(l.startswith("METADATA ONLY") for l in lines), out)

    def test_full_verification_passes_with_apksigner(self):
        self.build_release(self.signed)
        code, out = self.verify()
        self.assertEqual(code, 0, out)
        self.assertEqual(out.splitlines()[-1], "OK")
        self.assertIn("apksigner verify", out)

    def test_json_full_verification_and_signed_only(self):
        self.build_release(self.signed)
        code, out = self.verify("--json")
        self.assertEqual(code, 0, out)
        report = json.loads(out)
        self.assertTrue(report["fullVerification"])
        self.assertTrue(report["thresholdMet"])
        self.assertFalse(report["prepared"])
        self.assertFalse(report["signedOnly"])
        self.assertFalse(report["metadataOnly"])
        code, out = self.verify("--json", "--signed-only")
        self.assertEqual(code, 0, out)
        report = json.loads(out)
        self.assertTrue(report["ok"])
        self.assertTrue(report["signedOnly"])
        self.assertFalse(report["fullVerification"])

    def test_missing_apksigner_fails_closed(self):
        self.build_release(self.signed)
        self.with_path(path_without_apksigner())
        self.assertIsNone(shutil.which("apksigner"))
        for extra in ((), ("--json",), ("--prepare", "--git-dir", self.repo)):
            code, out = self.verify(*extra)
            self.assertNotSuccess(code, out)
            self.assertIn("apksigner-missing", out)
            if "--json" in extra:
                data = json.loads(out)
                self.assertFalse(data["ok"])
                self.assertFalse(data["fullVerification"])

    def test_missing_apksigner_metadata_only_is_not_reported_as_ok(self):
        self.build_release(self.signed)
        self.with_path(path_without_apksigner())
        code, out = self.verify("--metadata-only")
        self.assertEqual(code, 0, out)
        self.assertNotIn("OK", [l.strip() for l in out.splitlines()])
        self.assertIn("METADATA ONLY", out)
        code, out = self.verify("--metadata-only", "--json")
        data = json.loads(out)
        self.assertTrue(data["metadataOnly"])
        self.assertFalse(data["fullVerification"])

    def test_invalid_apk_signature_fails(self):
        bad = os.path.join(self.tmp, "tampered.apk")
        with open(self.signed, "rb") as f:
            data = bytearray(f.read())
        i = data.find(b"dex\n035\0")
        self.assertGreater(i, 0)
        data[i + 8] ^= 0x01
        with open(bad, "wb") as f:
            f.write(bytes(data))
        # The signed files, SHA256SUMS and the hashes all match the tampered
        # APK, so only the cryptographic signature check can catch it.
        self.build_release(bad)
        code, out = self.verify("--metadata-only")
        self.assertEqual(code, 0, out)
        code, out = self.verify()
        self.assertNotSuccess(code, out)
        self.assertIn("FAILED apk-format: apksigner verify failed", out)

    def test_v2_v3_signer_difference_is_rotation_unsupported(self):
        info = apk.read_apk(self.rotated)
        self.assertNotEqual(info.v2_cert_sha256, info.cert_sha256)
        self.build_release(self.rotated)
        for extra in ((), ("--json",), ("--metadata-only",)):
            code, out = self.verify(*extra)
            self.assertNotSuccess(code, out)
            self.assertIn("rotation-unsupported", out)
            self.assertIn("rotation unsupported", out)
            self.assertNotIn("warning:", out)

    def test_default_v31_rotation_is_rotation_unsupported(self):
        info = apk.read_apk(self.default_rotated)
        # v2 and v3 agree on the old signer; only the v3.1 block names the new one.
        self.assertEqual(info.v2_cert_sha256, info.cert_sha256)
        self.assertEqual(info.signers["v2"], info.signers["v3"])
        self.assertIn("v3.1", info.signers)
        self.assertNotEqual(info.signers["v3.1"], info.signers["v3"])
        self.build_release(self.default_rotated)
        for extra in ((), ("--json",), ("--metadata-only",), ("--metadata-only", "--json")):
            code, out = self.verify(*extra)
            self.assertNotSuccess(code, out)
            self.assertIn("rotation-unsupported", out)
            self.assertIn("rotation unsupported", out)
            self.assertNotIn("METADATA ONLY", out)
            if "--json" in extra:
                data = json.loads(out)
                self.assertEqual(data["error"]["code"], "rotation-unsupported")
                self.assertFalse(data["ok"])
                self.assertFalse(data["fullVerification"])

    def test_apksigner_digests_are_all_compared(self):
        # apksigner prints the v3.1 signer first and the old signer second, so
        # reading only the first digest would compare the wrong certificate.
        digests = verify._apksigner_certs(self.default_rotated)
        info = apk.read_apk(self.default_rotated)
        self.assertEqual(len(set(digests)), 2)
        self.assertEqual(set(digests), set(info.cert_digests))
        self.assertEqual(verify._apksigner_certs(self.signed), [apk.read_apk(self.signed).cert_sha256])

    def test_message_refuses_rotated_apks(self):
        shutil.copy(self.signed, self.p(APK))
        self.assertEqual(run("sums", "--apk", self.p(APK), "--source-zip", self.p(ZIP), "-o", self.p("SHA256SUMS"))[0], 0)
        for rotated in (self.rotated, self.default_rotated):
            with self.subTest(os.path.basename(rotated)):
                shutil.copy(rotated, self.p(APK))
                run("sums", "--apk", self.p(APK), "--source-zip", self.p(ZIP), "-o", self.p("SHA256SUMS"), "--force")
                code, out = run("message", "--apk", self.p(APK), "--sums", self.p("SHA256SUMS"), "--tag", TAG,
                                "--commit", self.commit, "-o", self.p("MESSAGE.txt"), "--force")
                self.assertEqual(code, 1, out)
                self.assertIn("rotation unsupported", out)
                self.assertFalse(os.path.exists(self.p("MESSAGE.txt")))


if __name__ == "__main__":
    unittest.main()
