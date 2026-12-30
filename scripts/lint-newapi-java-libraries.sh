#!/usr/bin/env bash
# NewApi for java-library modules that Gradle checkDependencies cannot see.
# Those modules have no Android minSdk, so this uses the SDK lint CLI with a
# temporary minSdk 24 manifest, matching the app.
#
# The java-library list is derived from settings.gradle: included modules
# that apply java-library (or java / Kotlin JVM) are checked here, and
# included modules that apply an Android plugin are skipped. An include that
# is neither fails the script, so a new module cannot slip through unnoticed.
#
# Compiled class output must be present. This pass does not put third-party
# jars such as guava or bcprov on the classpath, so resolution of those
# types is limited; that is a known limit, not a reason to skip the check.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

# Pin matches .github/workflows/build-staging-apk.yml (cmdline-tools;24.0).
# 24.0 is the version CI resolved for cmdline-tools;latest on 2026-12-07.
PINNED_CMDLINE_TOOLS="24.0"

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$sdk" || ! -d "$sdk" ]]; then
  echo "error: ANDROID_HOME or ANDROID_SDK_ROOT must point at an Android SDK." >&2
  exit 2
fi

lint="$sdk/cmdline-tools/${PINNED_CMDLINE_TOOLS}/bin/lint"
if [[ ! -x "$lint" ]]; then
  echo "error: pinned Android lint CLI not found at $lint" >&2
  echo "Install cmdline-tools;${PINNED_CMDLINE_TOOLS} and set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 2
fi

settings="$root/settings.gradle"
if [[ ! -f "$settings" ]]; then
  echo "error: missing settings.gradle" >&2
  exit 2
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
modfile="$work/modules.txt"
manifest_dir="$work/manifest"
mkdir -p "$manifest_dir"

if ! python3 - "$root" "$settings" > "$modfile" << 'PY'
from __future__ import annotations

import re
import sys
from pathlib import Path

root = Path(sys.argv[1])
settings = Path(sys.argv[2])

def strip_comments(text: str) -> str:
    # Block comments first, then line comments, so a quoted // stays in
    # comments-only form that is good enough for include and plugin lines.
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    lines = []
    for line in text.splitlines():
        if "//" in line:
            line = line.split("//", 1)[0]
        lines.append(line)
    return "\n".join(lines)

body = strip_comments(settings.read_text(encoding="utf-8", errors="replace"))

includes: list[str] = []
for match in re.finditer(r"""\binclude\b\s*\(?\s*([^)\n]+)\)?""", body):
    for name in re.findall(r"""['"]:?([^'"]+)['"]""", match.group(1)):
        name = name.strip()
        if name and name not in includes:
            includes.append(name)

if not includes:
    print("error: settings.gradle declares no included modules", file=sys.stderr)
    sys.exit(2)

ANDROID = re.compile(r"com\.android\.(application|library|test|dynamic-feature)")
JAVA_LIB = re.compile(
    r"""(?:\bid\s*['"]java-library['"]|\bid\s*['"]java['"]"""
    r"""|apply\s+plugin\s*:\s*['"]java(?:-library)?['"]"""
    r"""|org\.jetbrains\.kotlin\.jvm)"""
)

java_libs: list[str] = []
for name in includes:
    gradle = root / name / "build.gradle"
    if not gradle.is_file():
        kts = root / name / "build.gradle.kts"
        if kts.is_file():
            gradle = kts
        else:
            print(
                f"error: settings.gradle includes :{name}, which has no "
                f"build.gradle and is not a known Android module",
                file=sys.stderr,
            )
            sys.exit(2)
    gtext = strip_comments(gradle.read_text(encoding="utf-8", errors="replace"))
    if ANDROID.search(gtext):
        continue
    if JAVA_LIB.search(gtext):
        java_libs.append(name)
        continue
    print(
        f"error: settings.gradle includes :{name}, which is neither a "
        f"java-library module nor a known Android module",
        file=sys.stderr,
    )
    sys.exit(2)

if not java_libs:
    print(
        "error: settings.gradle includes no java-library modules to lint",
        file=sys.stderr,
    )
    sys.exit(2)

for name in java_libs:
    print(name)
PY
then
  exit 2
fi

mapfile -t modules < "$modfile"
if [[ ${#modules[@]} -eq 0 ]]; then
  echo "error: settings.gradle produced no java-library modules to lint" >&2
  exit 2
fi

cat > "$manifest_dir/AndroidManifest.xml" << 'MANIFEST'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.samourai.sentinel.lintstub">
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="33"/>
</manifest>
MANIFEST

status=0
for mod in "${modules[@]}"; do
  src_dirs=()
  for d in "$root/$mod/src/main/java" "$root/$mod/src/main/kotlin"; do
    if [[ -d "$d" ]]; then
      src_dirs+=("$d")
    fi
  done
  if [[ ${#src_dirs[@]} -eq 0 ]]; then
    echo "error: missing sources for $mod under src/main/java or src/main/kotlin" >&2
    status=1
    continue
  fi

  need_java=0
  need_kotlin=0
  while IFS= read -r -d '' _; do
    need_java=1
    break
  done < <(find "${src_dirs[@]}" -type f -name '*.java' -print0 2>/dev/null)
  while IFS= read -r -d '' _; do
    need_kotlin=1
    break
  done < <(find "${src_dirs[@]}" -type f -name '*.kt' -print0 2>/dev/null)
  if [[ "$need_java" -eq 0 && "$need_kotlin" -eq 0 ]]; then
    echo "error: no .java or .kt sources found for $mod" >&2
    status=1
    continue
  fi

  # Fail when compiled classes are missing rather than running with degraded
  # type resolution. Third-party jars (guava, bcprov) are not on this
  # classpath; that is a known limit of this pass.
  class_dirs=()
  missing_classes=0
  if [[ "$need_java" -eq 1 ]]; then
    cp="$root/$mod/build/classes/java/main"
    if [[ ! -d "$cp" ]]; then
      echo "error: missing compiled classes for $mod at $cp" >&2
      echo "Run a compile (for example the Gradle NewApi lint step) before this pass." >&2
      missing_classes=1
    else
      class_dirs+=("$cp")
    fi
  fi
  if [[ "$need_kotlin" -eq 1 ]]; then
    cp="$root/$mod/build/classes/kotlin/main"
    if [[ ! -d "$cp" ]]; then
      echo "error: missing compiled classes for $mod at $cp" >&2
      echo "Run a compile (for example the Gradle NewApi lint step) before this pass." >&2
      missing_classes=1
    else
      class_dirs+=("$cp")
    fi
  fi
  if [[ "$missing_classes" -ne 0 ]]; then
    status=1
    continue
  fi

  args=(
    --check NewApi
    --fatal NewApi
    --exitcode
    --nowarn
    --sdk-home "$sdk"
    --compile-sdk-version 35
  )
  for src in "${src_dirs[@]}"; do
    args+=(--sources "$src")
  done
  if [[ -n "${JAVA_HOME:-}" && -d "$JAVA_HOME" ]]; then
    args+=(--jdk-home "$JAVA_HOME")
  fi
  for cp in "${class_dirs[@]}"; do
    args+=(--classpath "$cp")
  done
  echo "NewApi lint (java-library): $mod"
  if ! "$lint" "${args[@]}" "$manifest_dir"; then
    status=1
  fi
done
exit "$status"
