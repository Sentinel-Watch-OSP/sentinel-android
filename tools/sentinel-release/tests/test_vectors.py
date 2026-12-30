"""Runs every shared vector in test-vectors/release-signing/."""

import datetime
import filecmp
import json
import os
import tempfile
import unittest

import fixtures
import gen_vectors
from sentinel_release import signedmsg, signers, verify
from sentinel_release.documents import notice
from sentinel_release.errors import ReleaseError

V = fixtures.VECTORS_DIR


def load(name):
    with open(os.path.join(V, name), encoding="utf-8") as f:
        return json.load(f)


def outcome(fn):
    try:
        return "valid", fn()
    except ReleaseError as exc:
        return exc.code, None


class VectorsTest(unittest.TestCase):
    def test_committed_vectors_match_generator(self):
        with tempfile.TemporaryDirectory() as d:
            gen_vectors.write(d)
            cmp = filecmp.dircmp(d, V, ignore=["README.md", "real-signatures.json", "public-material-allowlist.json"])
            problems = []

            def walk(c, prefix=""):
                problems.extend(prefix + n for n in c.left_only + c.right_only + c.diff_files + c.funny_files)
                for name, sub in c.subdirs.items():
                    walk(sub, prefix + name + "/")
            walk(cmp)
            self.assertEqual(problems, [], "run tests/gen_vectors.py to refresh the vectors")

    def test_throwaway_signature_vectors(self):
        data = load("signatures.throwaway.json")
        sl = signers.load(os.path.join(V, data["signerList"]))
        self.assertGreaterEqual(len(set(data["validHeaders"])), 2)
        seen_layouts = set()
        for case in data["cases"]:
            with self.subTest(case["id"]):
                code, res = outcome(lambda: signedmsg.verify_signature_file(
                    case["signatureFile"].encode("utf-8", "surrogateescape"), case["document"], sl))
                self.assertEqual(code, case["expect"])
                if res:
                    self.assertEqual(res.layout, case["layout"])
                    self.assertEqual(res.signer.id, case["signer"])
                    seen_layouts.add(res.layout)
        self.assertEqual(seen_layouts, {"mobile", "desktop"})

    def test_real_signature_vectors(self):
        data = load("real-signatures.json")
        sl = signers.load()
        headers = set()
        for case in data["cases"]:
            with self.subTest(case["id"]):
                raw = case["signatureFile"].encode("utf-8")
                code, res = outcome(lambda: signedmsg.verify_signature_file(raw, case["document"], sl))
                self.assertEqual(code, case["expect"])
                armor = signedmsg.parse_armor(raw)
                headers.add(armor.signature[0])
                self.assertIn("provenance", case)
                if res:
                    self.assertEqual(res.signer.id, case["signer"])
                    self.assertEqual(res.layout, case["layout"])
                    self.assertEqual(res.address, sl.by_id(case["signer"]).notification_address)
                    # Byte-exact: the armor text is exactly prefix + document + tail,
                    # with indentation and inner blank lines intact.
                    from sentinel_release import layouts
                    self.assertEqual(armor.signed_text, layouts.wrap(res.layout, case["document"], res.signer.payment_code))
                if case.get("bitcoinMessageValid"):
                    # A genuine signature that the release layout rules still refuse.
                    self.assertEqual(signedmsg.recover_address(armor.signed_text, armor.signature),
                                     sl.by_id(case["signer"]).notification_address)
        self.assertTrue({31, 32} <= headers)
        signed_by = {c["signer"] for c in data["cases"] if c["expect"] == "valid"}
        self.assertEqual(signed_by, {"maxtannahill"})
        # Real vectors are kept only where the signed payload has no operational material.
        for case in data["cases"]:
            self.assertNotIn("apikey", case["document"].lower(), case["id"])
            self.assertNotIn(".onion", case["document"].lower(), case["id"])

    def test_indented_multiline_bodies_survive_parsing(self):
        # Whitespace and indentation coverage: synthetic JSON payloads signed with throwaway keys.
        data = load("signatures.throwaway.json")
        sl = signers.load(os.path.join(V, data["signerList"]))
        cases = [c for c in data["cases"] if c["id"].startswith("indented-json-")]
        self.assertGreaterEqual(len(cases), 4)
        indents = set()
        for case in cases:
            with self.subTest(case["id"]):
                armor = signedmsg.parse_armor(case["signatureFile"].encode())
                unit = 2 if "2-spaces" in case["id"] else 4
                self.assertIn("\n" + " " * unit + '"', case["document"])
                spaces = [len(line) - len(line.lstrip(" ")) for line in armor.signed_text.split("\n")]
                indents.add(max(spaces))
                code, res = outcome(lambda: signedmsg.verify_signature_file(case["signatureFile"].encode(), case["document"], sl))
                self.assertEqual(code, case["expect"])
                if res:
                    from sentinel_release import layouts
                    self.assertEqual(armor.signed_text, layouts.wrap(res.layout, case["document"], res.signer.payment_code))
                if case.get("bitcoinMessageValid"):
                    self.assertEqual(signedmsg.recover_address(armor.signed_text, armor.signature),
                                     sl.by_id("alice").notification_address)
        self.assertTrue({4, 8} <= indents)

    def test_release_vectors(self):
        rel = os.path.join(V, "releases")
        names = sorted(os.listdir(rel))
        self.assertGreaterEqual(len(names), 20)
        for name in names:
            d = os.path.join(rel, name)
            with self.subTest(name):
                with open(os.path.join(d, "case.json"), encoding="utf-8") as f:
                    meta = json.load(f)
                sl = signers.load(os.path.normpath(os.path.join(d, meta["signerList"])))
                files = verify.read_release_dir(d, sl)
                code, _ = outcome(lambda: verify.verify_signed_files(
                    files, sl,
                    now=notice.parse_time(meta["now"], "now"),
                    min_issued=notice.parse_time(meta["minIssued"], "minIssued") if "minIssued" in meta else None,
                    min_version=meta.get("minVersion"), installed_version=meta.get("installedVersion"),
                    repo=meta["repo"], expected_cert=meta["expectedCert"]))
                self.assertEqual(code, meta["expect"])

    def test_release_vector_reports_layouts(self):
        d = os.path.join(V, "releases", "valid-2of3")
        sl = signers.load(os.path.join(V, "signer-list.throwaway.json"))
        report = verify.Report()
        verify.verify_signed_files(verify.read_release_dir(d, sl), sl,
                                   now=datetime.datetime(2027, 2, 1, tzinfo=datetime.timezone.utc),
                                   expected_cert=fixtures.TEST_CERT_SHA256, report=report)
        layouts = {r["signer"]: r["layout"] for r in report.signatures["notice"] if r["status"] == "valid"}
        self.assertEqual(layouts, {"alice": "mobile", "bob": "desktop"})


if __name__ == "__main__":
    unittest.main()
