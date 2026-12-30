import glob
import os
import shutil
import subprocess
import tempfile
import unittest

import fixtures
from sentinel_release import apk
from sentinel_release.errors import ReleaseError


class ApkTest(unittest.TestCase):
    def _write(self, data):
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d)
        path = os.path.join(d, "t.apk")
        with open(path, "wb") as f:
            f.write(data)
        return path

    def test_synthetic_apk(self):
        info = apk.read_apk(self._write(fixtures.build_apk("com.samourai.sentinel", 60100000)))
        self.assertEqual((info.package, info.version_code, info.cert_sha256, info.scheme),
                         ("com.samourai.sentinel", 60100000, fixtures.TEST_CERT_SHA256, "v2"))

    def test_unsigned_apk_is_rejected(self):
        import io
        import zipfile
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("AndroidManifest.xml", fixtures.build_manifest("com.samourai.sentinel", 1))
        with self.assertRaises(ReleaseError) as cm:
            apk.read_apk(self._write(buf.getvalue()))
        self.assertEqual(cm.exception.code, "apk-format")

    def rotation_of(self, blocks):
        return apk.read_apk(self._write(fixtures.build_apk(blocks=blocks)))

    def test_same_signer_in_v2_v3_and_v31_is_not_rotation(self):
        same = (fixtures.TEST_CERT, 24, 0x7FFFFFFF, [])
        info = self.rotation_of([(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [same]), (fixtures.V31, [same])])
        self.assertIsNone(info.rotation)
        self.assertEqual(info.cert_digests, [fixtures.TEST_CERT_SHA256])
        self.assertEqual(info.scheme, "v3")
        apk.check_no_rotation(info)

    def test_v31_signer_differs_from_v2_and_v3(self):
        # apksigner's default rotation: the old signer stays in v2 and v3 and
        # the new one goes in v3.1 for SDK 33 and up.
        info = self.rotation_of([
            (fixtures.V2, [fixtures.TEST_CERT]),
            (fixtures.V3, [(fixtures.TEST_CERT, 24, 32, [])]),
            (fixtures.V31, [(fixtures.OTHER_CERT, 33, 0x7FFFFFFF, [])]),
        ])
        self.assertEqual(info.cert_sha256, fixtures.TEST_CERT_SHA256)
        self.assertEqual(info.v2_cert_sha256, fixtures.TEST_CERT_SHA256)
        self.assertEqual(info.signers["v3.1"], [fixtures.OTHER_CERT_SHA256])
        self.assertIn("differ", info.rotation)
        with self.assertRaises(ReleaseError) as cm:
            apk.check_no_rotation(info)
        self.assertEqual(cm.exception.code, "rotation-unsupported")

    def test_every_signer_in_a_block_is_compared(self):
        # Two v3 signers for different SDK ranges, the second one different.
        info = self.rotation_of([
            (fixtures.V2, [fixtures.TEST_CERT]),
            (fixtures.V3, [(fixtures.TEST_CERT, 24, 27, []), (fixtures.OTHER_CERT, 28, 0x7FFFFFFF, [])]),
        ])
        self.assertEqual(info.signers["v3"], [fixtures.TEST_CERT_SHA256, fixtures.OTHER_CERT_SHA256])
        self.assertIsNotNone(info.rotation)

    def test_v2_v3_mismatch_is_rotation(self):
        info = self.rotation_of([(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [(fixtures.OTHER_CERT, 24, 0x7FFFFFFF, [])])])
        self.assertIsNotNone(info.rotation)

    def test_rotation_attributes_are_rotation_even_with_one_certificate(self):
        plain = (fixtures.TEST_CERT, 24, 0x7FFFFFFF, [])
        for attr_id in (apk.PROOF_OF_ROTATION_ATTR_ID, apk.ROTATION_MIN_SDK_VERSION_ATTR_ID):
            marked = (fixtures.TEST_CERT, 24, 0x7FFFFFFF, [(attr_id, b"\x21\x00\x00\x00")])
            for name, blocks in (
                ("v3", [(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [marked])]),
                ("v3.1", [(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [plain]), (fixtures.V31, [marked])]),
            ):
                with self.subTest(attr=hex(attr_id), block=name):
                    info = self.rotation_of(blocks)
                    self.assertIn("%s signer carries" % name, info.rotation)

    def test_two_v2_signers_are_still_refused(self):
        with self.assertRaises(ReleaseError) as cm:
            self.rotation_of([(fixtures.V2, [fixtures.TEST_CERT, fixtures.OTHER_CERT])])
        self.assertEqual(cm.exception.code, "apk-format")

    def test_v31_alone_is_not_enough(self):
        with self.assertRaises(ReleaseError) as cm:
            self.rotation_of([(fixtures.V31, [(fixtures.TEST_CERT, 33, 0x7FFFFFFF, [])])])
        self.assertEqual(cm.exception.code, "apk-format")

    def test_repeated_signing_block_id_is_refused(self):
        plain = (fixtures.TEST_CERT, 24, 0x7FFFFFFF, [])
        other = (fixtures.OTHER_CERT, 33, 0x7FFFFFFF, [])
        for name, blocks in (
            ("v2 twice", [(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V2, [fixtures.OTHER_CERT])]),
            ("v3 twice", [(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [plain]), (fixtures.V3, [other])]),
            # The tester's case: a second v3.1 pair naming the old signer after the real one.
            ("v3.1 twice", [(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [plain]),
                            (fixtures.V31, [other]), (fixtures.V31, [plain])]),
        ):
            with self.subTest(name):
                with self.assertRaises(ReleaseError) as cm:
                    self.rotation_of(blocks)
                self.assertEqual(cm.exception.code, "apk-format")
                self.assertIn("repeats block ID", cm.exception.message)
        # Distinct IDs still read.
        self.assertIsNone(self.rotation_of([(fixtures.V2, [fixtures.TEST_CERT]), (fixtures.V3, [plain])]).rotation)

    def test_garbage_manifest(self):
        with self.assertRaises(ReleaseError):
            apk.parse_manifest(b"\x03\x00\x08\x00\xff\xff\x00\x00" + b"\x00" * 20)

    @unittest.skipUnless(os.environ.get("SENTINEL_RELEASE_REAL_APK"), "set SENTINEL_RELEASE_REAL_APK to a real APK to cross-check with apksigner")
    def test_real_apk_matches_apksigner(self):
        path = os.environ["SENTINEL_RELEASE_REAL_APK"]
        tool = shutil.which("apksigner")
        info = apk.read_apk(path)
        if tool:
            out = subprocess.run([tool, "verify", "--print-certs", path], capture_output=True, text=True).stdout
            self.assertIn(info.cert_sha256, out.lower())


if __name__ == "__main__":
    unittest.main()
