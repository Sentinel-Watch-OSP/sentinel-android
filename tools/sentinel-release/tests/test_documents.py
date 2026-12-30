import datetime
import unittest

import fixtures  # noqa: F401
from sentinel_release import sums
from sentinel_release.documents import common, message, notice
from sentinel_release.errors import ReleaseError

UTC = datetime.timezone.utc
H = "ab" * 32
COMMIT = "cd" * 20


def make_notice(**kw):
    args = dict(repo=common.REPO, channel="stable", version="6.1.0", commit=COMMIT, message_sha256=H,
                apk_file="Sentinel_v6.1.0_production.apk", apk_bytes=58269082,
                issued=datetime.datetime(2027, 1, 15, 12, tzinfo=UTC), security_fix="no",
                min_supported="6.0.0", signer_list="unchanged", changelog=["- First line", "- Second line"])
    args.update(kw)
    return notice.build(**args)


class MessageTest(unittest.TestCase):
    def test_exact_lines(self):
        msg = message.build(common.REPO, "6.1.0", COMMIT, H, H, H)
        self.assertEqual(msg.render().split("\n"), [
            "Sentinel release attestation",
            "Repo: github.com/Sentinel-Watch-OSP/sentinel-android",
            "Version: 6.1.0",
            "Tag: v6.1.0",
            "Commit: " + COMMIT,
            "SHA256(SHA256SUMS): " + H,
            "APK SHA256: " + H,
            "Signing cert SHA256: " + H,
        ])
        self.assertFalse(msg.render().endswith("\n"))

    def test_strict_parse(self):
        good = message.build(common.REPO, "6.1.0", COMMIT, H, H, H).render()
        bad_inputs = [
            good + "\n",
            good.replace("\n", "\r\n"),
            good.replace("Tag: v6.1.0", "Tag: V6.1.1"),
            good.replace("Tag: v6.1.0", "Tag: v6.1.0-dojobay.1"),
            good.replace("Version: 6.1.0", "Version: 6.01.0"),
            good + "\nExtra: field",
            good.replace("APK SHA256: ", "APK SHA256:  "),
            good.replace("Commit: " + COMMIT, "Commit: " + COMMIT[:39]),
            good.replace("Signing cert SHA256: " + H, "Signing cert SHA256: " + H.upper()),
            "\n".join(good.split("\n")[:1] + good.split("\n")[2:3] + good.split("\n")[1:2] + good.split("\n")[3:]),
        ]
        message.parse(good.encode())
        for bad in bad_inputs:
            with self.assertRaises(ReleaseError):
                message.parse(bad.encode())
        with self.assertRaises(ReleaseError) as cm:
            message.parse(b"\xff" + good.encode())
        self.assertEqual(cm.exception.code, "encoding")

    def test_version_code(self):
        self.assertEqual(common.version_code("6.1.0"), 60100000)
        self.assertEqual(common.version_code("6.0.0"), 60000000)
        self.assertEqual(common.version_code("12.3.4"), 120304000)


class NoticeTest(unittest.TestCase):
    def test_fields_in_order_and_expiry(self):
        n = make_notice()
        lines = n.render().split("\n")
        self.assertEqual(lines[0], "Sentinel update notice")
        self.assertEqual([l.split(":")[0] for l in lines[1:14]], list(notice.KEYS))
        self.assertEqual(n.fields["Issued"], "2027-01-15T12:00:00Z")
        self.assertEqual(n.fields["Expires"], "2027-07-14T12:00:00Z")
        self.assertEqual(lines[14:], ["Changelog:", "- First line", "- Second line"])
        notice.parse(n.render().encode())

    def test_reissue_keeps_everything_but_the_dates(self):
        old = make_notice()
        new = notice.reissue(old, datetime.datetime(2027, 6, 13, 12, tzinfo=UTC))
        for key in notice.KEYS:
            if key not in ("Issued", "Expires"):
                self.assertEqual(new.fields[key], old.fields[key])
        self.assertEqual(new.changelog, old.changelog)
        self.assertEqual(new.fields["Expires"], "2027-12-10T12:00:00Z")
        with self.assertRaises(ReleaseError):
            notice.reissue(old, datetime.datetime(2027, 1, 1, tzinfo=UTC))

    def test_changelog_limits(self):
        for bad in ([], ["no dash"], ["- ok", ""], ["- x"] * 21, ["- " + "x" * 1500], ["-  "], ["- trailing "]):
            with self.assertRaises(ReleaseError):
                make_notice(changelog=bad)

    def test_rejects(self):
        good = make_notice().render()
        for bad in (
            good.replace("Channel: stable", "Channel: beta"),
            good.replace("Security fix: no", "Security fix: maybe"),
            good.replace("Signer list: unchanged", "Signer list: same"),
            good.replace("Minimum supported version: 6.0.0", "Minimum supported version: 6.2.0"),
            good.replace("Expires: 2027-07-14T12:00:00Z", "Expires: 2027-07-15T12:00:00Z"),
            good.replace("APK bytes: 58269082", "APK bytes: 058269082"),
            good.replace("APK file: Sentinel_v6.1.0_production.apk", "APK file: ../evil.apk"),
            good.replace("Changelog:", "Changelog:\n"),
            good.replace("Channel: stable\n", "") ,
            good.replace("Repo:", "Unknown: x\nRepo:"),
            good + "\n",
        ):
            with self.assertRaises(ReleaseError):
                notice.parse(bad.encode())

    def test_apk_bytes_match_the_app(self):
        good = make_notice().render()
        notice.parse(good.replace("APK bytes: 58269082", "APK bytes: 999999999999").encode())
        for value in ("1000000000000", "0058269082", "0", "", "+58269082", "-1", "5826 9082", "58269082.0",
                      "\u0665\u0668\u0662\u0666\u0669\u0660\u0668\u0662", "\u00b2", "\uff15"):
            with self.subTest(value=value):
                with self.assertRaises(ReleaseError) as cm:
                    notice.parse(good.replace("APK bytes: 58269082", "APK bytes: " + value).encode())
                self.assertEqual(cm.exception.code, "document-format")
        with self.assertRaises(ReleaseError):
            make_notice(apk_bytes=10 ** 12)

    def test_only_ascii_digits_in_times(self):
        good = make_notice().render()
        arabic_indic = "".join(chr(0x0660 + int(c)) if c.isdigit() else c for c in "2027-01-15T12:00:00Z")
        for field in ("Issued", "Expires"):
            line = [l for l in good.split("\n") if l.startswith(field + ": ")][0]
            for value in (arabic_indic, "\u0968027-01-15T12:00:00Z", "2027-01-15T12:00:0\u06f0Z"):
                with self.subTest(field=field, value=value):
                    with self.assertRaises(ReleaseError) as cm:
                        notice.parse(good.replace(line, field + ": " + value).encode())
                    self.assertEqual(cm.exception.code, "document-format")
        with self.assertRaises(ReleaseError):
            notice.parse_time(arabic_indic, "--now")

    def test_changelog_length_counts_utf16_code_units_like_the_app(self):
        emoji = "\U0001F600"
        # 750 emoji: 752 code points, but 1,502 UTF-16 code units, which the app refuses.
        over = make_notice().render().split("\nChangelog:\n")[0] + "\nChangelog:\n- " + emoji * 750
        self.assertEqual(len("- " + emoji * 750), 752)
        with self.assertRaises(ReleaseError) as cm:
            notice.parse(over.encode())
        self.assertEqual(cm.exception.code, "document-format")
        with self.assertRaises(ReleaseError):
            make_notice(changelog=["- " + emoji * 750])
        make_notice(changelog=["- " + emoji * 749])  # exactly 1,500 code units
        make_notice(changelog=["- " + "\u00e9" * 1498])  # BMP characters count once

    def test_whitespace_and_controls_match_the_app(self):
        # NEL (U+0085) is whitespace to Python's strip() but not to Kotlin's trim().
        self.assertEqual(common.parse_fields(["Key: value\u0085"], ["Key"], "x"), {"Key": "value\u0085"})
        for pad in ("\u00a0", "\u2028", "\u2029", "\u3000", "\u2007", "\u202f", "\t"):
            with self.subTest(pad=repr(pad)):
                with self.assertRaises(ReleaseError):
                    common.parse_fields(["Key: value" + pad], ["Key"], "x")
                with self.assertRaises(ReleaseError):
                    common.parse_fields(["Key: " + pad + "value"], ["Key"], "x")
        # Characters next to the refused ranges stay ordinary text.
        accepted = ["- zero width \u200b and joiner \u200d", "- a\u00a0b and a\u202fb", "- \u2065 and \u206a",
                    "- \u061b and \u061d", "- \u05e9\u05dc\u05d5\u05dd"]
        make_notice(changelog=accepted)
        # Kotlin's isBlank() and trimEnd(), not Python's.
        for bad in ("- \u00a0", "- text\u00a0", "- text\u2028", "- \u3000"):
            with self.subTest(bad=repr(bad)):
                with self.assertRaises(ReleaseError):
                    make_notice(changelog=[bad])
        # ASCII controls and DEL stay refused.
        good = make_notice().render()
        for c in ("\x00", "\x1b", "\x1f", "\x7f", "\t"):
            with self.subTest(control=repr(c)):
                with self.assertRaises(ReleaseError) as cm:
                    notice.parse(good.replace("- First line", "- First" + c + "line").encode())
                self.assertEqual(cm.exception.code, "document-format")

    def test_changelog_refuses_c1_and_bidi_controls(self):
        refused = (list(range(0x80, 0xA0)) + list(range(0x202A, 0x202F)) + list(range(0x2066, 0x206A))
                   + [0x200E, 0x200F, 0x061C])
        self.assertEqual(len(refused), 32 + 5 + 4 + 3)
        good = make_notice().render()
        for cp in refused:
            c = chr(cp)
            for line in ("- Fixes" + c, "- " + c + "text", "- a " + c + " b"):
                with self.subTest(cp="U+%04X" % cp, at=line.index(c)):
                    with self.assertRaises(ReleaseError) as cm:
                        make_notice(changelog=[line])
                    self.assertEqual(cm.exception.code, "document-format")
            with self.subTest(cp="U+%04X" % cp, parse=True):
                with self.assertRaises(ReleaseError) as cm:
                    notice.parse(good.replace("- First line", "- First" + c + "line").encode())
                self.assertEqual(cm.exception.code, "document-format")

    def test_signature_file_cap_bounds_the_notice(self):
        # 20 lines of 70 characters fits; a changelog of 1,500 multi-byte
        # characters would not fit in a 4 KiB signature file.
        make_notice(changelog=["- " + "x" * 68] * 20)
        with self.assertRaises(ReleaseError) as cm:
            make_notice(changelog=["- " + "\u4e2d" * 146] * 10)
        self.assertEqual(cm.exception.code, "size")


class SumsTest(unittest.TestCase):
    def test_render_and_parse(self):
        text = sums.render({"Sentinel_v6.1.0_production.apk": H, "sentinel-android-v6.1.0-source.zip": "ef" * 32})
        self.assertEqual(text, "%s  Sentinel_v6.1.0_production.apk\n%s  sentinel-android-v6.1.0-source.zip\n" % (H, "ef" * 32))
        self.assertEqual(len(sums.parse(text.encode())), 2)

    def test_rejects(self):
        z = "ef" * 32 + "  sentinel-android-v6.1.0-source.zip\n"
        a = H + "  Sentinel_v6.1.0_production.apk\n"
        for bad, code in (
            (a, "sums-format"),
            (a + H + "  Other.apk\n" + z, "sums-format"),
            (z + a, "sums-format"),
            ((a + z).replace("\n", "\r\n"), "line-endings"),
            ((a + z)[:-1], "sums-format"),
            (a + z + "\n", "sums-format"),
            (H + " *Sentinel_v6.1.0_production.apk\n" + z, "sums-format"),
        ):
            with self.assertRaises(ReleaseError) as cm:
                sums.parse(bad.encode())
            self.assertEqual(cm.exception.code, code, bad)
        two_apks = H + "  A.apk\n" + H + "  B.apk\n" + z
        with self.assertRaises(ReleaseError) as cm:
            sums.parse(two_apks.encode())
        self.assertEqual(cm.exception.code, "extra-apk")


class TagStyleTest(unittest.TestCase):
    def test_lowercase_default(self):
        self.assertEqual(common.TAG_PREFIX, "v")
        self.assertEqual(common.tag_for("6.1.0"), "v6.1.0")
        self.assertEqual(message.build(common.REPO, "6.1.0", COMMIT, H, H, H).tag, "v6.1.0")
        self.assertEqual(make_notice().fields["Tag"], "v6.1.0")
        self.assertEqual(common.parse_tag("v6.1.0"), ("6.1.0", False))

    def test_historical_uppercase_accepted_when_verifying(self):
        self.assertTrue(common.tag_matches_version("V6.1.0", "6.1.0"))
        self.assertEqual(common.parse_tag("V6.0.0"), ("6.0.0", True))
        good = message.build(common.REPO, "6.1.0", COMMIT, H, H, H).render()
        self.assertEqual(message.parse(good.replace("Tag: v6.1.0", "Tag: V6.1.0").encode()).tag, "V6.1.0")
        n = make_notice().render()
        self.assertEqual(notice.parse(n.replace("Tag: v6.1.0", "Tag: V6.1.0").encode()).tag, "V6.1.0")
        # A re-issued historical notice keeps its tag.
        old = notice.parse(n.replace("Tag: v6.1.0", "Tag: V6.1.0").encode())
        self.assertEqual(notice.reissue(old, datetime.datetime(2027, 6, 13, tzinfo=UTC)).tag, "V6.1.0")
        self.assertEqual(len(sums.parse(sums.render({"Sentinel_v6.1.0_production.apk": H, "sentinel-android-V6.1.0-source.zip": H}).encode())), 2)

    def test_notice_copies_the_message_tag(self):
        n = make_notice(tag="V6.1.0")
        self.assertEqual(n.fields["Tag"], "V6.1.0")
        notice.parse(n.render().encode())
        with self.assertRaises(ReleaseError):
            make_notice(tag="v6.1.0-dojobay.1")

    def test_tag_must_match_version(self):
        for tag in ("V6.1.1", "v6.1.1", "6.1.0", "vv6.1.0", "V6.1.0 ", "v６.1.0"):
            self.assertFalse(common.tag_matches_version(tag, "6.1.0"), tag)

    def test_release_candidate_tags_rejected(self):
        # Release candidates keep the -dojobay.N suffix with a lowercase v
        # (v6.1.0-dojobay.1) but are pre-releases, never in a stable notice.
        for tag in ("v6.1.0-dojobay.1", "V6.1.0-dojobay.1", "v6.1.0-dojobay.0"):
            with self.assertRaises(ReleaseError):
                common.parse_tag(tag)
            self.assertFalse(common.tag_matches_version(tag, "6.1.0"))
        n = make_notice().render()
        with self.assertRaises(ReleaseError):
            notice.parse(n.replace("Tag: v6.1.0", "Tag: v6.1.0-dojobay.1").encode())


if __name__ == "__main__":
    unittest.main()
