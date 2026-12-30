import unittest

import fixtures  # noqa: F401  (sets sys.path)
from sentinel_release import base58, bip47, secp256k1, signedmsg


class CryptoTest(unittest.TestCase):
    def test_bip47_spec_vector(self):
        # Alice's vector from the BIP47 specification.
        seed = bytes.fromhex(
            "64dca76abc9c6f0cf3d212d248c380c4622c8f93b2c425ec6a5567fd5db57e10"
            "d3e6f94a2f6af4ac2edb8998072aad92098db73558c323777abf5bd1082d970a")
        code = bip47.payment_code_from_seed(seed)
        self.assertEqual(code, "PM8TJTLJbPRGxSbc8EJi42Wrr6QbNSaSSVJ5Y3E4pbCYiTHUskHg13935Ubb7q8tx9GVbh2UuRnBc3WSyJHhUrw8KhprKnn9eDznYGieTzFcwQRya4GA")
        self.assertEqual(bip47.notification_address(code), "1JDdmqFLhpzcUwPeinhJbUPw4Co3aWLyzW")

    def test_base58check_roundtrip_and_checksum(self):
        data = bytes(range(30))
        self.assertEqual(base58.decode_check(base58.encode_check(data)), data)
        bad = base58.encode_check(data)
        bad = bad[:-1] + ("2" if bad[-1] != "2" else "3")
        with self.assertRaises(ValueError):
            base58.decode_check(bad)

    def test_sign_and_recover(self):
        secret = fixtures.ALICE.secret()
        for text in ("a", "x" * 300, "multi\nline\n\nBIP47: PM8T"):
            sig = signedmsg.sign_for_tests(secret, text)
            self.assertIn(sig[0], (31, 32))
            self.assertEqual(signedmsg.recover_address(text, sig), fixtures.ALICE.address(0))
            self.assertNotEqual(signedmsg.recover_address(text + "!", sig), fixtures.ALICE.address(0))

    def test_varint_lengths(self):
        self.assertEqual(signedmsg._varint(252), b"\xfc")
        self.assertEqual(signedmsg._varint(253), b"\xfd\xfd\x00")
        self.assertEqual(signedmsg._varint(70000), b"\xfe\x70\x11\x01\x00")

    def test_invalid_payment_codes(self):
        with self.assertRaises(ValueError):
            bip47.parse_payment_code("PM8T" + "1" * 112)
        with self.assertRaises(ValueError):
            secp256k1.deserialize(b"\x02" + b"\xff" * 32)


if __name__ == "__main__":
    unittest.main()
