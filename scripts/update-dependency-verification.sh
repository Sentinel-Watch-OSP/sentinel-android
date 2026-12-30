#!/usr/bin/env bash
# #573: regenerate gradle/verification-metadata.xml,
# gradle/verification-keyring.keys and app/gradle.lockfile after a
# dependency change. Runs the Gradle tasks CI runs, so every artifact CI
# resolves gets a SHA-256 checksum (and a trusted key where the artifact is
# signed). Review the diff before committing; see README.md.
set -euo pipefail

cd "$(dirname "$0")/.."

write=(--write-verification-metadata pgp,sha256 --export-keys)
init=scripts/dependency-verification/aapt2-all-hosts.init.gradle

# help resolves every resolvable configuration of every project; the
# init script adds aapt2 for all three host OSes.
./gradlew "${write[@]}" -I "$init" help :app:resolveAapt2AllHosts

# Tasks that resolve detached configurations at execution time.
./gradlew "${write[@]}" \
  :app:assembleStagingDebug \
  :bitcoinj:assemble :extlibj:assemble :boltzmann-java:assemble \
  :hummingbird-android:assembleDebug :xmanager-protocol:assemble
./gradlew "${write[@]}" \
  :hummingbird-android:testDebugUnitTest \
  :app:testStagingDebugUnitTest --tests 'com.samourai.sentinel.helpers.SafeJsonTest'
SENTINEL_ALLOW_UNTAGGED_PRODUCTION=1 ./gradlew "${write[@]}" \
  :app:assembleStagingRelease :app:assembleProductionRelease
./gradlew "${write[@]}" :app:lintStagingDebug

./gradlew :app:dependencies --write-locks > /dev/null

git status --short -- gradle/verification-metadata.xml \
  gradle/verification-keyring.keys app/gradle.lockfile
