# Reproducible builds

Sentinel's production APK can be rebuilt from its tag, by anyone, to the same
bytes apart from the signature. This page is for maintainers and release
signers: how release builds are made, how a second signer checks the signed
APK, and what isn't covered yet. Users can follow the shorter steps in
[verifying.md](verifying.md#reproducible-builds).

Release tags look like `v6.1.0` (release candidates add `-dojobay.N`). Below,
`<tag>` stands for the release's tag. V6.0.0 used a capital V; the scripts
accept both forms.

## The release build container

`release-build/Dockerfile` describes the one environment release builds use.
The production APK is built with it, not with Android Studio. Everything in it
is pinned:

| Input | Pin |
|---|---|
| Base image | `debian:trixie-20261123-slim`, by digest |
| Debian packages (git, CA certificates) | snapshot.debian.org, 2026-11-23 |
| JDK | Temurin 21.0.8+9, by sha256 (GitHub Actions CI uses Azul Zulu 21, 21.0.13+1.2) |
| Android SDK | platform 35 r02, build-tools 34.0.0 and 35.0.0, by sha256 |
| Gradle | 8.14.3 and 8.14.8, by sha256 |
| Maven dependencies | `gradle/verification-metadata.xml` in the tag |

Gradle comes from the image, at the version the tag's wrapper names. If the
wrapper also pins `distributionSha256Sum`, it has to match the image's value,
and a tag that asks for a Gradle version the image doesn't have is refused.
Bumping Gradle in the wrapper therefore also means adding that version to the
Dockerfile. build-tools 34.0.0 is what AGP uses to build; 35.0.0 provides
`apksigner`.

## Building a tag

```
scripts/release-build.sh <tag>
```

This needs git and podman (rootless is fine) or docker, an x86-64 machine,
network access, and about 10 GB of free disk. The script:

1. checks that `<tag>` is a release tag and exists in your clone,
2. builds the image if you don't have it yet (it's named after a hash of the
   files in `release-build/`, so a changed pin gets a new image),
3. hands the container a git bundle of the tag and nothing else from your
   clone, and starts it with an empty Gradle cache,
4. checks out the tag inside the container and runs
   `:app:assembleProductionRelease -Psentinel.versionName=<tag without the v>`
   with every release-signing variable unset,
5. runs `git archive --format=zip --prefix=sentinel-android-<tag>/` on the tag,
   inside the container, so the git and zlib versions are fixed,
6. writes these to `release-build-<tag>/` (or `--out DIR`) and prints their
   SHA-256:

| File | What it is |
|---|---|
| `Sentinel_<tag>_production-unsigned.apk` | the unsigned production APK |
| `sentinel-android-<tag>-source.zip` | the source zip release asset |
| `build-sha256sums.txt` | SHA-256 of the two files above |
| `build-info.txt` | tag, commit, Gradle, JDK and git versions, and the image's input hashes |

`--commit <sha>` makes the build stop unless the tag points at that commit.
`--runtime podman|docker` picks the runtime when both are installed.

The tests for the script logic that doesn't need a container (tag parsing,
the wrapper checks and shellcheck) run with:

```
bash release-build/tests/test-release-build.sh
```

## Signing

The production APK is signed offline, after the build, with `apksigner` from
build-tools 35.0.0 and `--alignment-preserved`, with the v1, v2 and v3
schemes on (v1 because minSdk is 24, v3 for key rotation later):

```
apksigner sign --alignment-preserved --ks <keystore> --ks-key-alias <alias> --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false --out Sentinel_<tag>_production.apk Sentinel_<tag>_production-unsigned.apk
```

Without `--alignment-preserved`, apksigner rewrites the padding in front of
every stored entry. No file in the APK changes, but the data offsets do, so
`apksigcopier compare --unsigned` fails against the unsigned build. That's
what happened with V6.0.0 (see below).

## Checking a signed release (second signer)

Before signing the release text, a second signer checks that the signed APK is
the unsigned build plus a signature:

1. **Rebuild from the tag** in the container, on their own machine:

   ```
   scripts/release-build.sh --commit <commit from MESSAGE.txt> <tag>
   ```

2. **Compare** the signed APK with the rebuild:

   ```
   apksigcopier compare --unsigned Sentinel_<tag>_production.apk release-build-<tag>/Sentinel_<tag>_production-unsigned.apk
   ```

   Exit code 0 means the two are identical apart from the signature.

3. **Compare the source zip:** its SHA-256 in `build-sha256sums.txt` should
   match the release's `SHA256SUMS`. If it doesn't, unzip both and `diff -r`
   them; a different zip with the same files isn't a code change.

4. **Optional, the CI attestation.** CI builds the unsigned APK from the tag
   and attests it with `actions/attest-build-provenance`. The attested APK is
   a workflow artifact only, never a release asset. To check it:

   ```
   gh attestation verify Sentinel_<tag>_production-unsigned.apk --repo Sentinel-Watch-OSP/sentinel-android
   apksigcopier compare --unsigned Sentinel_<tag>_production.apk Sentinel_<tag>_production-unsigned.apk
   ```

   The attestation proves which workflow, commit and runner built that file,
   not who published the release. Until rebuilding is routine for every
   signer, comparing against the attested APK is the fallback. It is weaker,
   because it trusts GitHub's runners instead of the signer's own machine.

## Source zip and `.gitattributes`

The source zip is made from the tag, so `git archive` stamps every entry with
the commit time, and two runs of the same container give the same bytes. The
zip comment holds the commit id. We publish our own zip because GitHub's
automatic "Source code (zip)" isn't guaranteed to keep the same bytes.

`export-ignore` entries in `.gitattributes` would leave files out of the zip.
Check before each release:

```
git show <tag>:.gitattributes
```

The repository has no `.gitattributes` today (checked at V6.0.0 and current
master), so the zip holds every tracked file. There are no submodules, so it's
the complete source.

## V6.0.0

V6.0.0 was built from `de04d1d51d242e41610fb67e68b657fc6416ab2a`. Rebuilding it
gives an unsigned APK whose 1,330 entries are byte-identical to the release, in
the same order and with the same compression. Its SHA-256 is
`5e4080d2bba193b612b5145d9e0c12dad2391355c9b9c3efc213275b3ff977dc`, the same on
Temurin 21.0.6 and 21.0.8 and in the container.

V6.0.0 was signed without `--alignment-preserved`, so `apksigcopier compare
--unsigned` fails against it. Signing the rebuild with a throwaway key using
apksigner 35.0.0 (v1, v2 and v3 on) reproduces the release's layout, and then
`apksigcopier compare` passes. apksigner 34.0.0 pads differently and doesn't.
The steps are in [verifying.md](verifying.md#v600). The published V6.0.0 APK
stays as it is.

## Remaining gaps

- **The image itself isn't bit-for-bit reproducible.** Its inputs are pinned,
  so two builds of it hold the same JDK, SDK, Gradle and Debian packages, but
  the image digest differs between machines. Compare outputs, not images.
- **Dependencies come from the network.** Gradle downloads Maven artifacts
  during the build. `gradle/verification-metadata.xml` checks each one, so a
  changed artifact fails the build, but a removed one also does.
- **Old Gradle wrappers have no checksum.** V6.0.0's wrapper has no
  `distributionSha256Sum`. The container's own pinned copy covers that.
- **x86-64 only.** The JDK and build-tools in the image are x86-64 builds. On
  an ARM machine (Apple silicon, for example) the container runs under
  emulation, which is slow, and that path hasn't been checked.
- **The first apt install doesn't check TLS.** The slim base image has no CA
  certificates. apt still checks every package against the snapshot's signed
  `InRelease` file, so integrity doesn't depend on TLS.
- **Only the production flavor.** The staging (Beta) APK is signed in CI and
  isn't part of this check.
- **The release notes say which checks were done.** The update notice has no
  `reproduced` field.
- **CI attestation isn't wired up yet.** The release workflow change is a
  separate PR. Until it lands, there's no attested artifact to compare with,
  and the rebuild is the only check.
