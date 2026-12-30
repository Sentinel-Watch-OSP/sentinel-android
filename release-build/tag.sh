# shellcheck shell=bash
#
# Tag helpers shared by the release build scripts. Source this file.

# Prints the versionName for a release tag: the tag without its leading "v".
# Accepts v6.1.0 and v6.1.0-dojobay.N, and the historical capital-V form
# (V6.0.0). Anything else is refused, so a branch name or a typo can't
# produce a release build.
sentinel_version_name_from_tag() {
    local tag="${1-}"
    if [[ ! "$tag" =~ ^[vV]([0-9]+\.[0-9]+\.[0-9]+(-dojobay\.[0-9]+)?)$ ]]; then
        echo "error: '$tag' is not a release tag (expected vMAJOR.MINOR.PATCH or vMAJOR.MINOR.PATCH-dojobay.N)" >&2
        return 1
    fi
    printf '%s\n' "${BASH_REMATCH[1]}"
}

# Prints the Gradle version named by a gradle-wrapper.properties file.
sentinel_gradle_version_from_wrapper() {
    local file="$1" url
    url="$(sed -n 's/^distributionUrl=//p' "$file" | tr -d '\r')"
    if [[ ! "$url" =~ /gradle-([0-9]+(\.[0-9]+)+)-bin\.zip$ ]]; then
        echo "error: unsupported distributionUrl in $file: $url" >&2
        return 1
    fi
    printf '%s\n' "${BASH_REMATCH[1]}"
}

# Prints the distributionSha256Sum from a gradle-wrapper.properties file, or
# nothing if the file doesn't pin one.
sentinel_gradle_sha256_from_wrapper() {
    sed -n 's/^distributionSha256Sum=//p' "$1" | tr -d '\r'
}
