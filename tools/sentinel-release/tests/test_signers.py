import copy
import json
import os
import tempfile
import unittest

import fixtures
from sentinel_release import bip47, signers
from sentinel_release.errors import ReleaseError

# The real, public release signers. They appear here only to check that
# docs/release-signers.md says what it should.
REAL = [
    ("maxtannahill", "PM8TJfHaHuh5xgKoEbrkWaBtytb8qrRNYdmHzxiFcvacD6HpyyxvSV3VLKYsr6UvMxB4jvJP4xxNvCp2pRY3cJPNmLB2L8nYEttaFVszXSBjXNMy8cD9", "1HmVAPcz3hyETMnu4UzgJTw1mmrNcJKVB"),
    ("tetragrammalol", "PM8TJRpdSJGjTNo3BqjLFk6CtXE2fB2D4YQdM3AokZ6dUgTqBSP8mANHZcb77K4wUwo5EKaEQKye7RT6W4m2FUh1ZUwRPtxkNPjtF27JUotwRnJjCHhm", "1K7pxnHg7VFvzGwSA9phYGYuLVLGB59xty"),
    ("wanderingking", "PM8TJef8p1cVFT7E7AksqERV4zXTnkZJCbnKjZxP7bgSUrDqNjDGdTvEwRPbibJKha4y8sZ5apm3g6TyFvwMiZMDGWtE9cT1qKeoRcTbouJFa3SGkitd", "1NzvtHvdaTz6ErAuni6EPZeWZ4bRzXUMQm"),
]


class SignerListTest(unittest.TestCase):
    def test_docs_release_signers(self):
        sl = signers.load()
        self.assertEqual(sl.threshold, 2)
        self.assertEqual([(s.id, s.payment_code, s.notification_address) for s in sl.signers], REAL)

    def test_each_code_derives_to_its_listed_address(self):
        for signer_id, code, address in REAL:
            self.assertEqual(bip47.notification_address(code), address, signer_id)
            self.assertTrue(bip47.notification_address(code, bip47.TESTNET_P2PKH)[0] in "mn")

    def test_docs_block_matches_schema(self):
        with open(signers.DEFAULT_SIGNERS_MD, encoding="utf-8") as f:
            data = signers.extract_json_block(f.read())
        from sentinel_release import schema
        self.assertEqual(schema.validate(data, signers.load_schema()), [])

    def test_throwaway_list_is_valid(self):
        sl = signers.from_json(fixtures.signer_list_json())
        self.assertEqual([s.id for s in sl.signers], ["alice", "bob", "carol"])

    def _bad(self, mutate):
        data = copy.deepcopy(fixtures.signer_list_json())
        mutate(data)
        with self.assertRaises(ReleaseError) as cm:
            signers.from_json(data)
        self.assertEqual(cm.exception.code, "signer-list")

    def test_schema_and_semantic_rejections(self):
        self._bad(lambda d: d.update(threshold=1))
        self._bad(lambda d: d.update(threshold=4))
        self._bad(lambda d: d.update(network="testnet"))
        self._bad(lambda d: d.update(extra=True))
        self._bad(lambda d: d["signers"][0].update(notificationAddress=fixtures.ALICE.testnet_address))
        self._bad(lambda d: d["signers"][0].update(notificationAddress=fixtures.BOB.notification_address))
        self._bad(lambda d: d["signers"][0].update(id="Alice"))
        self._bad(lambda d: d["signers"][1].update(id="alice"))
        self._bad(lambda d: d["signers"][0].pop("name"))
        self._bad(lambda d: d["signers"].append(dict(d["signers"][0], id="alice2")))

    def test_markdown_table_must_match_block(self):
        with open(signers.DEFAULT_SIGNERS_MD, encoding="utf-8") as f:
            text = f.read()
        tampered = text.replace("| Tetragrammalol | tetragrammalol | PM8TJRpd", "| Tetragrammalol | tetragrammalol | PM8TJef8", 1)
        tampered = tampered.replace(REAL[1][1] + " | " + REAL[1][2], REAL[2][1] + " | " + REAL[1][2], 1)
        for bad in (tampered, text.replace("Threshold: **2 of 3**", "Threshold: **1 of 3**")):
            with tempfile.TemporaryDirectory() as d:
                path = os.path.join(d, "release-signers.md")
                with open(path, "w", encoding="utf-8") as f:
                    f.write(bad)
                with self.assertRaises(ReleaseError):
                    signers.load(path)

    def test_schema_file_is_json(self):
        with open(signers.SCHEMA_PATH, encoding="utf-8") as f:
            self.assertEqual(json.load(f)["properties"]["network"]["const"], "mainnet")

    def test_verify_fails_on_signer_list_mismatch(self):
        # A signer list whose table and JSON block disagree is refused by verify.
        from test_cli import run
        with open(signers.DEFAULT_SIGNERS_MD, encoding="utf-8") as f:
            text = f.read()
        bad = text.replace("Threshold: **2 of 3**", "Threshold: **1 of 3**")
        self.assertNotEqual(bad, text)
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "release-signers.md")
            with open(path, "w", encoding="utf-8") as f:
                f.write(bad)
            code, out = run("verify", d, "--signers", path, "--signed-only")
            self.assertEqual(code, 1, out)
            self.assertIn("error: signer-list:", out)
            self.assertNotIn("OK", [l.strip() for l in out.splitlines()])


if __name__ == "__main__":
    unittest.main()
