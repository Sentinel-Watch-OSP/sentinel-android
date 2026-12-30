# ADR 0002: In-app updates

- Status: Proposed. It becomes Accepted when this ADR merges.
- Date: 2026-12-12
- Updated: 2026-12-13, after maintainer review: recorded the decisions on Tor for the update check, the signature check on the downloaded APK, tag style, CI signing and Hide as Tasks
- Updated: 2026-12-15, after the second review round: froze the accepted signature layouts, froze the signed `Repo` value, made rotated APKs unsupported, and added the checklist of items that block the first in-app release
- Updated: 2026-12-17, after later review rounds: qualified the stolen-key wording, called #824's split-line vector synthetic, included v3.1, a proof-of-rotation lineage and a rotation minimum SDK attribute in the rotation definition, said rotated APKs are rejected in every case, dropped the statements that `docs/release-signers.md` doesn't exist yet, and noted that rotation doesn't revoke a stolen key on API 24 to 27
- Target release: 6.1 or later. This isn't part of 6.0.0, and there is no 6.0.1.
- Code reviewed: `master` at `353262b62e07c03db47aef6f517334dac535988d` (#799, committed 2026-12-11), which includes #795, #796, #799, #806 and #816
- Source: the Sentinel in-app updates design spec, version 4 of 3 December 2026 (referred to below as "the spec")
- Scope of this change: documentation only. No product code changes.

## Context

Sentinel users update today through Obtainium, or by downloading the APK from GitHub Releases or the Sentinel Watch site. Nothing in the app tells them a new release exists, and nothing inside the app checks who approved a release. Android checks only one thing on an update: that the new APK is signed with the same certificate as the installed one.

The proposal is an in-app updater. Sentinel checks over Tor, against an onion mirror, whether there's a newer release, shows what changed, and installs it only after the user agrees on Android's own confirmation screen. The check doesn't reveal who is checking or which version they run. No single maintainer, compromised GitHub account, compromised mirror or network attacker should be able to get a bad APK installed through it.

This ADR records the design, the decisions already taken on 26 November and 3 December 2026, the maintainers' decisions of 13 December 2026, the proposals still to be confirmed, and everything in the spec that doesn't fit the code on `master` or Android's rules for API 24 to 34.

### What the code looks like today

These points were checked against the commit above:

- **No updater exists.** `app/src/main` has no `PackageInstaller`, `REQUEST_INSTALL_PACKAGES`, `getPackageArchiveInfo`, `GET_SIGNATURES`, `GET_SIGNING_CERTIFICATES` or `hasSigningCertificate`. Nothing checks release signatures.
- **Build targets.** `app/build.gradle` sets `minSdkVersion 24`, `targetSdkVersion 33` and `compileSdkVersion 35`. The production `applicationId` is `com.samourai.sentinel`; staging is `com.samourai.sentinel.staging` (Sentinel Beta). Release builds run R8 (`minifyEnabled true`) with `debuggable false`.
- **versionCode.** A tagged build packs `major * 10000000 + minor * 100000 + patch * 1000 + sequence`, where the sequence is N in `-dojobay.N`. Major is capped at 200, minor and patch at 99, and the sequence at 999. The tagged version name must match `MAJOR.MINOR.PATCH` or `MAJOR.MINOR.PATCH-dojobay.N` (#608). An untagged production build is refused, because its fallback versionCode (55) would be a downgrade from V5.2.0 (56). So 6.1.0 packs to 60100000, which matches the spec.
- **Signing in Gradle.** No keystore is committed. A `ciRelease` signing config is attached to the `release` build type, for both flavors, whenever `CI_RELEASE_KEYSTORE` and its three passwords are set in the environment. There's no v1/v2/v3 scheme setting, so AGP's defaults apply.
- **Lint and dex gates.** `lint { abortOnError = false; checkReleaseBuilds = false; fatal += 'NewApi' }`, and `-Psentinel.lintNewApiOnly=true` turns it into a NewApi-only, fail-on-error pass. CI runs that pass on `lintStagingDebug`, `scripts/lint-newapi-java-libraries.sh` for the Java-library modules, and `scripts/check-newapi-suppressions.py`. `scripts/check-release-dex.py` fails a release APK whose dex gains a logcat call (or a Tor log-level reference) outside a reviewed allowlist.
- **CI workflow.** `.github/workflows/build-staging-apk.yml` runs on pushes to a few branches, on pull requests, and on tags matching `v*`. It ignores changes to `**.md`, `docs/**` and `qa/**`. On a tag it decodes `ANDROID_RELEASE_KEYSTORE_BASE64`, builds and signs the staging release APK, builds the production release APK only for the dex guard, and publishes the staging APK (renamed `sentinel-staging-<tag>.apk`) with `SHA256SUMS.txt` to GitHub Releases. A tag with a hyphen is a pre-release. The SDK step installs `build-tools;34.0.0`.
- **Tor.** Tor runs inside the app process through kmp-tor 2.6.0's `TorRuntime`, wrapped by `SentinelTorManager` (`setUp`, `start`, `stop`, `isTorReady`, `awaitTorReady`, `getProxy`). The SOCKS port is `auto`, and the proxy is republished on every listener change. `isTorReady()` means fully bootstrapped with a SOCKS listener, not just ON. A liveness check and stall watchdog restart or wipe a stuck bootstrap.
- **Stream isolation.** `ui/dojo/TorIsolatedSocks.kt` does the SOCKS5 handshake itself with a random user name per attempt, so Tor's `IsolateSOCKSAuth` puts each attempt on its own circuits. Its socket factory can only connect to Tor's SOCKS port, and its `Dns` never resolves anything. `CommunityDojoRepository.buildClient` builds OkHttp on it with `Proxy.NO_PROXY`, no redirects, per-attempt timeouts and capped bodies (`await(maxBodyBytes = …)`).
- **Cleartext to onions.** `network_security_config.xml` turns cleartext off except for `*.onion`, so an `http://` onion mirror is already allowed.
- **Community Dojos and Tor.** **Turn on Tor** in the Community Dojos sheet calls `TorRouting.enable(prefs)`, which starts Tor and sets `prefs.enableTor = true` (the same as the Settings toggle). The sheet then waits with `CommunityDojoTorWait` (30 s grace for Tor to start, 120 s until ready), shows "Waiting for Tor…" and "Tor is still starting (n%)…", and ends in "Tor is not connected" with Retry. `CommunityDojoFetchPolicy` allows one automatic retry on a fresh circuit.
- **Tor-required and error screens.** There's no shared error-screen component. "Tor is required" is a state of `ExplorerWebViewActivity` (with a separate message when the WebView can't route through Tor), and the Tor-off, waiting and failure states are views inside the Community Dojos and Dojo connection sheets.
- **Hide as Tasks (#796).** A process started while hidden holds Tor back until the first Sentinel screen opens (`HiddenStartup`), and the foreground observer treats Tor as not required while it's held back. The launcher entries are the `.ui.MainActivity` and `.StealthLauncher` aliases.
- **BIP47 signed messages.** `ui/dojo/DojoBaySignatures.kt` already verifies Bitcoin signed messages from a BIP47 notification key for Community Dojos. Details are under "How the app verifies BIP47 signed messages".
- **Docs.** `docs/` holds only `adr/`. There's no `docs/verifying.md`, `docs/reproducible-builds.md`, `verify-release.sh`, `SECURITY.md` or `RELEASES.sha256`. `docs/release-signers.md` and the `sentinel-release` tool come with #824. Release notes live in `release-notes/<tag>.md`.

This review is against this repository's `master`. The org repository's workflows and tag rulesets weren't checked.

## Decision

The following is the proposed design. Decisions already taken are listed under "Decisions of 26 November 2026", "Decisions of 3 December 2026" and "Decisions of 13 December 2026". Points still to be confirmed are under "Proposed, for the team to confirm" and "Still open". The operational items that must be settled before the first in-app release, even once this ADR is Accepted, are listed under "Before the first in-app release".

### Two layers of trust

Android trusts exactly one thing, the installed APK signing certificate. That can't be shared between maintainers, and Android has no way to require two people to approve an update. So the updater adds a second layer.

| Layer | What it is | Who holds it | What it protects |
|---|---|---|---|
| APK signing key | The existing production key, cert SHA-256 `79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894` | The production signing owner, offline, with one encrypted backup held by Tetragrammalol and the passphrase kept by someone else | Every install route. Android refuses an update signed by any other cert |
| Release signers | One BIP47 payment code per signer: Max, Tetragrammalol and Wandering King. Threshold 2 of 3 | Each signer, in their own wallet | The in-app route. The app installs only a release that 2 different pinned signers have signed |

| Install route | What protects the user |
|---|---|
| In-app updater | 2-of-3 BIP47 signatures, the hash chain, the APK hash and the APK cert |
| Obtainium, or a manual download from Releases, the site or the onion | The APK cert (Android), plus the BIP47 signatures for anyone who checks them by hand in Ashigaru |

CI never holds the production APK key or any release-signer key. CI builds the unsigned production APK and attests it with `actions/attest-build-provenance` as a workflow artifact only, never a release asset.

### What is signed, and the hash chain

Each signer signs two short texts as Bitcoin signed messages, from the mainnet notification address of their payment code (Ashigaru: PayNym → Sign message). The signed text follows one of the two layouts in "Signature format" below.

`MESSAGE.txt` is the release attestation from the release signing plan, unchanged. It has no date, and its signatures never expire:

```
Sentinel release attestation
Repo: github.com/Sentinel-Watch-OSP/sentinel-android
Version: 6.1.0
Tag: v6.1.0
Commit: <full commit hash>
SHA256(SHA256SUMS): <hash of the SHA256SUMS file>
APK SHA256: <sha256 of the production APK>
Signing cert SHA256: <APK signing certificate fingerprint>
```

`UPDATE-NOTICE.txt` (proposed) binds `MESSAGE.txt` by hash and adds what the app needs: freshness, download details and the changelog. Its `Repo` line is `Repo: github.com/Sentinel-Watch-OSP/sentinel-android`, the same as in `MESSAGE.txt` (see mismatch 17). Fields, in this order: `Sentinel update notice`, `Repo`, `Channel` (stable), `Version`, `Tag`, `Commit`, `SHA256(MESSAGE.txt)`, `APK file`, `APK bytes`, `Issued`, `Expires`, `Security fix`, `Minimum supported version`, `Signer list` and `Changelog` (last, as `- ` lines). `Tag` is the git tag, a lowercase `v` followed by the version, so it must match `v<major>.<minor>.<patch>`, for example `v6.1.0` (agreed on 13 December 2026).

Signature files are `RELEASE-BIP47-SIGNATURE.<name>.txt` and `UPDATE-NOTICE-BIP47-SIGNATURE.<name>.txt`, one per signer, fetched by fixed name.

The chain the app checks, every link required:

1. 2 valid signatures from different pinned codes on `UPDATE-NOTICE.txt`.
2. `SHA256(MESSAGE.txt)` in the notice matches the fetched `MESSAGE.txt`, which also has 2 valid signatures from different pinned codes (not necessarily the same two people).
3. `Version`, `Tag` and `Commit` agree between the notice and `MESSAGE.txt`, and `Repo` in both is `github.com/Sentinel-Watch-OSP/sentinel-android`.
4. `SHA256(SHA256SUMS)` matches the fetched `SHA256SUMS`, which lists the notice's `APK file` with the same hash as `APK SHA256`.
5. After the download, the APK's size equals `APK bytes`, its sha256 equals `APK SHA256`, its package and versionCode are right, and its signer matches the installed app and `Signing cert SHA256`. The signer is read from the archive's `SigningInfo` (on API 24 to 27, from `GET_SIGNATURES`), not through `hasSigningCertificate`, and the installed app's cert must be the archive's signer. A rotated APK is rejected even if the installed app's cert appears in the archive's lineage (see mismatch 13).

Parsing is strict: UTF-8 only, LF only, exactly these keys in this order, no duplicates, unknown keys refused. The notice is capped at 16 KiB, but in practice at 3,670 bytes, because each signature file is capped at 4 KiB and contains the whole notice plus up to 426 bytes of signature-file text. The changelog is capped at 20 lines and 1,500 characters, each signature file at 4 KiB, and a whole check at 64 KiB. A check is at most 9 small GETs at fixed paths, the same for every user.

### How the app verifies BIP47 signed messages

**What exists.** `DojoBaySignatures` already does most of the cryptography, using only libraries in the tree:

- `verifyMessage(message, address, signature)` refuses a signature that doesn't decode to exactly 65 bytes, recovers the key with `ECKey.signedMessageToKey` and compares `toAddress(params)` with the expected address. It picks the network from the address's first character: `1` is mainnet, `m` or `n` is testnet.
- `notificationAddresses(code)` checks the code's shape (`PM8T` plus 112 Base58 characters) before decoding, then returns both the `MainNetParams` and the `TestNet3Params` notification address.
- `parseListingBlock` and `parseClaimBlock` read the armored block with regexes copied from Dojo Bay's verifier. The file says they backtrack and caps input at 4 KiB. They normalize CRLF to LF and trim with JavaScript's whitespace set, because they have to match Dojo Bay's own parser.
- `ECKey.signedMessageToKey` (bitcoinj, in the tree) refuses fewer than 65 bytes but ignores extra bytes, accepts header bytes 27 to 34 (31 to 34 mean a compressed key), and recovers through `recoverFromSignature`, which refuses `r` or `s` outside 1 to n-1. It doesn't require low-S.
- `Utils.formatMessageForSigning` hashes the "Bitcoin Signed Message:\n" prefix, a varint length and the message's UTF-8 bytes.
- `PaymentCode.notificationAddress(params)` (extlibj) is `addressAt(0, params)`, and `isValid()` checks the Base58Check payload and version byte 0x47.
- BouncyCastle is `bcprov-jdk18on:1.86` (`bitcoinj/build.gradle`). `DojoBayConstants` and `DojoBaySignerPin` are the precedent for pinning a full PM8T code, and `DojoBaySignaturesTest` with `DojoBayTestVectors` is the pattern for vector tests.

#### Signature format

The signed layouts are frozen as follows. They match what Ashigaru Mobile and Ashigaru Desktop produce, as recorded by the real examples and the shared vectors in #824 (`test-vectors/release-signing/real-signatures.json` and `signatures.throwaway.json`).

| Layout | Signed text | Made by |
|---|---|---|
| Mobile | `<text>` + `"\n\nBIP47: <code>"` | Ashigaru Mobile |
| Desktop | `"Ashigaru BIP47 signed message:\n"` + `<text>` + `"\n\nBIP47: <code>"` | Ashigaru Desktop |

- `<text>` is the released file, `MESSAGE.txt` or `UPDATE-NOTICE.txt`, byte for byte.
- Both layouts use LF line endings only and have no trailing newline after the `BIP47: <code>` line. `MESSAGE.txt` and `UPDATE-NOTICE.txt` are themselves written without a trailing newline.
- The split-line form, where `BIP47:` and the code are on separate lines, is rejected as a layout error, even when the signature itself is a genuine one from a listed code. #824 includes such a signature as a synthetic negative vector, signed with a throwaway key.
- Anything else is rejected: a missing or extra blank line, a trailing newline, a changed or extra first line, CRLF, a byte order mark or invalid UTF-8.
- Only signature header bytes 31 to 34 are accepted. They are the compressed-key headers, and the notification key is compressed. Headers 27 to 30 (uncompressed keys) and 35 and up (BIP137 SegWit) are rejected.
- Newer Ashigaru Desktop (commit `66c09eb4`) signs multi-word text in the Mobile layout. That layout is already accepted, so signatures from either Desktop version verify.
- The signature file is the standard armored block: `-----BEGIN BITCOIN SIGNED MESSAGE-----`, the signed text, `-----BEGIN BITCOIN SIGNATURE-----`, `Version: Bitcoin-qt (1.0)`, `Address: <mainnet notification address>`, a blank line, the base64 signature and `-----END BITCOIN SIGNATURE-----`.

**Why a new verifier.** The updater gets its own `ReleaseSignatures` object, separate from `DojoBaySignatures`. It reuses only `ECKey.signedMessageToKey`, `PaymentCode` and `MainNetParams`. Calling the Community Dojos code as it is would be wrong for releases:

1. **It accepts testnet.** A signature from the testnet derivation of a listed code would pass. Only the pinned mainnet notification address may count.
2. **It's deliberately lenient.** Normalizing CRLF and trimming whitespace is right for matching Dojo Bay. For releases it means the app could accept bytes that differ from what `verify-release.sh` and Ashigaru users check. The release verifier refuses CRLF, a BOM, invalid UTF-8 and extra whitespace instead of fixing them.
3. **Its parser backtracks.** Fine for a 4 KiB Dojo Bay claim, not what we want for a security check on bytes from a mirror. The release verifier uses a plain line parser with fixed caps.

**How it verifies, in order.** Any failure shows the signature-failure screen and offers no install:

1. **Pinned data.** A compiled-in list of 3 entries (display name, full PM8T code, mainnet notification address) and the threshold, 2. At runtime the app derives each address with `PaymentCode(code).notificationAddress(MainNetParams.get())` and refuses to check anything if one differs from its pin. A unit test compares the list with `docs/release-signers.md`.
2. **Each signature file.** Within the cap, strict UTF-8, LF only. The signed text is the target file in one of the two accepted layouts (see "Signature format"), with the `BIP47:` line naming a pinned code. The `Address:` line is that code's pinned mainnet address. The base64 signature decodes to exactly 65 bytes, its header byte is 31 to 34, and `ECKey.signedMessageToKey(text, sig).toAddress(MainNetParams.get())` equals the pinned address.
3. **Threshold.** Signers are counted by pinned code, never by signature bytes. Without a low-S rule a signature has a second valid encoding, so counting distinct signatures would let one signer count twice.
4. **Hash chain and APK checks,** as listed above.

The verifier decodes bytes with a strict decoder (malformed input is an error, not a replacement character) and hands `signedMessageToKey` exactly the text that was checked. The verifier also refuses any header byte outside 31 to 34 itself. The notification key is compressed, so a signature with an uncompressed header (27 to 30) would recover a different address anyway. BIP137 SegWit headers (35 and up) are refused by `signedMessageToKey` as well.

**Limits.** `ReleaseSignatures` is new security-critical code and the biggest single risk, so it needs shared test vectors (app, `sentinel-release`, `verify-release.sh` and the mirror) and a red-team pass. The layouts are frozen from the real Ashigaru Mobile and Desktop examples and the shared vectors in #824 (see "Signature format"). A signer's key is a wallet key, which is online more than a dedicated signing key would be. The app can't verify GitHub attestations, because it never contacts GitHub or Sigstore.

The alternatives were a separate Ed25519 (minisign) key per signer, as in v3 of the spec, and no in-app signature check. Ed25519 means simpler app code but a second key set to generate, back up and publish, and two lists that can drift. No check loses the 2-of-3 protection, so a compromised mirror plus a stolen APK key would install. Neither is proposed.

### Key custody and APK signature scheme v3

- **Keep the existing production key.** A new key would force every user to uninstall, reinstall and restore their watch-only data. The key is unrelated to the release signers: signers can change, the APK key can't.
- **Custody.** The production signing owner holds the keystore offline, or on an encrypted volume mounted only to sign. One encrypted backup goes to Tetragrammalol, with the passphrase held by someone else. The key never goes into GitHub secrets. `ANDROID_RELEASE_KEYSTORE_BASE64` must only ever hold the staging (Sentinel Beta) key.
- **Signing in CI behind a protected environment** was considered and isn't recommended. Anyone with org admin rights or a workflow change could then get a validly signed APK, and Obtainium users would install it.
- **Schemes.** V5.2.0 is signed with v1 and v2. From the updater release, sign offline with v1, v2 and v3, with `apksigner --alignment-preserved`. Without that flag apksigner re-pads entries, so `apksigcopier compare` against the attested unsigned build doesn't pass on its own (as happened with V6.0.0). That request goes to the production signing owner with the changeover message.
- **Which scheme each device checks.** With minSdk 24, every supported device verifies v2. API 24 to 27 ignore v3 and check v2 (v1 only matters below API 24, so keeping it is harmless and keeps `apksigcopier` and older tools happy). API 28 and up use v3 when present.
- **Rotation.** Rotation isn't supported yet (see the next point). If it is supported in the future, v3 lets us move to a new key with a proof-of-rotation lineage signed by the old key, and devices on API 28 and up then accept the new key. Devices on API 24 to 27 still check v2, which must keep using the old key. So the old key has to stay available, and be used for v2, for as long as minSdk is below 28. Rotation therefore doesn't revoke a stolen key on API 24 to 27, where v3 isn't supported: those devices keep accepting APKs signed with the old key. Since build-tools 33, apksigner targets a rotation at API 33 and up (v3.1) unless `--rotation-min-sdk-version 28` is given, which would leave API 28 to 32 on the old key. The release container's apksigner version decides this, so any future rotation runbook would have to name the flag and the version.
- **Rotated APKs are rejected.** A rotated APK is one whose signers differ across its v2, v3 and v3.1 signature blocks: any signer mismatch across those blocks counts as rotation, and every certificate digest in each block is compared, not just the first. An APK is also rotated if any v3 or v3.1 signer carries a proof-of-rotation lineage or a rotation minimum SDK attribute, even when only one certificate is visible. The decided design is that the app, the release tool and the mirror reject a rotated APK in every case. The release tool does this now, and the updater core enforces it in the app once it's rebased onto #824. Supporting rotated APKs later would take a signed format that binds every signer, defined and agreed, and a change to this ADR. One `Signing cert SHA256` line in `MESSAGE.txt` can't name both, so there is no way today to check a rotated APK against the signed text on every supported Android version. The rejection fails closed: it's an error, never a warning.
- **Lost key:** no recovery. Users would have to reinstall a newly signed app and restore their data. This is the main reason for the backup.
- **Stolen key:** if the key is ever rotated, a rotated APK can't currently ship through the in-app updater, because rotated APKs are rejected (see above). Until a signed format that binds every signer and its implementation exist, any emergency rotation has to go through the externally verified Obtainium or manual route. Warn users on the site and in the signed changelog, and treat any release not in the hash log as hostile. The in-app route stays safe while fewer than 2 release signers are compromised.

### Signer list: pinning, changing it, and the PGP changeover

The app's signer list is compiled into each release. There's no separate signer-list file to fetch, and so none to attack.

- **The rule.** Adding or removing a signer, or changing the threshold, takes effect only when two current signers have signed the new list in the same signed-message format, and the change goes through a PR approved by another maintainer. The new list is also confirmed outside the repo, on the site and on each signer's own PayNym and profiles.
- **Adding a signer.** Release N+1 pins the new code, and it's signed by 2 signers from release N's list, the list the installed app knows. Its notice says `Signer list: changed`.
- **Removing a signer.** Release N+1 drops the code and is signed by 2 current signers. Anyone still on N trusts the old signer, but one signer alone can't reach 2.
- **Threshold changes** are signed under the old threshold. Lowering it needs the team's explicit agreement. The notice has no threshold field, only `Signer list: unchanged` or `Signer list: changed`, so the update screen can't flag a lowered threshold on its own.
- **Lost or stolen keys.** One lost key is the same as removing that signer, so we keep at least 3 signers. A stolen key is removed in the next release, shipped quickly. If two or more are lost or stolen, the in-app route can't deliver the fix safely: users update through Obtainium or a manual download, and that release pins a new list confirmed by a new changeover-style message.
- **The mirror and release watch** switch to a new list only after verifying release N+1 with the old one.

**PGP changeover.** V6.0.0 was signed by Wandering King's PGP key alone and stays as published, with no retroactive BIP47 signatures. The app never checks PGP, and there's nothing in it to switch over, because the updater first ships in 6.1. The changeover is for people:

1. A changeover message lists each signer's name, PM8T code and notification address, the rule and the first release it applies to. It's signed with Wandering King's existing PGP key and published next to `docs/release-signers.md`.
2. Each signer also signs it with their payment code.
3. For one or two releases, `SHA256SUMS.asc` can still be published. The mirror may check it, as a warning only.
4. The 6.1 release PR pins exactly the codes in the changeover message, and the updater doesn't ship before that message is published.

### Notice format and freshness

`MESSAGE.txt` signatures never expire, so without a freshness signal a frozen mirror serving an old, validly signed release would look the same as "no update". The notice carries the freshness:

- `Expires` is 180 days after `Issued`, both in UTC.
- About every 150 days with no release, two signers re-sign the current release's notice with new dates (the heartbeat). Only the notice and its signature files change, which leaves about 30 days of slack.
- The app refuses a notice whose `Issued` is older than the last one it accepted, and a version that isn't above both the installed version and the highest seen. Both values are kept in app-private storage.
- An expired notice shows "couldn't confirm you're up to date", never "up to date".
- Expiry uses the phone's clock, so a wrong clock can show that message early or late. Signatures, hashes and the cert check don't depend on the clock.
- A frozen mirror can go unnoticed for up to 6 months. That trade-off is accepted, because there's no second source.
- `Security fix` and `Minimum supported version` only make the banner stronger. The notice never disables a feature or blocks wallet use, so it can't be used as a kill switch.

### Hosting split

| | GitHub Releases (org repo) | GitHub Pages (Sentinel Watch site) | Onion VPS |
|---|---|---|---|
| Role | The original copies, and where the mirror pulls from | The human front door. The app doesn't read it | A mirror with no trust of its own. The app's only update source, and it also serves the website |
| APK and source zip | Yes | No, it links to Releases | Yes |
| `SHA256SUMS`, `MESSAGE.txt` and release signatures | Yes | Copies | Yes |
| Notice and notice signatures | Yes (the only files re-signed after release) | `/updates/stable/` copy | `/updates/stable/` |
| Keys held | None | None | None |

- APKs stay out of the Pages repo. They're about 40 to 60 MB each (V6.0.0 is 58,269,082 bytes), and every APK committed there would stay in its git history.
- The onion mirror pulls from GitHub over Tor, verifies everything with the app's rules (signatures, threshold, chain) before an atomic switch, keeps serving the previous release on any failure, and holds no keys or GitHub credentials.
- The app builds every URL from the onion address compiled into it, plus a tag that must match `v<major>.<minor>.<patch>` and a file name that must match a fixed pattern, so the notice can't point it elsewhere.
- Each release also carries a source zip made with `git archive` from the signed tag and listed in `SHA256SUMS`. GitHub's generated "Source code" archives aren't used for verification, because their bytes aren't guaranteed to stay the same.

### Onion-only fetch over Tor

- **One source.** The app fetches the notice, `MESSAGE.txt`, the signature files, `SHA256SUMS` and the APK from the onion mirror, over Tor, and from nowhere else. There's no GitHub-over-Tor fallback and never clearnet. If the onion can't be reached, the app shows "couldn't check" and doesn't try another host.
- **Client.** The updater builds its own OkHttp client on a fresh `TorIsolatedSocks` instance, the way `CommunityDojoRepository.buildClient` does: `Proxy.NO_PROXY`, the isolated socket factory and `Dns`, no redirects, per-file byte caps. Its isolation token is separate from wallet, Dojo and PayNym traffic. OkHttp's default User-Agent names the OkHttp version, so the updater sets a fixed generic one. Requests carry no query string, cookie, version, ID or locale. `network_security_config.xml` already allows cleartext to `*.onion`.
- **Readiness.** A check starts only when `SentinelTorManager.isTorReady()` is true, not when the state is merely ON. It reads `getProxy()` at the start of each attempt, because the SOCKS port changes on every Tor restart. A stalled first onion connection gets one retry with fresh credentials, as in `CommunityDojoFetchPolicy`.
- **When Tor is on** (Tor Routing on, or Tor already running): automatic checks are on by default, run only while Sentinel is open, at most every 24 to 72 hours with a random gap, and 1 to 10 minutes after Tor is ready. There's no background job and no new notification.
- **When Tor is off:** no automatic checks, and the app never starts Tor in the background for an update. **Check now** opens an explanation screen in the style of the existing Tor-required and Tor-wait states, offering **Start Tor and check** and naming Obtainium and the download page as alternatives. **Start Tor and check** starts Tor once for the check and leaves the Tor Routing setting untouched. Tor stops afterward only if the updater started it and nothing else is using it (option (b) in mismatch 1, agreed on 13 December 2026).
- **While hidden.** A process started from the Tasks icon makes no network calls (ADR 0001). The updater respects `HiddenStartup.torDeferred` and never checks from a process started by the Tasks icon. The update screen warns that installing reveals the app while Hide as Tasks is on, and a test pins both launcher alias names (see mismatch 2, agreed on 13 December 2026).

### In-app flow and install

1. Verify as above, then show a badge on Settings → Updates and a dismissible home banner.
2. The update screen shows the version, issue date, size, the signed changelog, the APK sha256, the cert fingerprint, the signers' names from the pinned list, the source zip link and a note when `Signer list: changed`. While Hide as Tasks is on, it also warns that Android's install screens show the Sentinel name and icon.
3. **Download and install** downloads over Tor on the same isolation tag into app-private storage, stops at `APK bytes`, and can resume.
4. Check size, sha256, package name, versionCode (from `Version` with the Gradle packing rule) and signer. The signer is read from the downloaded APK's archive, and the installed cert must be the archive's signer. A rotated APK is rejected even if the installed cert appears in the archive's lineage. See "Android platform rules" for the APIs.
5. Install through a `PackageInstaller` session that always needs the user's confirmation, never `USER_ACTION_NOT_REQUIRED`.
6. Before Android's "Install unknown apps" step, explain it.
7. Delete the downloaded file afterwards (see mismatch 9 for the success case).
8. Beta, debug and other-cert installs have the updater turned off, with an explanation.
9. Each failure has its own message: Tor didn't connect; couldn't check (mirror unreachable); couldn't confirm you're up to date (expired notice); signature check failed, don't install; signed by someone not on the signer list; download didn't match, deleted; signed by a different APK certificate; install canceled; already up to date. The signature and download failures offer no way to install anyway.

No telemetry, no IDs, no "install succeeded" ping. Release builds log nothing about updates, which the existing release-dex logcat gate already enforces for `android.util.Log` and friends.

### Decisions of 26 November 2026

| # | Question | Decision | Trade-off | Now (3 Dec 2026) |
|---|---|---|---|---|
| 1 | Backup of the production APK key | Tetragrammalol holds the encrypted backup. The passphrase is kept separately, and nothing goes in GitHub secrets | A second copy of the key exists, but losing the only copy would strand every user | Unchanged |
| 2 | Update keys and threshold | 2 of 3: Max, Tetragrammalol and Wandering King | No one can ship alone, and one absent signer doesn't stall a release. Two colluding or compromised signers can | Same people and threshold, now BIP47 payment codes |
| 3 | Automatic checks by default | On, only while Sentinel is open and Tor is connected, at random intervals | Users hear about fixes without asking. It adds a small amount of regular onion traffic, the same for every user | Unchanged |
| 4 | GitHub over Tor as a second source | No. The onion mirror is the only source | Less code, and no dependence on GitHub tolerating Tor exits. An onion outage means no checks until it's back | Unchanged |
| 5 | Manual check with Tor off | **Start Tor and check**, as Community Dojos does | Users can check without enabling Tor permanently. See mismatch 1 | Unchanged |
| 6 | Onion also serves the website | Yes | One onion to run and monitor. It's also one address to lose | Unchanged |
| 7 | Release with the updater | 6.1 | The first updater release still arrives through Obtainium or a manual download | 6.1 or later. No 6.0.1 |
| 8 | Expiry and heartbeat | 180 days, re-signed about every 150 days | Fewer heartbeats for signers. A frozen mirror can go unnoticed for up to 6 months | Applies to the notice, not a manifest |

### Decisions of 3 December 2026

| # | Question | Decision | Trade-off |
|---|---|---|---|
| 1 | How releases are signed | BIP47 payment-code signatures, 2 of 3, over `MESSAGE.txt`. Tetragrammalol agreed to 2 of 3 on 2 December 2026 | One identity set for people, the mirror and the app. The signing key is a wallet key, and the signature has no timestamp |
| 2 | V6.0.0 | Stays as published, no retroactive BIP47 signatures | People verifying V6.0.0 keep using PGP |
| 3 | Changeover from PGP | A changeover message signed with Wandering King's PGP key, plus each signer's payment-code signature. The app never checks PGP | No OpenPGP parser in the app. People need one transition step |
| 4 | How people verify | Ashigaru Mobile and Ashigaru Desktop. `verify-release.sh` is optional | Tools users already have. The signed layouts are frozen from real Ashigaru Mobile and Desktop examples (see "Signature format") |
| 5 | Release identities in the app | The same signer list and threshold, replacing v3's minisign keys | One list to keep in sync. The app needs a new BIP47 verifier |
| 6 | APK signing | The existing key, offline, with `--alignment-preserved` from the next release | No reinstall for anyone. Signing stays a manual step for one person |
| 7 | CI | Builds the unsigned production APK and attests it as a workflow artifact only. Never holds signing keys | A compromised workflow can't produce a signed APK. The signed APK itself can't be attested |
| 8 | Mirror and release watch | Verify the BIP47 signatures and require the threshold | An early warning, but untrusted by design, so they don't replace the app's own check |
| 9 | Releases | No 6.0.1. The updater ships in 6.1 or later | |
| 10 | Changing the signer list or threshold | Only through the signer-list rule | Changes take a release to reach the app |

### Decisions of 13 December 2026

Agreed with the maintainers on 13 December 2026, in review of this ADR.

| # | Question | Decision | Trade-off |
|---|---|---|---|
| 1 | Tor for the update check with Tor off | Option (b) in mismatch 1. **Start Tor and check** starts Tor once for the check and leaves the Tor Routing setting untouched. Tor stops afterward only if the updater started it and nothing else is using it | Matches the spec's wording and doesn't change how the wallet connects. It's new Tor lifecycle code, so it gets its own tests (mismatch 1) |
| 2 | Signature check on the downloaded APK | Read `SigningInfo` from the archive instead of calling `hasSigningCertificate`, and confirm the installed cert is the archive's signer. Android stays the final gatekeeper | Reads the archive's lineage, which `hasSigningCertificate` on the installed package doesn't answer for an upgrade. Under the decided design, rotated APKs are still rejected in every case, which the updater core enforces once it's rebased onto #824 (see "Key custody and APK signature scheme v3") |
| 3 | Tag style | Lowercase `v`. 6.1 ships as `v6.1.0`, and release candidates keep the `-dojobay.N` form (`v6.1.0-dojobay.N`). The notice's `Tag` pattern and the app's URL rule use lowercase `v` too | Matches this repository's workflow, which only runs on `v*` tags. `V6.0.0` stays as the historical tag it was |
| 4 | CI signing | Attach `ciRelease` to the staging flavor only, so the production APK stays unsigned in CI | The release workflow change grows to include this Gradle change, beyond adding an attestation step |
| 5 | Hide as Tasks | No update checks from a process started by the Tasks icon, a warning on the update screen while Hide as Tasks is on, and a test pinning both launcher alias names, `.ui.MainActivity` and `.StealthLauncher` | A hidden user who wants to update has to open Sentinel first, and is warned before installing reveals the app |

### Proposed, for the team to confirm

These are the spec's recommendations, not decisions. We think the team wants them, and they're open to challenge.

1. **A separate signed `UPDATE-NOTICE.txt` for freshness,** not extra lines in `MESSAGE.txt`. `MESSAGE.txt` and its signatures then never change. The cost is two texts to sign per release, and one per heartbeat.
2. **Notice files as extra release assets,** replaced at each heartbeat.
3. **Verify BIP47 in the app** with the new mainnet-only, strict verifier above, with the same checks in the mirror, the release watch and `verify-release.sh`, and shared test vectors.
4. **The in-app threshold stays at 2** even if the human-facing threshold later drops to 1 of 3 behind GitHub's own controls. Those controls don't cover the onion mirror or a user's download path, and the updater is the one route where nobody checks anything by hand.
5. **Keep the source zip as a release asset,** although the signing plan's asset list doesn't name it.
6. **Recommend, not require, a signing-only PayNym** for each signer, kept off everyday devices.
7. **The changelog is signed text inside the notice,** with no release-notes URL in it. A link to the release notes page, opened only on tap, is fine.

### Still open

1. **Production signing owner.** Who signs the APK offline is still to be decided. The current proposal is offline APK signing by Tetragrammalol or Wandering King, who both hold the same production key (see "Before the first in-app release"). The `--alignment-preserved` request goes with it.
2. **Who holds the backup passphrase.** It must be someone other than the backup holder (Tetragrammalol).
3. **Wandering King's agreement** to sign with a payment code, asked together with the changeover message and the `--alignment-preserved` request.
4. **Signer data.** The three PM8T codes and mainnet notification addresses are listed in `docs/release-signers.md`, which #824 adds. The app pins a copy of that list.
5. ~~**Ashigaru's actual output.**~~ Resolved. The accepted layouts are frozen from the real Ashigaru Mobile and Desktop examples and the shared vectors in #824. See "Signature format".
6. **The onion as a single point of failure.** Who keeps the onion key backup, who monitors the mirror, and what happens if the address ever has to change (users would need Obtainium or a manual download).
7. **Mirror pulls over Tor.** GitHub may block or rate-limit Tor exits for the mirror too. A failed pull is safe but can delay releases. Test it on a throwaway server first.
8. **Who owns the 150-day heartbeat,** and what reminder is used.

### Before the first in-app release

Accepting this ADR records the design. It doesn't settle the operational items below. Each one blocks the first release that ships the updater and stays open until it's settled and recorded.

| # | Item | Current state | Related open item |
|---|---|---|---|
| 1 | Production signing ownership | Current proposal: offline APK signing by Tetragrammalol or Wandering King, who both hold the same production key. Still to be confirmed | Still open 1 |
| 2 | Backup-passphrase custody | Open. The passphrase must be held by someone other than the backup holder | Still open 2 |
| 3 | Heartbeat ownership | Current proposal: Tetragrammalol owns the heartbeat, with Wandering King as backup at about day 160. Still to be confirmed | Still open 8 |
| 4 | Onion-key backup and recovery | Open. Includes who keeps the onion key backup and what happens if the onion address ever has to change | Still open 6 |

## Non-goals

- Silent or background installs, and any install without Android's own confirmation.
- A background job, a scheduled check while Sentinel is closed, or a new notification.
- Fetching from GitHub, the Pages site or any clearnet host.
- Verifying GitHub attestations or PGP in the app.
- Remote switches: the notice never disables features or blocks wallet use.
- Downgrades.
- Distribution through Google Play or F-Droid, and a separate no-updater flavor. A no-updater build can come back if anyone asks.

## Consequences

- The production build gains `REQUEST_INSTALL_PACKAGES`, and Sentinel appears in Android's "Install unknown apps" list. It can't install anything without the user's confirmation.
- Sentinel makes a small, identical-for-everyone set of onion requests every 24 to 72 hours while it's open with Tor on, unless the user turns automatic checks off.
- The release process gains steps: two signed texts per release, a source zip, an attested unsigned build, a heartbeat about every 150 days, a hash log, and a signer-list rule. A new `sentinel-release` tool and shared test vectors carry the rules.
- The onion mirror becomes infrastructure someone has to run and monitor.
- Losing the APK key, or two release-signer keys, has a documented recovery that goes through Obtainium or a manual download.
- V6.0.0 and Obtainium users see no change.

## Mismatches and risks found in review

1. **"Start Tor for that check only, the same way Community Dojos does" describes two different things.** Community Dojos' **Turn on Tor** calls `TorRouting.enable`, which sets `prefs.enableTor = true`, exactly like the Settings toggle. That makes `SentinelState.isTorRequired()` true, so `ApiService`, the WebSocket and the explorer then require Tor for all of the user's traffic, and the foreground observer keeps Tor alive. It isn't a one-off start. `TorRouting.directoryMayUseTor` also deliberately refuses to wait on a Tor that's starting while routing is off. The options are: (a) copy Community Dojos exactly and say on the screen that this turns Tor Routing on; or (b) a one-shot start that leaves the pref alone and stops Tor afterward only if the updater started it and nothing else began using it. **Decided on 13 December 2026: option (b).** **Start Tor and check** starts Tor once for the check and leaves the Tor Routing setting untouched, so `prefs.enableTor` stays as it was. Tor stops afterward only if the updater started it and nothing else is using it. This matches the spec's wording and doesn't change how the wallet connects, but it's new Tor lifecycle code and needs its own tests. Either way, the wait can reuse `CommunityDojoTorWait`'s 30 s and 120 s limits and the "still starting (n%)" message. Planned tests for that lifecycle:
   - Tor off and Tor Routing off: **Start Tor and check** starts Tor once, the check runs when `isTorReady()` is true, `prefs.enableTor` is still false afterward, and Tor stops when the check ends.
   - Tor already running with Tor Routing off: the check uses it, and Tor is still running afterward.
   - The updater started Tor, and something else begins using it before the check ends (for example, the user turns Tor Routing on): Tor keeps running.
   - Tor Routing on: checks behave as before, the setting is unchanged, and Tor keeps running.
   - The check fails, times out (the 30 s and 120 s limits), or the user leaves the screen or cancels: the same stop rule applies, and Tor isn't left running when the updater started it and nothing else uses it.
   - While Hide as Tasks holds Tor back (`HiddenStartup.torDeferred`), **Start Tor and check** doesn't start Tor.
2. **Hide as Tasks.** While hidden, the updater must not check from a process started by the Tasks icon (it must respect `HiddenStartup.torDeferred`). Android's install confirmation and the "Install unknown apps" page both show the label Sentinel and its icon, so installing an update while hidden reveals the app to anyone watching. The update screen should say so while Hide as Tasks is on. Android keeps each component's enabled state across an update only while the component still exists, so an update must never rename or remove the `.ui.MainActivity` or `.StealthLauncher` aliases. A test should pin both names. **Decided on 13 December 2026: all of this.** No update checks run from a process started by the Tasks icon, the update screen warns while Hide as Tasks is on, and a test pins both launcher alias names. Planned tests:
   - A process started by the Tasks icon while hidden makes no update check, automatic or manual, and starts no Tor for one, while `HiddenStartup.torDeferred` holds Tor back. Checks resume as normal once the first Sentinel screen opens.
   - The update screen shows the warning while Hide as Tasks is on, and doesn't show it when Hide as Tasks is off.
   - A manifest test asserts that the two launcher aliases are still named `.ui.MainActivity` and `.StealthLauncher`, so a rename or removal fails the build.
3. **There's no Sentinel error-screen component to reuse.** The spec refers to "Sentinel's own error screens" and "the Tor-required and Tor-wait screens". On `master` those are per-feature states (the explorer's "Tor is required", the Community Dojos sheet's Tor-off, waiting and failure views) with their own strings. The updater needs its own screens built in that style, and the size estimate for the UI work should include them.
4. **`TorIsolatedSocks` lives in `ui.dojo` and is labeled for Community Dojos** (its debug log line says "Community Dojos: Tor stream isolation"). The updater should use it as is or after a small move to a shared package. That's a change for the updater PR, not for this ADR.
5. **Tag style and versionName.** The workflow only triggers on `v*`, and GitHub's tag filters are case-sensitive, so a `V6.1.0` tag doesn't run it. (The spec says the workflow it checked triggers on both; on `master` it doesn't.) The workflow also passes `${GITHUB_REF_NAME#v}` as the version name, which strips only a lowercase v, and Gradle refuses anything but `MAJOR.MINOR.PATCH` or `-dojobay.N`. Release candidates therefore have to use `-dojobay.N`, or the Gradle rule has to grow. The notice's `Tag` pattern, the app's URL rule and the workflow must all use one style. **Decided on 13 December 2026: lowercase `v`.** 6.1 ships as `v6.1.0`, and release candidates keep the `-dojobay.N` form (`v6.1.0-dojobay.N`), so the Gradle rule doesn't need to change. The notice's `Tag` must match `v<major>.<minor>.<patch>`, and the app's URL rule checks the same pattern. `V6.0.0` stays as the historical tag it was.
6. **CI signs the production APK today.** On a tag run, the release keystore step writes `CI_RELEASE_KEYSTORE` to the environment before `assembleProductionRelease` runs, and `ciRelease` is attached to every release build type. So CI produces a production APK signed with the CI (Beta) key. It isn't published, but the spec's "CI builds the unsigned production APK" needs the production flavor to stay unsigned in CI, for example by attaching `ciRelease` only to the staging flavor. Today's tag job also publishes the staging APK as the release asset (`SHA256SUMS.txt`, not `SHA256SUMS`), so the release workflow change (spec Prompt 4) is larger than adding an attestation step. **Decided on 13 December 2026:** `ciRelease` is attached to the staging flavor only, so the production APK stays unsigned in CI, and the release workflow change grows to include that Gradle change.
7. **build-tools version.** CI installs `build-tools;34.0.0`. The spec reports that apksigner 34.0.0 doesn't reproduce V6.0.0's layout and 35.0.0 does. The pinned release container needs the newer build-tools, and CI should match it if its unsigned APK is the attested reference.
8. **Docs the spec assumes are missing.** `docs/verifying.md` doesn't exist on `master` (the spec found it on an older branch), and neither do `docs/reproducible-builds.md`, `SECURITY.md`, `verify-release.sh` or `RELEASES.sha256`. `docs/release-signers.md` comes with #824. The spec's `DojoBayVerifierVectorsTest.kt` is `DojoBayTestVectors.kt` with `DojoBaySignaturesTest.kt` here. The workflow ignores `docs/**` and `**.md`, so docs-only PRs like this one don't run CI.
9. **The installed app is replaced, and its process killed, on a successful install.** "Delete the downloaded file afterwards, whether the install succeeded or not" can only run in the old process on failure or cancel. On success, the new version has to clean up on its first start, and the session should be abandoned on cancel. Anything the update screen needs after the install (such as "highest seen") must already be in storage before commit.
10. **`PackageInstaller` session rules across API 24 to 34.**
    - Sessions exist on every supported level. `ACTION_INSTALL_PACKAGE` is deprecated since API 29, and a `file://` URI throws on API 24 and up, so sessions are the only path. The file is streamed into `openWrite` from app-private storage. The existing `GenericFileProvider` isn't involved.
    - The status `IntentSender` comes from a `PendingIntent`. From API 31 its mutability must be declared, and it has to be `FLAG_MUTABLE` because the installer adds `EXTRA_STATUS` and the confirmation intent. Apps targeting API 34 must also make a mutable `PendingIntent` explicit, so it should target a named receiver now, even at `targetSdkVersion 33`.
    - On `STATUS_PENDING_USER_ACTION`, the app starts the supplied `EXTRA_INTENT`, which shows Android's confirmation.
    - `setRequireUserAction(USER_ACTION_REQUIRED)` exists only from API 31. Set it explicitly there, under a version check, so a self-update never qualifies for a silent install.
    - On API 34, if another installer (for example Obtainium) claimed update ownership, Android shows an extra prompt when Sentinel updates itself. That's acceptable, because the user confirms anyway, but the explanation screen should expect it.
11. **`REQUEST_INSTALL_PACKAGES`.** It's needed for session installs by apps targeting API 26 and up. `canRequestPackageInstalls()` and `ACTION_MANAGE_UNKNOWN_APP_SOURCES` (with a `package:` URI) exist only from API 26. On API 24 and 25 there's no per-app toggle: the global "Unknown sources" setting applies, and the explanation has to say that. Revoking the permission can end the app's process, so the flow must survive a restart (to confirm on device). Sentinel isn't distributed on Google Play or F-Droid, so their policies on this permission don't apply. Play Protect on a sideloaded build is untested (ADR 0001 already saw it block a fresh sideload on an API 34 Play image). Declaring the permission in a production-only manifest keeps it off Sentinel Beta, where the updater is turned off anyway.
12. **`getPackageArchiveInfo`.** The `Int` flags overload is deprecated from API 33, where `PackageInfoFlags` replaces it. Using `PackageInfoFlags` without a version check fails the NewApi guard, like the `TaskDescription.Builder` calls in #796 did, so both paths are needed.
13. **Signing-cert APIs, and a gap in the spec.**
    - API 24 to 27: `GET_SIGNATURES` gives the v1/v2 signer, for the installed app and for the archive.
    - API 28 and up: `GET_SIGNING_CERTIFICATES` gives `SigningInfo`, with `apkContentsSigners` (the current signer), `signingCertificateHistory` (the v3 lineage) and `hasMultipleSigners()`. More than one signer is refused.
    - `PackageManager.hasSigningCertificate` takes an installed package name or a uid, not an APK file. The spec uses it on the downloaded APK, which the API can't do. The archive's `SigningInfo` has to be read instead. The check is that the archive's current signer equals `Signing cert SHA256`, and that the installed app's cert is that signer. `hasSigningCertificate` on Sentinel's own package answers the opposite question, whether the installed app's lineage contains a cert, which isn't what an upgrade across a rotation needs. **Decided on 13 December 2026:** the updater reads `SigningInfo` from the archive instead of calling `hasSigningCertificate`, and confirms the installed cert is the archive's signer. The decided design rejects a rotated APK even if the installed cert appears in the archive's lineage, which the updater core enforces once it's rebased onto #824. Android stays the final gatekeeper, because it still refuses an update signed by a different cert.
    - After a v3 rotation, the same APK reports the old key on API 24 to 27 and the new key on 28 and up. One `Signing cert SHA256` line can't match both. A rotated APK, one whose signers differ across its v2, v3 and v3.1 signature blocks (any mismatch counts, and every certificate digest in each block is compared, not just the first), or one where any v3 or v3.1 signer carries a proof-of-rotation lineage or a rotation minimum SDK attribute, even when only one certificate is visible, is therefore rejected in every case under the decided design, which the updater core enforces once it's rebased onto #824 (see "Key custody and APK signature scheme v3").
    - `androidx.core` is pinned at 1.3.2. The updater should write the two version-gated paths directly rather than bump it, which would be a review of its own.
14. **v3 rotation details.** See "Key custody": v2 is what API 24 to 27 check, the old key stays in use while minSdk is below 28, and `--rotation-min-sdk-version 28` is needed for a rotation to apply below API 33 with current apksigner.
15. **The NewApi guard and the release-dex gate.** Every API 26+, 28+, 31+ and 33+ call above needs a `Build.VERSION.SDK_INT` check, or the NewApi lint pass fails, and `scripts/check-newapi-suppressions.py` refuses an unexplained suppression. The release-dex gate checks logcat calls and Tor log levels only. The spec's "no clearnet or GitHub update URL in the release dex" is a new check to add next to it, not something the current gate does.
16. **Test vectors and testnet.** The build rules ask for testnet4 and throwaway seeds. The release verifier pins mainnet notification addresses only, so the vectors need the mainnet derivation of throwaway codes, plus testnet-derivation signatures as negative cases. bitcoinj in the tree has `TestNet3Params` and no testnet4 class. Testnet4 uses the same address prefixes, so that's enough for the negative cases.
17. **Repository name in signed text.** `MESSAGE.txt` and the notice name `github.com/Sentinel-Watch-OSP/sentinel-android`. This repository is a different one, so the `Repo` line and the pinned repo in the app have to match wherever releases are actually published from. **Resolved:** stable releases are published from `github.com/Sentinel-Watch-OSP/sentinel-android`, where V6.0.0 is published, while development PRs happen in `tetragrammalol/sentinel-android-dojobay`. The signed `Repo` line names where users get the release, so it is frozen as `github.com/Sentinel-Watch-OSP/sentinel-android` in `MESSAGE.txt`, in the notice, in the release tool and in the shared vectors. A release whose `Repo` differs is rejected.
