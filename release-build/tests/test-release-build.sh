#!/usr/bin/env bash
#
# Tests for the release build scripts that don't need a container runtime.
#   bash release-build/tests/test-release-build.sh

# The checks below use "test && pass || fail" on purpose: pass never fails.
# shellcheck disable=SC2015

set -uo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
# shellcheck source=release-build/tag.sh
. "$repo/release-build/tag.sh"

failures=0
pass() { echo "ok   $1"; }
fail() { echo "FAIL $1"; failures=$((failures + 1)); }

expect_version() {
    local tag="$1" want="$2" got
    if got="$(sentinel_version_name_from_tag "$tag" 2> /dev/null)" && [ "$got" = "$want" ]; then
        pass "$tag -> $want"
    else
        fail "$tag -> $want (got '${got:-error}')"
    fi
}

expect_refused() {
    if sentinel_version_name_from_tag "$1" > /dev/null 2>&1; then
        fail "'$1' should be refused"
    else
        pass "'$1' refused"
    fi
}

expect_version v6.1.0 6.1.0
expect_version V6.0.0 6.0.0
expect_version v6.1.0-dojobay.1 6.1.0-dojobay.1
expect_version v10.20.30-dojobay.123 10.20.30-dojobay.123
expect_refused ""
expect_refused 6.1.0
expect_refused vv6.1.0
expect_refused v6.1
expect_refused v6.1.0-rc.1
expect_refused v6.1.0-dojobay.
expect_refused v6.1.0-dojobay.1x
expect_refused "v6.1.0 "
expect_refused master
expect_refused "v6.1.0
v6.2.0"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

printf 'distributionBase=GRADLE_USER_HOME\ndistributionUrl=https\\://services.gradle.org/distributions/gradle-8.14.8-bin.zip\ndistributionSha256Sum=94da89692fc3ca6d2d0ce6bb48548762ea0f1897ba444286f5c7f3759c7af651\r\n' > "$tmp/pinned.properties"
printf 'distributionUrl=https\\://services.gradle.org/distributions/gradle-8.14.3-bin.zip\n' > "$tmp/unpinned.properties"
printf 'distributionUrl=https\\://services.gradle.org/distributions/gradle-8.14.3-all.zip\n' > "$tmp/all.properties"

[ "$(sentinel_gradle_version_from_wrapper "$tmp/pinned.properties")" = 8.14.8 ] \
    && pass "wrapper version 8.14.8" || fail "wrapper version 8.14.8"
[ "$(sentinel_gradle_sha256_from_wrapper "$tmp/pinned.properties")" = 94da89692fc3ca6d2d0ce6bb48548762ea0f1897ba444286f5c7f3759c7af651 ] \
    && pass "wrapper sha256, CR stripped" || fail "wrapper sha256, CR stripped"
[ "$(sentinel_gradle_version_from_wrapper "$tmp/unpinned.properties")" = 8.14.3 ] \
    && pass "wrapper version 8.14.3" || fail "wrapper version 8.14.3"
[ -z "$(sentinel_gradle_sha256_from_wrapper "$tmp/unpinned.properties")" ] \
    && pass "no wrapper sha256" || fail "no wrapper sha256"
sentinel_gradle_version_from_wrapper "$tmp/all.properties" > /dev/null 2>&1 \
    && fail "-all distribution refused" || pass "-all distribution refused"

# The tag checks in the Dockerfile's Gradle list and the wrapper must agree:
# master's wrapper version has to be one the image provides.
master_gradle="$(sentinel_gradle_version_from_wrapper "$repo/gradle/wrapper/gradle-wrapper.properties")"
master_sha="$(sentinel_gradle_sha256_from_wrapper "$repo/gradle/wrapper/gradle-wrapper.properties")"
var="GRADLE_$(printf '%s' "$master_gradle" | tr . _)_SHA256"
if grep -q "^ARG $var=$master_sha\$" "$repo/release-build/Dockerfile"; then
    pass "image pins Gradle $master_gradle with the wrapper's sha256"
else
    fail "image doesn't pin Gradle $master_gradle as $master_sha"
fi

# The host script refuses a bad tag before it needs a container runtime.
"$repo/scripts/release-build.sh" not-a-tag > /dev/null 2>&1
[ $? -eq 2 ] && pass "host script refuses a bad tag" || fail "host script refuses a bad tag"
"$repo/scripts/release-build.sh" > /dev/null 2>&1
[ $? -eq 2 ] && pass "host script needs a tag" || fail "host script needs a tag"

if command -v shellcheck > /dev/null; then
    if shellcheck -x -P "$repo" "$repo/release-build/tag.sh" "$repo/release-build/build-in-container.sh" \
        "$repo/scripts/release-build.sh" "$repo/release-build/tests/test-release-build.sh"; then
        pass shellcheck
    else
        fail shellcheck
    fi
else
    echo "skip shellcheck (not installed)"
fi

if [ "$failures" -ne 0 ]; then
    echo "$failures failure(s)"
    exit 1
fi
echo "all passed"
