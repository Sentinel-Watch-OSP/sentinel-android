#!/usr/bin/env bash
#
# Runs inside the release build container (release-build/Dockerfile).
# Builds the unsigned production APK and the source zip for one tag.
#
# Inputs:
#   $1                 the tag, for example v6.1.0
#   /in/source.bundle  a git bundle that contains refs/tags/<tag>
#   EXPECTED_COMMIT    optional; the build stops if the tag isn't this commit
# Outputs, in /out:
#   Sentinel_<tag>_production-unsigned.apk
#   sentinel-android-<tag>-source.zip
#   build-sha256sums.txt   sha256 of the two files above
#   build-info.txt         tag, commit and tool versions

set -euo pipefail

# shellcheck source=release-build/tag.sh
. /opt/release-build/tag.sh

tag="${1-}"
version_name="$(sentinel_version_name_from_tag "$tag")"
bundle=/in/source.bundle
out=/out
src=/work/sentinel-android

[ -f "$bundle" ] || { echo "error: $bundle is missing" >&2; exit 1; }
if [ -n "$(ls -A "$out")" ]; then
    echo "error: $out is not empty" >&2
    exit 1
fi

# Nothing that could sign the APK or skip the release checks may leak in.
unset CI_RELEASE_KEYSTORE ANDROID_RELEASE_STORE_PASSWORD ANDROID_RELEASE_KEY_ALIAS \
    ANDROID_RELEASE_KEY_PASSWORD SENTINEL_ALLOW_UNTAGGED_PRODUCTION SENTINEL_VERSION_NAME \
    GITHUB_REF GITHUB_REF_NAME
export GRADLE_USER_HOME=/work/gradle-home
export GIT_CONFIG_NOSYSTEM=1 HOME=/work/home
mkdir -p "$HOME"

git init -q "$src"
git -C "$src" fetch -q --no-tags "$bundle" "refs/tags/$tag:refs/tags/$tag"
commit="$(git -C "$src" rev-parse "refs/tags/$tag^{commit}")"
if [ -n "${EXPECTED_COMMIT:-}" ] && [ "$commit" != "$EXPECTED_COMMIT" ]; then
    echo "error: $tag is $commit, expected $EXPECTED_COMMIT" >&2
    exit 1
fi
git -C "$src" -c advice.detachedHead=false checkout -q --detach "refs/tags/$tag"

# Gradle comes from the image, at the version the tag's wrapper names. If the
# wrapper also pins a checksum, it must match the image's.
wrapper="$src/gradle/wrapper/gradle-wrapper.properties"
gradle_version="$(sentinel_gradle_version_from_wrapper "$wrapper")"
gradle_home="/opt/gradle/$gradle_version"
if [ ! -x "$gradle_home/bin/gradle" ]; then
    echo "error: $tag wants Gradle $gradle_version, which this image doesn't have" >&2
    exit 1
fi
image_sha="$(awk -v v="$gradle_version" '$2 == v { print $1 }' /opt/gradle/SHA256-BY-VERSION)"
wrapper_sha="$(sentinel_gradle_sha256_from_wrapper "$wrapper")"
if [ -n "$wrapper_sha" ] && [ "$wrapper_sha" != "$image_sha" ]; then
    echo "error: the wrapper pins Gradle $gradle_version as $wrapper_sha, the image has $image_sha" >&2
    exit 1
fi

echo "Building $tag ($commit), versionName $version_name, Gradle $gradle_version"
"$gradle_home/bin/gradle" --no-daemon --console=plain --stacktrace -p "$src" \
    :app:assembleProductionRelease "-Psentinel.versionName=$version_name"

apk_dir="$src/app/build/outputs/apk/production/release"
apk="$apk_dir/app-production-release-unsigned.apk"
mapfile -t apks < <(find "$apk_dir" -maxdepth 1 -type f -name '*.apk')
if [ "${#apks[@]}" -ne 1 ] || [ "${apks[0]}" != "$apk" ]; then
    echo "error: expected only $apk, found: ${apks[*]:-none}" >&2
    exit 1
fi

apk_name="Sentinel_${tag}_production-unsigned.apk"
zip_name="sentinel-android-${tag}-source.zip"
cp "$apk" "$out/$apk_name"
git -C "$src" archive --format=zip "--prefix=sentinel-android-$tag/" \
    -o "$out/$zip_name" "refs/tags/$tag"

(cd "$out" && sha256sum "$apk_name" "$zip_name" > build-sha256sums.txt)

{
    echo "tag: $tag"
    echo "commit: $commit"
    echo "versionName: $version_name"
    echo "gradle: $gradle_version $image_sha"
    echo "java: $(java -version 2>&1 | head -n 2 | tail -n 1)"
    echo "git: $(git --version)"
    echo "inputs:"
    sed 's/^/  /' /opt/release-build-inputs.sha256
} > "$out/build-info.txt"

cat "$out/build-sha256sums.txt"
