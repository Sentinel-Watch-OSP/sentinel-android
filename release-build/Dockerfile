# syntax=docker/dockerfile:1
#
# Pinned build environment for Sentinel release APKs and source zips.
# See docs/reproducible-builds.md. scripts/release-build.sh builds and runs it.
#
# Everything that ends up in the image is pinned:
# - the base image by digest,
# - Debian packages by a snapshot.debian.org date,
# - the JDK, the Android SDK packages and Gradle by version and sha256.
#
# Changing any pin changes the build environment. Do it in its own commit and
# rebuild an older tag to show the output didn't change (or say why it did).

ARG DEBIAN_IMAGE=docker.io/library/debian:trixie-20261123-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
ARG DEBIAN_SNAPSHOT=20261123T000000Z

FROM ${DEBIAN_IMAGE} AS base
ARG DEBIAN_SNAPSHOT
# The slim image has no CA certificates, so TLS to snapshot.debian.org can't
# be checked on the first install. Package integrity doesn't depend on TLS:
# apt checks every package against the snapshot's InRelease file, which is
# signed by the Debian archive key already in the image.
RUN set -eux; \
    rm -f /etc/apt/sources.list.d/debian.sources /etc/apt/sources.list; \
    printf 'deb https://snapshot.debian.org/archive/debian/%s trixie main\n' "$DEBIAN_SNAPSHOT" > /etc/apt/sources.list; \
    printf 'deb https://snapshot.debian.org/archive/debian-security/%s trixie-security main\n' "$DEBIAN_SNAPSHOT" >> /etc/apt/sources.list; \
    printf 'Acquire::Check-Valid-Until "false";\nAcquire::https::snapshot.debian.org::Verify-Peer "false";\nAcquire::Retries "5";\nAPT::Install-Recommends "false";\n' > /etc/apt/apt.conf.d/90release-build; \
    apt-get update; \
    apt-get install -y ca-certificates git; \
    rm -rf /var/lib/apt/lists/*

FROM base AS fetch
RUN set -eux; \
    apt-get update; \
    apt-get install -y curl unzip; \
    rm -rf /var/lib/apt/lists/*

# Temurin JDK 21.0.8+9, pinned by sha256 for release builds.
# GitHub Actions CI uses Azul Zulu 21 (21.0.13+1.2).
ARG JDK_URL=https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.8%2B9/OpenJDK21U-jdk_x64_linux_hotspot_21.0.8_9.tar.gz
ARG JDK_SHA256=f2dc5418092c43003db8f9005c4a286e1c0104fea96ccdd49e8ebd037cac9219

# Android SDK packages, straight from Google's repository. The sha1 values in
# Google's repository-2 index match these files; we pin sha256.
# build-tools 34.0.0 is the version AGP 8.7 uses by default. 35.0.0 provides
# the apksigner that matches the V6.0.0 release layout.
ARG SDK_REPO=https://dl.google.com/android/repository
ARG PLATFORM_35_ZIP=platform-35_r02.zip
ARG PLATFORM_35_SHA256=0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0
ARG BUILD_TOOLS_34_ZIP=build-tools_r34-linux.zip
ARG BUILD_TOOLS_34_SHA256=e858c4b60069d0431051b225d384413b1643e1289b00a4825aed347f25bd510f
ARG BUILD_TOOLS_35_ZIP=build-tools_r35_linux.zip
ARG BUILD_TOOLS_35_SHA256=bd3a4966912eb8b30ed0d00b0cda6b6543b949d5ffe00bea54c04c81e1561d88

# Gradle distributions, by the version a tag's wrapper asks for. The build
# script refuses a tag whose wrapper names a version that isn't here.
ARG GRADLE_8_14_3_SHA256=bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531
ARG GRADLE_8_14_8_SHA256=94da89692fc3ca6d2d0ce6bb48548762ea0f1897ba444286f5c7f3759c7af651

WORKDIR /fetch
RUN set -eux; \
    curl -fsSL --retry 5 -o jdk.tar.gz "$JDK_URL"; \
    curl -fsSL --retry 5 -o platform-35.zip "$SDK_REPO/$PLATFORM_35_ZIP"; \
    curl -fsSL --retry 5 -o build-tools-34.zip "$SDK_REPO/$BUILD_TOOLS_34_ZIP"; \
    curl -fsSL --retry 5 -o build-tools-35.zip "$SDK_REPO/$BUILD_TOOLS_35_ZIP"; \
    curl -fsSL --retry 5 -o gradle-8.14.3-bin.zip https://services.gradle.org/distributions/gradle-8.14.3-bin.zip; \
    curl -fsSL --retry 5 -o gradle-8.14.8-bin.zip https://services.gradle.org/distributions/gradle-8.14.8-bin.zip; \
    printf '%s  %s\n' \
        "$JDK_SHA256" jdk.tar.gz \
        "$PLATFORM_35_SHA256" platform-35.zip \
        "$BUILD_TOOLS_34_SHA256" build-tools-34.zip \
        "$BUILD_TOOLS_35_SHA256" build-tools-35.zip \
        "$GRADLE_8_14_3_SHA256" gradle-8.14.3-bin.zip \
        "$GRADLE_8_14_8_SHA256" gradle-8.14.8-bin.zip \
        > SHA256SUMS; \
    sha256sum -c SHA256SUMS; \
    mkdir -p /opt/jdk /opt/android-sdk/platforms /opt/android-sdk/build-tools /opt/android-sdk/licenses /opt/gradle; \
    tar -xzf jdk.tar.gz -C /opt/jdk --strip-components=1; \
    unzip -q platform-35.zip -d /tmp/p35 && mv /tmp/p35/android-35 /opt/android-sdk/platforms/android-35; \
    unzip -q build-tools-34.zip -d /tmp/bt34 && mv /tmp/bt34/android-14 /opt/android-sdk/build-tools/34.0.0; \
    unzip -q build-tools-35.zip -d /tmp/bt35 && mv /tmp/bt35/android-15 /opt/android-sdk/build-tools/35.0.0; \
    unzip -q gradle-8.14.3-bin.zip -d /opt/gradle && mv /opt/gradle/gradle-8.14.3 /opt/gradle/8.14.3; \
    unzip -q gradle-8.14.8-bin.zip -d /opt/gradle && mv /opt/gradle/gradle-8.14.8 /opt/gradle/8.14.8; \
    printf '%s  %s\n' "$GRADLE_8_14_3_SHA256" 8.14.3 "$GRADLE_8_14_8_SHA256" 8.14.8 > /opt/gradle/SHA256-BY-VERSION; \
    printf '\n24333f8a63b6825ea9c5514f83c2829b004d1fee' > /opt/android-sdk/licenses/android-sdk-license; \
    grep -q '^Pkg.Revision=35.0.0$' /opt/android-sdk/build-tools/35.0.0/source.properties; \
    grep -q '^Pkg.Revision=34.0.0$' /opt/android-sdk/build-tools/34.0.0/source.properties; \
    grep -q '^Pkg.Revision=2$' /opt/android-sdk/platforms/android-35/source.properties; \
    cp SHA256SUMS /opt/release-build-inputs.sha256

FROM base
COPY --from=fetch /opt /opt
COPY build-in-container.sh tag.sh /opt/release-build/
RUN set -eux; \
    chmod 0755 /opt/release-build/build-in-container.sh; \
    mkdir -p /work /out; \
    chmod 1777 /work /out; \
    useradd --uid 1000 --create-home --shell /bin/bash builder
ENV JAVA_HOME=/opt/jdk \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    PATH=/opt/jdk/bin:/opt/android-sdk/build-tools/35.0.0:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    TZ=UTC
USER builder
WORKDIR /work
ENTRYPOINT ["/opt/release-build/build-in-container.sh"]
