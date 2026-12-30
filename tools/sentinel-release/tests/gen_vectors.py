"""Regenerate the throwaway test vectors in test-vectors/release-signing/.

    python3 tools/sentinel-release/tests/gen_vectors.py [OUTPUT_DIR]

Signing is deterministic (RFC 6979), so running this again gives the same
bytes; test_vectors.py fails if the committed files drift. The real
per-signer vectors (real-signatures.json) are data, not generated.
"""

import datetime
import hashlib
import json
import os
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import fixtures  # noqa: E402
from fixtures import ALICE, BOB, CAROL, DAVE  # noqa: E402

from sentinel_release import layouts, sums  # noqa: E402
from sentinel_release.documents import message, notice  # noqa: E402

VERSION = "6.1.0"
TAG = "v6.1.0"
COMMIT = hashlib.sha1(b"sentinel-release test commit").hexdigest()
OTHER_COMMIT = hashlib.sha1(b"sentinel-release other test commit").hexdigest()
ISSUED = datetime.datetime(2027, 1, 15, 12, 0, 0, tzinfo=datetime.timezone.utc)
NOW = "2027-02-01T00:00:00Z"
APK_NAME = "Sentinel_%s_production.apk" % TAG
CHANGELOG = ["- In-app updates over Tor, checked against 2 of 3 release signers", "- Test vector release; not a real build"]
DESKTOP_PREFIX = dict(layouts.LAYOUTS)["desktop"]


def apk_bytes():
    return fixtures.build_apk()


def zip_bytes():
    return fixtures.build_source_zip(TAG)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def base_files(**over):
    """Unsigned release files. Keyword overrides tweak single values."""
    apk = apk_bytes()
    entries = {APK_NAME: over.get("sums_apk_sha", sha(apk)), sums.source_zip_name(TAG): sha(zip_bytes())}
    sums_text = sums.render(entries)
    msg = message.Message(over.get("repo", message.common.REPO), VERSION, TAG, over.get("msg_commit", COMMIT),
                          over.get("sums_sha", sha(sums_text.encode())), sha(apk),
                          over.get("cert", fixtures.TEST_CERT_SHA256))
    msg_text = msg.render()
    issued = over.get("issued", ISSUED)
    note = notice.Notice({
        "Repo": message.common.REPO, "Channel": "stable", "Version": over.get("notice_version", VERSION),
        "Tag": over.get("tag_prefix", "v") + over.get("notice_version", VERSION), "Commit": COMMIT,
        "SHA256(MESSAGE.txt)": over.get("message_sha", sha(msg_text.encode())),
        "APK file": APK_NAME, "APK bytes": str(len(apk)),
        "Issued": notice.format_time(issued), "Expires": notice.format_time(issued + notice.VALIDITY),
        "Security fix": "no", "Minimum supported version": "6.0.0", "Signer list": "unchanged",
    }, over.get("changelog", CHANGELOG))
    note.fields.update(over.get("notice_fields", {}))
    return {"SHA256SUMS": sums_text.encode(), "MESSAGE.txt": msg_text.encode(), "UPDATE-NOTICE.txt": note.render().encode()}


def sign_all(files, notice_signers=(ALICE, BOB), message_signers=(ALICE, BOB), layout_of=None):
    out = dict(files)
    for prefix, name, who in (("UPDATE-NOTICE-BIP47-SIGNATURE", "UPDATE-NOTICE.txt", notice_signers),
                              ("RELEASE-BIP47-SIGNATURE", "MESSAGE.txt", message_signers)):
        doc = files[name].decode()
        for s in who:
            layout = (layout_of or {}).get(s.id, "mobile")
            out["%s.%s.txt" % (prefix, s.id)] = fixtures.sign_document(s, doc, layout)
    return out


def release_cases():
    cases = []

    def add(case_id, description, files, expect, **opts):
        cases.append((case_id, description, files, expect, opts))

    base = base_files()
    add("valid-2of3", "Alice and Bob sign both files; Bob uses the Desktop layout", sign_all(base, layout_of={"bob": "desktop"}), "valid")
    add("valid-3of3", "All three listed signers sign both files", sign_all(base, (ALICE, BOB, CAROL), (ALICE, BOB, CAROL)), "valid")
    add("valid-different-signer-sets", "Alice and Bob sign the notice, Bob and Carol sign MESSAGE.txt", sign_all(base, (ALICE, BOB), (BOB, CAROL)), "valid")
    add("one-signature", "Only Alice signs", sign_all(base, (ALICE,), (ALICE,)), "threshold")
    f = sign_all(base, (ALICE,), (ALICE, BOB))
    f["UPDATE-NOTICE-BIP47-SIGNATURE.bob.txt"] = f["UPDATE-NOTICE-BIP47-SIGNATURE.alice.txt"]
    add("same-code-twice", "Alice's notice signature is also saved as Bob's file; a code counts once", f, "threshold")
    f = sign_all(base, (ALICE,), (ALICE, BOB))
    f["UPDATE-NOTICE-BIP47-SIGNATURE.carol.txt"] = fixtures.sign_document(DAVE, base["UPDATE-NOTICE.txt"].decode())
    add("unlisted-code", "Alice plus a payment code that isn't on the list", f, "threshold")
    f = sign_all(base, (ALICE,), (ALICE, BOB))
    f["UPDATE-NOTICE-BIP47-SIGNATURE.bob.txt"] = fixtures.sign_document(BOB, base["UPDATE-NOTICE.txt"].decode(), address=BOB.testnet_address)
    add("testnet-address", "Bob signs with his code's testnet notification address", f, "threshold")
    f = sign_all(base, (ALICE,), (ALICE, BOB))
    f["UPDATE-NOTICE-BIP47-SIGNATURE.bob.txt"] = fixtures.sign_document(BOB, base["UPDATE-NOTICE.txt"].decode(), address=BOB.address(1), key_index=1)
    add("not-notification-address", "Bob signs with child 1 of his code, not the notification address", f, "threshold")
    f = sign_all(base)
    f["UPDATE-NOTICE.txt"] = f["UPDATE-NOTICE.txt"].replace(b"Security fix: no", b"Security fix: yes")
    add("tampered-notice-line", "A notice line is changed after signing", f, "threshold")
    f = sign_all(base)
    doc = base["MESSAGE.txt"].decode()
    f["RELEASE-BIP47-SIGNATURE.bob.txt"] = fixtures.sign_text(BOB, doc + "\nBIP47: " + BOB.payment_code)
    f["RELEASE-BIP47-SIGNATURE.alice.txt"] = fixtures.sign_text(ALICE, doc + "\n\nBIP47:\n" + ALICE.payment_code)
    add("wrong-bip47-layout", "MESSAGE.txt signatures with no blank line, and with the code on its own line", f, "threshold")
    add("expired", "The notice is past Expires", sign_all(base), "expired", now="2027-07-14T12:00:00Z")
    add("older-issued", "Issued is older than a notice already accepted", sign_all(base), "issued-older", minIssued="2027-01-20T00:00:00Z")
    add("lower-version", "The version is lower than the highest seen", sign_all(base), "version-lower", minVersion="6.2.0")
    add("not-newer-than-installed", "The version isn't above the installed one", sign_all(base), "version-not-newer", installedVersion="6.1.0")
    add("wrong-message-hash", "The notice's SHA256(MESSAGE.txt) is wrong (signed that way)", sign_all(base_files(message_sha="0" * 64)), "message-hash")
    add("wrong-sums-hash", "MESSAGE.txt's SHA256(SHA256SUMS) is wrong (signed that way)", sign_all(base_files(sums_sha="0" * 64)), "sums-hash")
    add("wrong-apk-hash", "SHA256SUMS lists a different APK hash from MESSAGE.txt", sign_all(base_files(sums_apk_sha="f" * 64)), "apk-hash")
    add("wrong-cert", "MESSAGE.txt names a certificate other than the pinned one", sign_all(base_files(cert=fixtures.OTHER_CERT_SHA256)), "cert")
    add("commit-mismatch", "The notice and MESSAGE.txt name different commits", sign_all(base_files(msg_commit=OTHER_COMMIT)), "chain-mismatch")
    hist = base_files(tag_prefix="V")
    old_zip, new_zip = sums.source_zip_name(TAG).encode(), sums.source_zip_name("V" + VERSION).encode()
    hist_apk = "Sentinel_V%s_production.apk" % VERSION
    hist["SHA256SUMS"] = hist["SHA256SUMS"].replace(old_zip, new_zip).replace(APK_NAME.encode(), hist_apk.encode())
    m = hist["MESSAGE.txt"]
    m = m.replace(b"Tag: " + TAG.encode(), b"Tag: V" + VERSION.encode())
    m = m.replace(b"SHA256(SHA256SUMS): " + sha(base_files()["SHA256SUMS"]).encode(), b"SHA256(SHA256SUMS): " + sha(hist["SHA256SUMS"]).encode())
    hist["MESSAGE.txt"] = m
    hist["UPDATE-NOTICE.txt"] = hist["UPDATE-NOTICE.txt"].replace(
        b"SHA256(MESSAGE.txt): " + sha(base_files()["MESSAGE.txt"]).encode(),
        b"SHA256(MESSAGE.txt): " + sha(m).encode()).replace(APK_NAME.encode(), hist_apk.encode())
    add("historical-uppercase-tag", "A release whose Tag uses the historical capital V, as V6.0.0 did; still accepted when verifying", sign_all(hist), "valid")
    add("wrong-repo", "The release names a different repository", sign_all(base_files(repo="github.com/example/sentinel-android")), "chain-mismatch")
    f = sign_all(base)
    f["UPDATE-NOTICE.txt"] = f["UPDATE-NOTICE.txt"].replace(b"\n", b"\r\n")
    add("crlf-notice", "The notice has CRLF line endings", f, "line-endings")
    f = sign_all(base)
    f["MESSAGE.txt"] = f["MESSAGE.txt"] + b"\n"
    add("trailing-newline-message", "MESSAGE.txt ends with a newline", f, "message-hash")
    # Parsing parity with the app's Kotlin parser, signed so only the notice rules decide.
    add("apk-bytes-13-digits", "APK bytes has 13 digits; the limit is 12",
        sign_all(base_files(notice_fields={"APK bytes": "1000000000000"})), "document-format")
    add("changelog-non-bmp-over-limit", "A changelog of 750 emoji: 752 code points but 1,502 UTF-16 code units, over the 1,500 limit",
        sign_all(base_files(changelog=["- " + "\U0001F600" * 750])), "document-format")
    arabic_indic = "".join(chr(0x0660 + int(c)) if c.isdigit() else c for c in notice.format_time(ISSUED))
    add("issued-arabic-indic-digits", "Issued is written with Arabic-Indic digits; only ASCII digits are accepted",
        sign_all(base_files(notice_fields={"Issued": arabic_indic})), "document-format")
    add("changelog-nel-line-end", "A changelog line ends with U+0085 (NEL), a C1 control, which the changelog refuses",
        sign_all(base_files(changelog=["- In-app updates over Tor\u0085", CHANGELOG[1]])), "document-format")
    add("changelog-bidi-override", "A changelog line contains U+202E (right-to-left override), a bidi control, which the changelog refuses",
        sign_all(base_files(changelog=["- In-app updates \u202erot revo\u202c", CHANGELOG[1]])), "document-format")
    return cases


def signature_cases():
    """Single-signature cases over one document, with the throwaway list."""
    doc = base_files()["MESSAGE.txt"].decode()
    c = []

    def add(case_id, description, sig, expect, document=doc, **extra):
        item = {"id": case_id, "description": description, "document": document, "signatureFile": sig.decode("utf-8", "surrogateescape"), "expect": expect}
        item.update(extra)
        c.append(item)

    code_a = ALICE.payment_code
    add("mobile-layout", "Ashigaru Mobile layout: text, blank line, BIP47 line", fixtures.sign_document(ALICE, doc, "mobile"), "valid", layout="mobile", signer="alice")
    add("desktop-layout", "Ashigaru Desktop layout: prefix line, text, blank line, BIP47 line", fixtures.sign_document(BOB, doc, "desktop"), "valid", layout="desktop", signer="bob")
    add("mobile-layout-carol", "Mobile layout from Carol", fixtures.sign_document(CAROL, doc, "mobile"), "valid", layout="mobile", signer="carol")
    add("desktop-layout-alice", "Desktop layout from Alice", fixtures.sign_document(ALICE, doc, "desktop"), "valid", layout="desktop", signer="alice")
    # Whitespace and indentation: synthetic JSON payloads, signed with throwaway keys.
    for case_id, signer, layout, indent, desc in (
        ("indented-json-2-spaces", ALICE, "mobile", 2, "Synthetic JSON payload indented with 2 spaces, mobile layout"),
        ("indented-json-4-spaces", BOB, "mobile", 4, "Synthetic JSON payload indented with 4 spaces, mobile layout"),
        ("indented-json-desktop", CAROL, "desktop", 4, "Synthetic JSON payload indented with 4 spaces, desktop layout"),
    ):
        payload = json.dumps({"release": {"name": "Sentinel", "channel": "stable"},
                              "notes": ["line one", "line two"], "blank": ""}, indent=indent)
        add(case_id, desc, fixtures.sign_document(signer, payload, layout), "valid", document=payload,
            layout=layout, signer=signer.id)
    split = json.dumps({"release": {"name": "Sentinel"}, "notes": ["line one"]}, indent=4)
    add("indented-json-split-bip47-line", "Synthetic indented JSON payload whose 'BIP47:' and code are on separate lines",
        fixtures.sign_text(ALICE, split + "\n\nBIP47:\n" + code_a), "layout", document=split, bitcoinMessageValid=True)
    add("body-only", "Signed text is the document alone, no BIP47 line", fixtures.sign_text(ALICE, doc), "layout")
    add("trailing-newline", "Newline after the BIP47 line", fixtures.sign_text(ALICE, doc + "\n\nBIP47: " + code_a + "\n"), "layout")
    add("single-newline", "One newline instead of a blank line before BIP47", fixtures.sign_text(ALICE, doc + "\nBIP47: " + code_a), "layout")
    add("two-blank-lines", "Two blank lines before BIP47 (document with a trailing newline)", fixtures.sign_text(ALICE, doc + "\n\n\nBIP47: " + code_a), "layout")
    add("split-bip47-line", "'BIP47:' and the code on separate lines", fixtures.sign_text(ALICE, doc + "\n\nBIP47:\n" + code_a), "layout")
    crlf = fixtures.sign_text(ALICE, (doc + "\n\nBIP47: " + code_a).replace("\n", "\r\n")).replace(b"\n", b"\r\n").replace(b"\r\r\n", b"\r\n")
    add("crlf", "CRLF line endings throughout", crlf, "line-endings")
    for case_id, prefix, desc in (
        ("desktop-prefix-lowercase", "Ashigaru bip47 signed message:\n", "Desktop prefix with changed case"),
        ("desktop-prefix-no-colon", "Ashigaru BIP47 signed message\n", "Desktop prefix without its colon"),
        ("desktop-prefix-changed-word", "Ashigaru BIP47 signed text:\n", "Desktop prefix with a changed word"),
        ("desktop-prefix-extra-newline", DESKTOP_PREFIX + "\n", "A blank line after the Desktop prefix"),
        ("other-prefix", "Sentinel signed message:\n", "An unknown first line"),
    ):
        add(case_id, desc, fixtures.sign_text(ALICE, prefix + doc + "\n\nBIP47: " + code_a), "layout")
    pre_crlf = fixtures.sign_text(ALICE, DESKTOP_PREFIX[:-1] + "\r\n" + doc + "\n\nBIP47: " + code_a)
    add("desktop-prefix-crlf", "Desktop prefix ending in CRLF", pre_crlf, "line-endings")
    add("desktop-trailing-newline", "Desktop layout with a newline after the BIP47 line", fixtures.sign_text(ALICE, DESKTOP_PREFIX + doc + "\n\nBIP47: " + code_a + "\n"), "layout")
    add("document-mismatch", "Valid signature over a different text", fixtures.sign_document(ALICE, doc.replace("Version: 6.1.0", "Version: 6.1.1").replace("Tag: v6.1.0", "Tag: v6.1.1")), "document-mismatch")
    sig = fixtures.sign_document(ALICE, doc).decode()
    tampered = sig.replace("Version: 6.1.0", "Version: 6.1.1")
    add("tampered-signed-text", "Signed text changed after signing, document changed to match", tampered.encode(), "bad-signature", document=doc.replace("Version: 6.1.0", "Version: 6.1.1"))
    add("unknown-code", "A payment code that isn't on the list", fixtures.sign_document(DAVE, doc), "unknown-code")
    add("testnet-address", "Address line is the code's testnet notification address", fixtures.sign_document(ALICE, doc, address=ALICE.testnet_address), "address-mismatch")
    add("child-1-address", "Signed with child 1 and its address, not the notification address", fixtures.sign_document(ALICE, doc, address=ALICE.address(1), key_index=1), "address-mismatch")
    add("wrong-key-pinned-address", "Signed with child 1 but claims the notification address", fixtures.sign_document(ALICE, doc, key_index=1), "bad-signature")
    add("other-signers-key", "Bob's key signs a text naming Alice's code", fixtures.sign_text(BOB, layouts.wrap("mobile", doc, code_a), address=ALICE.notification_address), "bad-signature")
    good = fixtures.sign_document(ALICE, doc)
    import base64 as b64
    sig_line = good.decode().split("\n")[-3]
    raw = b64.b64decode(sig_line)
    for case_id, header in (("uncompressed-header", raw[0] - 4), ("header-35", 35)):
        bad = good.decode().replace(sig_line, b64.b64encode(bytes([header]) + raw[1:]).decode())
        add(case_id, "Signature header %d" % header, bad.encode(), "bad-header")
    short = good.decode().replace(sig_line, b64.b64encode(raw[:64]).decode())
    add("short-signature", "64-byte signature", short.encode(), "signature-encoding")
    return c


def write(out_dir):
    os.makedirs(out_dir, exist_ok=True)
    signers_doc = {
        "warning": "TEST ONLY. Throwaway seeds derived from public strings. Never send funds to these keys or use them for a release.",
        "derivation": "seed = sha256(label string); payment code from m/47'/0'/0'; notification key is its child 0",
        "signers": [
            {"id": s.id, "name": s.name, "listed": s is not DAVE,
             "seedLabel": "sentinel-release throwaway test signer %s (test only, never use for funds)" % lbl,
             "seedHex": s.seed.hex(), "paymentCode": s.payment_code,
             "notificationAddress": s.notification_address, "testnetNotificationAddress": s.testnet_address,
             "child1Address": s.address(1)}
            for s, lbl in ((ALICE, "A"), (BOB, "B"), (CAROL, "C"), (DAVE, "D"))
        ],
    }
    dump(os.path.join(out_dir, "throwaway-signers.json"), signers_doc)
    dump(os.path.join(out_dir, "signer-list.throwaway.json"), fixtures.signer_list_json())
    sigs = signature_cases()
    headers = sorted({c["signatureFile"] and int.from_bytes(__import__("base64").b64decode(c["signatureFile"].split("\n")[-3])[:1], "big") for c in sigs if c["expect"] == "valid"})
    dump(os.path.join(out_dir, "signatures.throwaway.json"), {
        "format": 1, "signerList": "signer-list.throwaway.json",
        "validHeaders": headers, "cases": sigs,
    })
    rel_dir = os.path.join(out_dir, "releases")
    if os.path.isdir(rel_dir):
        shutil.rmtree(rel_dir)
    for case_id, description, files, expect, opts in release_cases():
        d = os.path.join(rel_dir, case_id)
        os.makedirs(d)
        for name, data in files.items():
            with open(os.path.join(d, name), "wb") as fh:
                fh.write(data)
        meta = {"description": description, "expect": expect, "now": opts.get("now", NOW),
                "expectedCert": fixtures.TEST_CERT_SHA256, "repo": message.common.REPO, "signerList": "../../signer-list.throwaway.json"}
        for k in ("minIssued", "minVersion", "installedVersion"):
            if k in opts:
                meta[k] = opts[k]
        dump(os.path.join(d, "case.json"), meta)


def dump(path, obj):
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(obj, fh, indent=2, ensure_ascii=False)
        fh.write("\n")


if __name__ == "__main__":
    write(sys.argv[1] if len(sys.argv) > 1 else fixtures.VECTORS_DIR)
