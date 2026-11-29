# Contributing to Sentinel

Thank you for helping. This file is for people changing the code. If you only
want to install or verify the app, the [README](README.md) is the place.

Support is through GitHub issues only. Security problems go through
[private vulnerability reporting](https://github.com/Sentinel-Watch-OSP/sentinel-android/security/advisories/new),
as [SECURITY.md](SECURITY.md) explains, not through a public issue or pull
request.

## Setting up

You need JDK 17 or newer (CI uses JDK 21) and the Android SDK with platform
35. Android Studio provides both; open the repository root as a project. The
Gradle wrapper fetches Gradle 8.14.3 itself. From a terminal:

```
./gradlew assembleProductionDebug
./gradlew testProductionDebugUnitTest
```

You do not need an API key. The only API key Sentinel uses is your Dojo's,
which arrives in the pairing code.

To try the app against real data you need a Dojo to pair with. A testnet Dojo
is the safest choice while developing, and the `staging` flavor (**Sentinel
Beta**, `com.samourai.sentinel.staging`) installs beside a real Sentinel so you
do not have to touch your own data.

## Project structure

```
app/                   the Android app (Kotlin and some Java)
  src/main/java/com/samourai/sentinel/
    api/               Dojo HTTP client and endpoints
    core/              wallet state, sync, HD and SegWit derivation
    data/              Room database and models
    send/              composing transactions and fees
    sweep/             sweeping a single private key
    tor/               the bundled Tor client
    ui/                activities, fragments, Dojo pairing screens
    util/              export and import, web helpers
    widgets/           custom views
  src/test/            unit tests (run on CI)
  src/androidTest/     instrumented tests (not run on CI)
bitcoinj/              vendored bitcoinj, with Samourai changes
extlibj/               Samourai's shared wallet library (vendored)
boltzmann-java/        transaction-privacy analysis (vendored)
hummingbird-android/   animated QR (UR) support
xmanager-protocol/     vendored Samourai protocol module
docs/                  verifying.md: how to check a downloaded APK
qa/                    device test suite
```

The package names still say `samourai`. The application ID cannot change
without breaking upgrades for every existing user, and renaming the Java and
Kotlin packages alone would touch every file for no user-visible gain, so both
stay.

## Branches

There are two long-lived branches:

- **`develop`** is the integration branch. Open work pull requests against
  `develop`. They are merged with a merge commit, so contributors keep credit.
- **`master`** moves only at a release, through a merge-commit pull request
  from `develop`. Each release merge commit is tagged `VX.Y.Z` (capital
  `V`, matching V5.2.0, V5.1.2 and earlier). It should always build.

Release candidates are tagged `VX.Y.Z-rc.N` on `develop` and published as
pre-releases. Rebase-merge is not used. Back-merges from `master` to
`develop` use a merge commit.

## Conventions

- Copy, in the app and in documentation, is **American English**.
- New code is Kotlin. Java files are fine to edit in place; convert one only
  when you are already changing most of it.
- Comments describe what is true now. Why something changed, or what was tried
  and rejected, goes in the commit message and the pull request description.
  Larger design questions are discussed in an issue first, and the pull request
  links to it.
- Do not add a dependency that phones home, includes analytics, or needs
  proprietary Google services. Sentinel must work as a sideloaded install.

## Pull requests

- **Target `develop`.**
- **One concern per pull request**, and ideally one per commit. A refactor and
  a behavior change in the same diff is hard to review and harder to revert.
- **Describe the behavior, not the diff.** Say what a user would notice, and
  how you tested it: device or emulator, Android version, mainnet or testnet.
- **Say what it touches if it is privacy-relevant.** Anything that changes what
  is sent to a Dojo, what goes over or around Tor, what is stored on the phone,
  what an export contains, or how the send and sweep tools handle keys needs a
  sentence on what could leak and to whom.
- **CI must be green.** The CI job is **Build and test staging APK**. It
  builds the staging debug APK and runs the unit tests. Locally you can use
  the two commands in [Setting up](#setting-up); CI also runs the staging
  and hummingbird unit tests. The device test suite lives in [`qa/`](qa/README.md).
- Screenshots for UI changes help a great deal.

Security problems go through private reporting, never a public pull request
that describes the hole; see [SECURITY.md](SECURITY.md).

## Releases (maintainers)

Bump `versionCode` and `versionName`, then:

- For a release candidate, tag `VX.Y.Z-rc.N` on `develop` and publish it as a
  pre-release.
- For a final release, merge `develop` into `master` with a merge commit and
  tag `VX.Y.Z` on that merge commit.

Each published release carries `Sentinel_VX.Y.Z_production.apk`, `SHA256SUMS` and
`SHA256SUMS.asc`. Production APKs are signed locally with the release key,
which is not in this repository. The OpenPGP signature on `SHA256SUMS` is
made with the key in the README and in [`docs/verifying.md`](docs/verifying.md).

## License

By contributing you agree that your work is released under the
[Unlicense](LICENSE), like the rest of Sentinel.
