# Sentinel

Sentinel is a watch-only Bitcoin wallet for Android. You give it public
information about a wallet (an XPUB, YPUB or ZPUB, or single addresses) and it
shows you balances, transactions and fresh receive addresses. It does not keep
private keys, so the wallets it watches cannot be spent from the phone, and
losing the phone loses no coins.

Sentinel can still help you spend. It can compose **partially signed
Bitcoin transactions (PSBTs)** for you to sign on another device, such as
[Ashigaru](https://ashigaru.rs). It can also **sweep** a single private key,
such as a paper wallet, into a wallet you watch. A swept key is used to sign
that one transaction and is never stored.

It was written by Samourai and, since Samourai shut down in 2024, has been
continued as an independent open-source project; see [Who made it](#who-made-it).
The app still carries the Samourai-era package name (`com.samourai.sentinel`),
because changing it would stop installs from V5.1.0 onwards upgrading in
place; see [Upgrading](#upgrading).

Website: <https://sentinel.watch>

This repository is the complete source of the app. Signed releases are
published on [GitHub
Releases](https://github.com/Sentinel-Watch-OSP/sentinel-android/releases).
[Obtainium](https://github.com/ImranR98/Obtainium) can install from that
same source.

## How it works

Sentinel derives addresses from the public keys you add and asks a backend
which of them have been used. That backend is a **Dojo**: a Bitcoin node with
an indexer and an API.

**Sentinel needs a Dojo to work.** There is no central server. You have two
choices:

- **Run your own Dojo.** This is the private option: nobody else learns what
  you watch.
- **Use a community Dojo.** Other people run Dojos and list them on
  [Dojo Bay](https://dojobay.org). Pick one there and pair with it.

You pair Sentinel with a Dojo by scanning or pasting its pairing code.
Sentinel bundles Tor, so it can reach a Dojo's onion address without a
separate Tor app.

What this means for trust, stated plainly:

- **The Dojo sees what you watch.** Whoever runs it learns your public keys,
  and therefore every address and balance in those wallets. Watching a wallet
  through someone else's Dojo is a privacy decision, not a technical detail.
- **The Dojo reports the chain.** Sentinel shows what the Dojo tells it. A
  dishonest or broken Dojo can show a wrong balance; it cannot move funds,
  because there is nothing to sign with.
- **A few other servers, only for what they are for.** Fiat prices come from
  the exchange you choose in Settings, the Dojo Bay directory is fetched over
  Tor when you open the community picker, and a block explorer is contacted
  only when you open a transaction in one. None of them is sent your public
  keys.
- **The phone holds your public keys and labels**, behind a PIN. Anyone who can
  read the phone's storage can see what you hold, though not spend it.

The old Samourai hosted endpoints were removed in 6.0. CI fails any change
that reintroduces one.

## Install

Sentinel needs Android 7.0 or newer. It is distributed through
[sentinel.watch](https://sentinel.watch/download), GitHub Releases, and
Obtainium.

1. **Obtainium (recommended).** [Obtainium](https://github.com/ImranR98/Obtainium)
   installs apps straight from their GitHub releases and tells you when a new
   one is out. Add this repository as an app source:

   ```
   https://github.com/Sentinel-Watch-OSP/sentinel-android
   ```

   Leave "Include prereleases" off. Release candidates are published as
   pre-releases on the community fork,
   [tetragrammalol/sentinel-android-dojobay](https://github.com/tetragrammalol/sentinel-android-dojobay/releases),
   not here. They are staging builds of **Sentinel Beta**
   (`com.samourai.sentinel.staging`), signed with the fork's own key,
   not with the production certificate below. Sentinel Beta is a separate
   app: it installs beside Sentinel and does not upgrade it. Each release here
   carries exactly one APK, so no APK filter is needed.

2. **By hand.** Download the production APK from the
   [website](https://sentinel.watch/download) or from the [latest GitHub
   release](https://github.com/Sentinel-Watch-OSP/sentinel-android/releases/latest),
   verify it (below), and open it on the phone. Android will ask you to allow
   installs from the app you opened it with. From 6.1 the file is named
   `Sentinel_vX.Y.Z_production.apk`, for example
   `Sentinel_v6.1.0_production.apk`. V6.0.0 and earlier keep the capital
   `V` they were published with, for example
   `Sentinel_V6.0.0_production.apk`.

Staging builds published as `v5.1.3-dojobay.N` were historical
pre-releases. They are not production releases.

## Verify the APK

### From 6.1

From 6.1, each release attaches the APK, the source zip, `SHA256SUMS`,
`MESSAGE.txt`, `UPDATE-NOTICE.txt`, and the BIP47 signature files:

| File | What it is |
|---|---|
| `Sentinel_<tag>_production.apk` | the app, for example `Sentinel_v6.1.0_production.apk` |
| `sentinel-android-<tag>-source.zip` | the source at the release tag, for example `sentinel-android-v6.1.0-source.zip` |
| `SHA256SUMS` | the SHA-256 hashes of the APK and the source zip |
| `MESSAGE.txt` | the release attestation: tag, commit, hashes and signing certificate |
| `UPDATE-NOTICE.txt` | the update notice, which binds `MESSAGE.txt` by hash and carries the issue and expiry dates |
| `RELEASE-BIP47-SIGNATURE.<id>.txt` | a signer's BIP47 signature over `MESSAGE.txt` |
| `UPDATE-NOTICE-BIP47-SIGNATURE.<id>.txt` | a signer's BIP47 signature over `UPDATE-NOTICE.txt` |

`<tag>` is the release tag, a lowercase `v` followed by the version, for
example `v6.1.0`. `<id>` is the signer's id in
[`docs/release-signers.md`](docs/release-signers.md): `maxtannahill`,
`tetragrammalol` or `wanderingking`. A release needs valid signatures
from 2 different payment codes on that list, on `MESSAGE.txt` and on
`UPDATE-NOTICE.txt`. One signer is not enough, and the same code cannot
count twice.

In short, download every file from the release page into one folder, then
from a clone of this repository run:

```
tools/sentinel-release/sentinel-release verify <release dir>
```

`<release dir>` is the folder holding the release files, with exactly one
APK in it. The checker needs Python 3.9 or later and `apksigner` from the
Android SDK build tools, and it runs offline. You want a last line that is
exactly `OK`. Anything else means stop: do not install the APK.

You can also compare the APK hash by eye, in the same folder:

```
sha256sum -c SHA256SUMS
```

On macOS, use `shasum -a 256 -c SHA256SUMS`. You want the APK line to end
in `OK`. This checks the hash only; the signatures are checked by the
command above.

The APK itself is signed with an Android signing certificate, the same one for
every release since V5.1.0 (subject `CN=Wandering King 072`). Its SHA-256,
which Obtainium and AppVerifier use, is:

```
79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894
```

Check it with `apksigner verify --print-certs Sentinel_<tag>_production.apk`, or on the
phone with AppVerifier, which shows it as
`79:65:5C:78:08:15:89:E2:56:D0:98:F7:37:D3:2B:54:78:8B:FF:1A:D1:D8:F6:6B:13:1A:6A:53:16:D2:18:94`.

[`docs/verifying.md`](docs/verifying.md) explains each step, what the warnings
mean, and both certificate checks in full.

Two limits worth knowing:

- From 6.1, trust rests on the release signers' payment codes in
  [`docs/release-signers.md`](docs/release-signers.md). **Check the payment
  codes and their mainnet notification addresses, not the names.**
- A signed release APK will never have the same SHA-256 as an APK you
  build yourself, because your build is unsigned (or signed with a
  different key). To check that a release was built from the tagged
  source, rebuild it from the tag in the pinned container and compare it
  with the signed release, ignoring the signature, as
  [`docs/verifying.md`](docs/verifying.md) describes. A mismatch outside
  the container can come from the JDK or the build environment, so it is
  not by itself proof of tampering.

### Earlier releases

V6.0.0 and V5.2.0 were signed with one OpenPGP key, on `SHA256SUMS.asc`,
and were not given BIP47 signatures afterward. Each attached three files:
the APK (`Sentinel_V6.0.0_production.apk` or
`Sentinel_V5.2.0_production.apk`), `SHA256SUMS` and `SHA256SUMS.asc`.
Check that signature, then the certificate above.

The signature is made with this key, published on the
[Ubuntu keyserver](https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x01FEE827374CDE450791DC311077741E06A8C385).
There is no `keys/` folder in this repository.

```
01FE E827 374C DE45 0791 DC31 1077 741E 06A8 C385
```

In short, on a computer with GnuPG, in the folder holding all three files:

```
gpg --keyserver hkps://keyserver.ubuntu.com --recv-keys 01FEE827374CDE450791DC311077741E06A8C385
gpg --fingerprint 01FEE827374CDE450791DC311077741E06A8C385
gpg --verify SHA256SUMS.asc SHA256SUMS
sha256sum -c SHA256SUMS
```

You want `Good signature` from the fingerprint above, and `OK` beside the APK.

The key belongs to wanderingking072 and signed the releases from V5.1.0 to
V6.0.0. Its user ID is `WanderingKing072`; an older `samourai.is` user ID
shows as revoked, which is expected. **Check the fingerprint, not the
name.**

V5.1.0, V5.1.1, V5.1.1a and V5.1.2 were published with the APK alone. For
those releases, check the certificate above.

## Upgrading

Android only installs an app over an existing one when both are signed with
the same certificate. That decides how you upgrade, and it is also a useful
check in itself.

Before any upgrade, export a backup from Settings, as the app's data is the
only copy of your labels and wallet list.

**From V5.1.0 or later:** install over the existing app. Every release since
V5.1.0 is signed with the same certificate, so Android upgrades it in place and
keeps your data.

**From a Samourai-era build (anything before V5.1.0):** you must uninstall
first. Samourai signed those builds with a different key, which this project
does not have, so Android will refuse to install over them. To move across:

1. In the old Sentinel, export a backup from Settings and keep its passphrase.
   Note your Dojo pairing details too.
2. Uninstall the old Sentinel.
3. Install the new APK, after [verifying it](#verify-the-apk).
4. Import the backup, and pair with a Dojo again if the backup did not bring
   the pairing across.

This is the one case where uninstalling is right. Upgrading from V5.1.0 or
later, a signature error means the file is not what it claims to be: stop and
[verify it](#verify-the-apk) rather than uninstalling.

## Build from source

Requirements: JDK 17 or newer (CI uses JDK 21), and the Android SDK with
platform 35. Android Studio brings both. The Gradle wrapper fetches the right
Gradle (8.14.3) itself.

```
git clone https://github.com/Sentinel-Watch-OSP/sentinel-android.git
cd sentinel-android
./gradlew assembleProductionDebug
```

The APK lands in `app/build/outputs/apk/production/debug/`.

There are two product flavors:

- `production` is Sentinel, package `com.samourai.sentinel`. This is the one
  that is released.
- `staging` is **Sentinel Beta**, package `com.samourai.sentinel.staging`, so
  a local or staging build can sit beside a real install on the same phone.

Unit tests run with `./gradlew testProductionDebugUnitTest`. CI also runs the
staging unit tests and the hummingbird tests.

The app needs Android 7.0 or newer (`minSdk` 24). Android 5.x and 6.x were
dropped in 6.0. The camera library that supports phones with 16 KB memory
pages (CameraX 1.5) needs Android 6.0, and the per-host certificate checks
used over Tor need Android 7.0.

### No API key is needed

Earlier versions carried a `samourai.api` file asking builders to request a
key from Samourai's support address, which no longer exists. Since 6.0 that
file, the build fields that read it and the code paths for Samourai's hosted
servers are gone, and CI fails any change that reintroduces a Samourai
endpoint. The only API key Sentinel uses is your Dojo's, which arrives in the
pairing code and is never part of the build.

### Release builds

Release APKs are signed with a key that is not in this repository, so a
release build from your machine will be signed differently and cannot be
installed over an official one. That is Android working as intended.

## Dependency verification

Gradle checks every downloaded dependency, plugin and POM against
`gradle/verification-metadata.xml` (#573). Each artifact has a pinned SHA-256
checksum. Where the publisher signs its artifacts and the key is in
`gradle/verification-keyring.keys`, the PGP signature is checked too, and key
servers are never contacted. That includes the Bisq kmp-tor-resource key
(`4ECE E529 847B 49F1 81D6 9A7C 9BC4 7C3D 2AE1 FF8B`) for the
`io.github.rodvar.kmp-tor` Tor artifacts. An artifact that does not match fails
the build, locally and in CI. The release runtime and compile classpaths of
`:app` are also locked in `app/gradle.lockfile`, so a transitive version cannot
change without a reviewed diff.

The build only resolves from Google's Maven repository (limited to `androidx`,
`com.android`, `com.google.android` and `com.google.testing` groups) and Maven
Central.

After a dependency bump (including a Dependabot PR), regenerate both files and
review the diff before committing:

    ./scripts/update-dependency-verification.sh

The script runs the same Gradle tasks as CI with
`--write-verification-metadata pgp,sha256 --export-keys`, then rewrites the
lockfile with `--write-locks`. New entries should only cover the artifacts you
bumped. A changed checksum for an existing version, a new signing key for an
existing group, or a new `ignored-key` needs a closer look before it is
accepted. A new signing key has to come from the publisher's own channel (for
example, the key file in the project repository), not only from a key server.

Do not build with `--dependency-verification=off` or
`-Dorg.gradle.dependency.verification=lenient` to get past a failure.

## Who made it

Most of this repository's history is Samourai's. Their developers wrote
Sentinel and maintained it until 2021, and every one of those commits is kept
here.

Since 2024, what the commit history shows is:

- **wanderingking072 (Wandering King)** restarted the project in 2024 and
  made the releases from V5.1.0 to V5.2.0.
- **tetragrammalol** wrote most of 6.0, developed on a fork and merged
  here with its history intact. That covers the Tor rework, label
  management (BIP-329, UTXO labels, Whirlpool and Bad Bank auto-labels),
  removal of Samourai's servers, and a long run of crash and sync fixes.
- **maxtannahill (Max Tannahill)** moved the project into this organization
  and worked on 6.0: signature checks for Dojo Bay listings (BIP47) and
  pairing safeguards for community Dojos, Tor updates up to 0.4.9.16 with
  masked debug logs, PIN and restore fixes, limits on untrusted PSBT and paste
  input, merging backup imports, a BouncyCastle security update, and the
  verification guide, security policy and issue templates.
- **btcwrestle** contributed the community Dojo (Dojo Bay) picker, the Dojo
  pairing credentials viewer, the Dojo balance and data-loss fixes, and the
  build move from kapt to KSP.
- **MightyMercurian** contributed stability fixes: a null-safety crash,
  blocking calls on the main thread, coroutine scopes and logging (#6 to #9).
- **ottosch** added labels for testnet addresses (#11).

The commit history is the full record of who did what. Pull request and issue
numbers from earlier 6.0 work appear in many commit messages as plain `#N`.
In this repository those numbers point at different items.

## Contributing and license

[CONTRIBUTING.md](CONTRIBUTING.md) covers setting up, branches, tests and pull
requests. Work goes to `develop`. Report security problems privately, as
[SECURITY.md](SECURITY.md) explains, not in a public issue. This repository
has private vulnerability reporting turned on. Support is through GitHub
issues only.

Sentinel is released into the public domain under the
[Unlicense](LICENSE). The bundled libraries (`bitcoinj`, `extlibj` and others)
keep their own licenses, which sit in their folders.
