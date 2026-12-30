# sentinel-release

A small command-line tool for Sentinel release files. It builds `SHA256SUMS`, `MESSAGE.txt` and `UPDATE-NOTICE.txt`, and verifies a release with the same rules a future in-app updater will use. Sentinel 6.1 does not include an in-app updater. It runs offline, needs only Python 3.9 or later (standard library only) and never holds a key. The only network access is `verify --remote`, which talks to the onion mirror through Tor and nothing else.

## Commands

Run it from the repository root as `tools/sentinel-release/sentinel-release` (or `python3 tools/sentinel-release/sentinel-release`).

```sh
# 1. SHA256SUMS for the signed APK and the source zip
tools/sentinel-release/sentinel-release sums --apk Sentinel_v6.1.0_production.apk --source-zip sentinel-android-v6.1.0-source.zip

# 2. MESSAGE.txt (spec 7.1). Reads the package, versionCode and signer cert from the APK
tools/sentinel-release/sentinel-release message --apk Sentinel_v6.1.0_production.apk --tag v6.1.0 --commit <full commit hash>

# 3. UPDATE-NOTICE.txt (spec 7.2). Expires is 180 days after Issued
tools/sentinel-release/sentinel-release notice --changelog changelog.txt [--security-fix yes] [--signer-list changed]

# Heartbeat: keep everything but the dates
tools/sentinel-release/sentinel-release notice --reissue UPDATE-NOTICE.txt -o UPDATE-NOTICE.txt --force

# 4. Before signing: everything except the signature threshold, plus the source zip against the tag (prints PREPARED, never OK)
tools/sentinel-release/sentinel-release verify <release dir> --prepare --git-dir .

# After signing: the app's rules, in the app's order. Needs apksigner on PATH
tools/sentinel-release/sentinel-release verify <release dir> [--json]

# Metadata only: skips apksigner, and never prints OK
tools/sentinel-release/sentinel-release verify <release dir> --metadata-only

# After the mirror picks it up: compare the onion's bytes with the local signed files, over Tor
tools/sentinel-release/sentinel-release verify <release dir> --remote http://<v3 onion>.onion [--tor-socks 127.0.0.1:9050]

# Check and print the pinned signer list
tools/sentinel-release/sentinel-release signers
```

## Release tags

Release tags use a lowercase `v`: `v<major>.<minor>.<patch>`, so 6.1.0 is `v6.1.0` (settled in #823). `message` and `notice` write `Tag: v6.1.0`, and the source zip is named `sentinel-android-v6.1.0-source.zip`. `message --tag` refuses a capital `V`.

When verifying, a `Tag` with the historical capital `V` (`V5.2.0` or `V6.0.0`, as those releases were tagged) is still accepted in `MESSAGE.txt` and `UPDATE-NOTICE.txt`, and so is a source zip named with it. The notice and `MESSAGE.txt` must still name the same tag, and `--prepare` looks up the tag exactly as written.

Release candidates are tagged `v<major>.<minor>.<patch>-dojobay.N`, for example `v6.1.0-dojobay.1`. They're published as pre-releases and never appear in the stable notice, so the tool rejects them.

APK file names follow the published release assets, `Sentinel_<tag>_production.apk`, for example `Sentinel_v6.1.0_production.apk` (and `Sentinel_V6.0.0_production.apk` for the historical `V6.0.0`). The tool takes the APK name as given rather than deriving or checking it against the tag: `SHA256SUMS` and the notice's `APK file` must name the same file, which must be a plain `.apk` name.

A future in-app updater will build each download URL from the onion address compiled into the app plus the tag from the notice, under `/releases/<tag>/`. It will check that the tag is `v<major>.<minor>.<patch>`, and that the file name matches a fixed pattern, so a mirror can't point it at another host or path.

A release directory holds the APK, the source zip, `SHA256SUMS`, `MESSAGE.txt`, `UPDATE-NOTICE.txt` and the signature files, named `RELEASE-BIP47-SIGNATURE.<id>.txt` and `UPDATE-NOTICE-BIP47-SIGNATURE.<id>.txt` with the ids from `docs/release-signers.md`.

## What verify checks

In this order, stopping at the first failure:

1. The signer list in `docs/release-signers.md` matches its schema and its table, and each address is what its payment code derives to.
2. `UPDATE-NOTICE.txt` is well formed and has valid signatures from at least 2 different pinned payment codes.
3. The notice's `Repo` and `Channel`, that it hasn't expired, and optionally that `Issued` isn't older than `--min-issued` and the version isn't below `--min-version` or not above `--installed-version`.
4. `MESSAGE.txt` matches `SHA256(MESSAGE.txt)` and has valid signatures from at least 2 different pinned codes (they can be different people from the notice's signers).
5. The notice and `MESSAGE.txt` agree on repo, version, tag and commit.
6. `SHA256SUMS` matches `SHA256(SHA256SUMS)`, lists exactly one APK (the one the notice names) and the source zip, and the APK hash equals `APK SHA256`.
7. `Signing cert SHA256` is the pinned production certificate (`--cert` to override).
8. Unless `--signed-only`: exactly one APK in the directory, its size and hash, package, versionCode (`major × 10000000 + minor × 100000 + patch × 1000`) and signing certificate, and the source zip hash. If `apksigner` is on `PATH`, it also checks the APK's signatures, and every signer certificate digest it prints must be the one certificate (more than one is `rotation-unsupported`); otherwise it fails with `apksigner-missing`. `--metadata-only` skips this check; its success line is `METADATA ONLY: not full verification ...`, never `OK`, and `--json` reports `metadataOnly: true` and `fullVerification: false`. `--signed-only` checks only the signed files and skips the APK; its success line is `SIGNED FILES ONLY: not full verification ...`, never `OK`, and `--json` reports `signedOnly: true` and `fullVerification: false`. `fullVerification` is true only when verification succeeded, met the signature threshold and checked the APK with apksigner; `--json` always includes `metadataOnly` and `signedOnly`.
9. With `--prepare`: the signature threshold is skipped, the tag resolves to `Commit`, and the source zip holds exactly the tree at that commit (paths, contents, executable bits). A zip that repeats a path, or has an entry that isn't a plain relative path (an empty, `.` or `..` segment, or a backslash), is refused, even when the last copy of a repeated path matches. The release is prepared, not verified: the success line is `PREPARED: not verified ...`, never `OK`, and `--json` reports `prepared: true`, `ok: false` and `fullVerification: false`. The exit code is 0 when the preparation checks pass.

The output lists how many valid signatures each signed document has against the threshold (`thresholds` and `thresholdMet` in `--json`). `fullVerification` and `OK` need the threshold met for both documents.

The output lists each signature file with its signer, the layout it used (`mobile` or `desktop`), the header byte and the address, or why it was rejected. `--json` gives the same as JSON.

## Signature files

A signature file is a standard Bitcoin signed-message block, capped at 4 KiB, UTF-8 with LF line endings:

```
-----BEGIN BITCOIN SIGNED MESSAGE-----
<signed text>
-----BEGIN BITCOIN SIGNATURE-----
Version: Bitcoin-qt (1.0)
Address: <the signer's mainnet notification address>

<base64 of a 65-byte signature>
-----END BITCOIN SIGNATURE-----
```

The signed text must be one of exactly two layouts, with the released file byte for byte as `<text>`, and no trailing newline:

| Layout | Signed text | Made by |
|---|---|---|
| `mobile` | `<text>`, a blank line, `BIP47: <code>` | Ashigaru Mobile |
| `desktop` | `Ashigaru BIP47 signed message:`, `<text>`, a blank line, `BIP47: <code>` | Ashigaru Desktop |

The list is deliberately kept in one place, `sentinel_release/layouts.py`, together with the shared vectors, and the two layouts are frozen per ADR 0002 (#823). Anything else is rejected with a distinct reason: another or altered first line, the code on its own line after `BIP47:`, a missing or extra blank line, or a trailing newline (`layout`); a carriage return anywhere (`line-endings`); a valid layout around a different text (`document-mismatch`); and a signature that doesn't recover to the address (`bad-signature`).

The code on the `BIP47:` line must be on the pinned list, the `Address` line must be that code's pinned **mainnet** notification address, the signature must be exactly 65 bytes with a compressed-key header (31 to 34), and the recovered key's address must equal the pinned address. Each code counts once, and a file named for one signer that carries another signer's code is rejected.

`MESSAGE.txt` and `UPDATE-NOTICE.txt` are written without a trailing newline, so the signed text is the file's exact bytes followed by the wallet's blank line and `BIP47:` line.

## Tests

From the repository root, offline:

```sh
python3 -m unittest discover -s tools/sentinel-release/tests
```

The tests run every shared vector in `test-vectors/release-signing/` (see its README), check that the committed throwaway vectors match `tests/gen_vectors.py`, and build, sign (with throwaway keys), verify and break a release end to end. To cross-check the APK reader against `apksigner` on a real APK, set `SENTINEL_RELEASE_REAL_APK=/path/to.apk`.

## Design notes

- `signedmsg.py` is the signing and verification core and knows nothing about which documents are signed. `documents/message.py` and `documents/notice.py` only define fields, and `verify.SIGNED_DOCUMENTS` is the one place that says which texts need the threshold. Moving the notice's fields into `MESSAGE.txt`, or dropping the notice, stays a local change.
- secp256k1, Base58 and BIP32/BIP47 derivation are small pure-Python implementations in this directory. They only handle public data during verification. The signing function exists to make throwaway test vectors and isn't exposed on the command line.
- The tool reads the APK's v2, v3 and v3.1 (`0x1B93AD61`) signing blocks, and every signer in each. Key rotation is unsupported: if the blocks don't all name one and the same signer certificate, or a v3 or v3.1 signer carries a proof-of-rotation lineage or a rotation minimum SDK attribute, `message` refuses the APK and `verify` fails with `rotation-unsupported`, in full and metadata-only mode alike. This covers `apksigner`'s default rotation, which keeps the old signer in v2 and v3 and puts the new one in v3.1. `MESSAGE.txt` names the one signer certificate.
- The document parsers follow the app's Kotlin parser, so the tool and the app accept the same notice bytes: the changelog limit of 1,500 counts UTF-16 code units (an emoji counts as 2), `APK bytes` is at most 12 digits, numbers and times take ASCII digits only, and trimming and blank checks use Kotlin's whitespace (so U+0085 is not whitespace). Like the app, they refuse U+0000 to U+001F and U+007F anywhere, and in the changelog they also refuse C1 controls (U+0080 to U+009F, including NEL) and the bidi controls U+202A to U+202E, U+2066 to U+2069, U+200E, U+200F and U+061C, so the changelog the app shows reads the same as the signed text. The rules are in `sentinel_release/apptext.py`.
