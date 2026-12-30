# Release signing test vectors

Shared vectors for every implementation of the release signature rules: `tools/sentinel-release`, the in-app updater, the onion mirror and `verify-release.sh`. Each case gives its inputs and the expected result, either `valid` or an error code (see `tools/sentinel-release/sentinel_release/errors.py`), so implementations can agree on why something fails, not just that it fails.

| File | What it holds |
|---|---|
| `signer-list.throwaway.json` | A 2-of-3 signer list of throwaway test signers, in the schema of `docs/release-signers.md` |
| `throwaway-signers.json` | The throwaway seeds, payment codes and addresses behind it, plus an unlisted fourth signer. **Test only:** the seeds come from public strings; never send funds to them |
| `signatures.throwaway.json` | Single signature files over one document: both accepted layouts, header bytes 31 and 32, every layout, address, header and signature rejection, and synthetic indented JSON payloads for whitespace and indentation coverage |
| `real-signatures.json` | Real Ashigaru Mobile and Ashigaru Desktop signatures from a listed release signer over a short plain text, checked against `docs/release-signers.md`, with their provenance |
| `releases/<case>/` | Complete sets of signed release files (`UPDATE-NOTICE.txt`, `MESSAGE.txt`, `SHA256SUMS` and signature files) with a `case.json` giving the time, optional `minIssued`, `minVersion` and `installedVersion`, the expected certificate and the expected result |

The release cases use the lowercase tag style settled in #823: `Tag: v6.1.0`, and the source zip `sentinel-android-v6.1.0-source.zip`. `historical-uppercase-tag` is a valid release whose `Tag` and source zip use the capital `V` that `V6.0.0` used; it shows that verification still accepts that form. APK file names follow the published release assets, `Sentinel_<tag>_production.apk`: `Sentinel_v6.1.0_production.apk` in the lowercase cases, and `Sentinel_V6.1.0_production.apk` in `historical-uppercase-tag`, as in the published `Sentinel_V6.0.0_production.apk`.

Five release cases pin down parsing parity with the app's Kotlin parser: `apk-bytes-13-digits` (`APK bytes` is at most 12 digits), `changelog-non-bmp-over-limit` (the 1,500 changelog limit counts UTF-16 code units, so 750 emoji are 1,502), `issued-arabic-indic-digits` (ASCII digits only), `changelog-nel-line-end` (U+0085 is a C1 control, which the changelog refuses) and `changelog-bidi-override` (U+202E is a bidi control, which the changelog refuses).

Signed texts are stored as JSON strings, so their bytes (LF line endings, indentation, no trailing newline) are exact.

## Real vectors

Real-wallet vectors are kept only where the signed payload has no unrelated operational material. Both remaining vectors sign the same short plain text, `Sentinel ...` over three lines, which has no operational fields. There is no exception.

| Vector | Source | Layout, header |
|---|---|---|
| `ashigaru-mobile-max` | A real Ashigaru Mobile signature (PayNym, Sign message) from the signer, Dec 2026 | mobile, 31 |
| `ashigaru-desktop-max` | A real Ashigaru Desktop export from the signer, Dec 2026, copied byte for byte (sha256 `14fe7656c15e7d726dd1b2426a35c84f9184cd7bd385199cc0c7fa0d1aaa0b48`). Its signed text starts with `Ashigaru BIP47 signed message:` | desktop, 32 |

Earlier versions also held four real signatures over directory listings: `dojobay-operator-max` (a Dojo Bay onion URL), and `pasted-tetragrammalol`, `pasted-wanderingking` and `dojobay-seed-split-bip47-max` (Dojo pairing blocks with API keys and onion URLs). Those payloads were unrelated to releases, so the vectors were removed. The coverage they gave is now in `signatures.throwaway.json`, signed with the throwaway keys:

| Vector | What it covers |
|---|---|
| `indented-json-2-spaces` | A synthetic JSON payload indented with 2 spaces, mobile layout |
| `indented-json-4-spaces` | A synthetic JSON payload indented with 4 spaces, mobile layout |
| `indented-json-desktop` | A synthetic JSON payload indented with 4 spaces, desktop layout |
| `indented-json-split-bip47-line` (negative) | A synthetic indented JSON payload whose `BIP47:` line is split over two lines. It verifies as a plain Bitcoin signed message, and release rules must still reject it as a `layout` error |

Each real signature file carries the signer's payment code on its `BIP47:` line and their mainnet notification address on its `Address:` line. Both are public and pinned in `docs/release-signers.md`.

### Allowlist for locator and wallet material

`public-material-allowlist.json` lists every bitcoin address, payment code, 64-hex value that isn't the SHA-256 of a committed file, `.onion` host and apikey field in this directory, in `tools/sentinel-release/tests/` and in `docs/release-signers.md`, with the reason each one stays. `tools/sentinel-release/tests/test_public_material.py` fails if anything else appears, including extended keys (xpub, ypub, zpub, tpub and similar) and bech32 addresses, or if an allowlist entry is no longer present. No `.onion` host or apikey field remains in the scanned files.

Every tamper and threshold case uses the throwaway signers only.

## Regenerating

```sh
python3 tools/sentinel-release/tests/gen_vectors.py
```

Signing is deterministic (RFC 6979), so this reproduces the committed throwaway files exactly, and the tests fail if they drift. `real-signatures.json` is data and isn't regenerated.
