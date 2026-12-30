#!/usr/bin/env bash
#
# Builds the unsigned production APK and the source zip for a release tag in
# the pinned container (release-build/Dockerfile), and prints their sha256.
#
#   scripts/release-build.sh [--runtime podman|docker] [--out DIR] [--commit SHA] <tag>
#
# The tag must exist in this clone, for example v6.1.0. Every run uses a new
# container with an empty Gradle cache. Dependencies are downloaded and checked
# against gradle/verification-metadata.xml. See docs/reproducible-builds.md.

set -euo pipefail

usage() {
    echo "usage: $0 [--runtime podman|docker] [--out DIR] [--commit SHA] <tag>" >&2
    exit 2
}

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(git -C "$script_dir" rev-parse --show-toplevel)"
# shellcheck source=release-build/tag.sh
. "$repo/release-build/tag.sh"

runtime=""
out=""
expected_commit=""
tag=""
while [ $# -gt 0 ]; do
    case "$1" in
        --runtime) [ $# -ge 2 ] || usage; runtime="$2"; shift 2 ;;
        --out) [ $# -ge 2 ] || usage; out="$2"; shift 2 ;;
        --commit) [ $# -ge 2 ] || usage; expected_commit="$2"; shift 2 ;;
        -h|--help) usage ;;
        -*) echo "error: unknown option $1" >&2; usage ;;
        *) [ -z "$tag" ] || usage; tag="$1"; shift ;;
    esac
done
[ -n "$tag" ] || usage

sentinel_version_name_from_tag "$tag" > /dev/null || exit 2

if ! commit="$(git -C "$repo" rev-parse --verify --quiet "refs/tags/$tag^{commit}")"; then
    echo "error: tag $tag isn't in this clone (git fetch --tags first)" >&2
    exit 1
fi
if [ -n "$expected_commit" ] && [ "$commit" != "$expected_commit" ]; then
    echo "error: $tag is $commit, expected $expected_commit" >&2
    exit 1
fi

if [ -z "$runtime" ]; then
    if command -v podman > /dev/null; then
        runtime=podman
    elif command -v docker > /dev/null; then
        runtime=docker
    else
        echo "error: neither podman nor docker is installed" >&2
        exit 1
    fi
fi
case "$runtime" in
    podman) user_args=("--userns=keep-id:uid=1000,gid=1000") ;;
    docker) user_args=(--user "$(id -u):$(id -g)") ;;
    *) echo "error: unsupported runtime $runtime" >&2; exit 2 ;;
esac

out="${out:-$PWD/release-build-$tag}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
if [ -n "$(ls -A "$out")" ]; then
    echo "error: $out is not empty" >&2
    exit 1
fi

# The image is named after the files it's built from, so a changed pin gets
# a new image instead of reusing a stale one.
context="$repo/release-build"
image_id="$(cat "$context/Dockerfile" "$context/build-in-container.sh" "$context/tag.sh" | sha256sum | cut -c1-16)"
image="localhost/sentinel-release-build:$image_id"
if ! "$runtime" image inspect "$image" > /dev/null 2>&1; then
    "$runtime" build -t "$image" -f "$context/Dockerfile" "$context"
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
git -C "$repo" bundle create -q "$work/source.bundle" "refs/tags/$tag"
chmod 0755 "$work"
chmod 0644 "$work/source.bundle"

"$runtime" run --rm "${user_args[@]}" \
    -e EXPECTED_COMMIT="$commit" \
    -v "$work:/in:ro" \
    -v "$out:/out" \
    "$image" "$tag"

echo "Outputs in $out:"
cat "$out/build-sha256sums.txt"
