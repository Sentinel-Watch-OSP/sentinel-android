"""Fails if locator or wallet material appears in the public fixtures, the
shared vectors or docs/release-signers.md without being on the allowlist
test-vectors/release-signing/public-material-allowlist.json.

Detected: base58check strings (addresses, WIF keys, extended keys such as
xpub/ypub/zpub/tpub, BIP47 payment codes), bech32/bech32m addresses,
64-hex values that aren't the SHA-256 of a committed file (possible txids or
keys), .onion hosts, and apikey fields (a JSON
"apikey" key, or an apikey/api_key/api-key assignment, with its value). Extended-key prefixes are also matched without a
checksum, so a truncated or edited key is still caught."""

import hashlib
import json
import os
import re
import subprocess
import unittest

import fixtures  # noqa: F401
from sentinel_release import base58

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
ALLOWLIST = os.path.join(ROOT, "test-vectors", "release-signing", "public-material-allowlist.json")
SCANNED = ("test-vectors/release-signing", "tools/sentinel-release/tests", "docs/release-signers.md")

B58 = re.compile(r"(?<![A-Za-z0-9])[123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz]{26,120}(?![A-Za-z0-9])")
XKEY = re.compile(r"(?<![A-Za-z0-9])(?:xpub|ypub|zpub|Ypub|Zpub|tpub|upub|vpub|Upub|Vpub|xprv|yprv|zprv|tprv|uprv|vprv)[1-9A-HJ-NP-Za-km-z]{10,}")
BECH32 = re.compile(r"(?<![A-Za-z0-9])(?:bc|tb|bcrt)1[02-9ac-hj-np-z]{8,87}(?![A-Za-z0-9])", re.IGNORECASE)
ONION = re.compile(r"(?<![a-z0-9])(?:[a-z2-7]{16}|[a-z2-7]{56})\.onion(?![a-z0-9])", re.IGNORECASE)
# An apikey field: a quoted apikey key, followed by : or = and a quoted value. The value is
# recorded; an empty value is ignored.
APIKEY = re.compile(r"""(?:(?<![A-Za-z0-9_])["']api[_-]?key["']|(?<![A-Za-z0-9_"'])api[_-]?key)\s*[:=]\s*(?:"([^"]*)"|'([^']*)')""",
                    re.IGNORECASE)
HEX64 = re.compile(r"(?<![0-9a-fA-F])[0-9a-fA-F]{64}(?![0-9a-fA-F])")


def scanned_files():
    out = subprocess.run(["git", "-C", ROOT, "ls-files", "--cached", "--others", "--exclude-standard", "--"] + list(SCANNED),
                         capture_output=True, text=True, check=True).stdout.split()
    return sorted(f for f in out if "__pycache__" not in f and not f.endswith("public-material-allowlist.json"))


def findings(files):
    """{(kind, value): [files]}"""
    hashes = set()
    for f in files:
        with open(os.path.join(ROOT, f), "rb") as fh:
            hashes.add(hashlib.sha256(fh.read()).hexdigest())
    found = {}

    def add(kind, value, f):
        found.setdefault((kind, value), set()).add(f)

    for f in files:
        with open(os.path.join(ROOT, f), encoding="utf-8", errors="replace") as fh:
            text = fh.read()
        for m in B58.finditer(text):
            try:
                base58.decode_check(m.group(0))
            except Exception:
                continue
            add("base58", m.group(0), f)
        for m in XKEY.finditer(text):
            add("base58", m.group(0), f)
        for m in BECH32.finditer(text):
            add("bech32", m.group(0), f)
        for m in ONION.finditer(text):
            add("onion", m.group(0).lower(), f)
        for m in HEX64.finditer(text):
            if m.group(0).lower() not in hashes:
                add("hex64", m.group(0).lower(), f)
        for m in APIKEY.finditer(text):
            value = next((g for g in m.groups() if g is not None), "")
            if value:
                add("apikey", value, f)
    return found


class PublicMaterialTest(unittest.TestCase):
    def setUp(self):
        with open(ALLOWLIST, encoding="utf-8") as f:
            self.allow = json.load(f)
        self.files = scanned_files()

    def test_scans_the_vectors_and_fixtures(self):
        self.assertIn("test-vectors/release-signing/real-signatures.json", self.files)
        self.assertIn("docs/release-signers.md", self.files)
        self.assertTrue(any(f.startswith("tools/sentinel-release/tests/") for f in self.files))

    def test_no_unlisted_locator_or_wallet_material(self):
        unlisted = []
        for (kind, value), where in sorted(findings(self.files).items()):
            if value not in self.allow.get(kind, {}):
                unlisted.append("%s %s in %s" % (kind, value, ", ".join(sorted(where))))
        self.assertEqual(unlisted, [], "not on the allowlist:\n" + "\n".join(unlisted))

    def test_allowlist_entries_have_reasons_and_are_used(self):
        present = {(kind, value) for kind, value in findings(self.files)}
        for kind in ("base58", "hex64", "onion", "bech32", "apikey"):
            for value, reason in self.allow[kind].items():
                self.assertTrue(isinstance(reason, str) and len(reason) > 10, value)
                self.assertIn((kind, value), present, "allowlist entry %s is no longer present; remove it" % value)

    def test_detector_catches_new_material(self):
        import tempfile
        samples = {
            "base58": "x" + "pub" + "6CatWdiZiodmU" + "A" * 20,
            "onion": "http://" + "b" * 56 + ".on" + "ion/",
            "hex64": "txid " + "12" * 32,
            "bech32": "b" + "c1q" + "q" * 38,
            "apikey-field": '{"pairing": {"api' + 'key": "' + "Z" * 24 + '"}}',
        }
        with tempfile.TemporaryDirectory(dir=ROOT) as d:
            rel = os.path.relpath(d, ROOT)
            for kind, text in samples.items():
                p = os.path.join(d, kind + ".txt")
                with open(p, "w") as f:
                    f.write(text + "\n")
            got = findings([os.path.relpath(os.path.join(d, k + ".txt"), ROOT) for k in samples])
            self.assertEqual({k for k, _ in got}, {k.split("-")[0] for k in samples})
            self.assertTrue(rel)


if __name__ == "__main__":
    unittest.main()
