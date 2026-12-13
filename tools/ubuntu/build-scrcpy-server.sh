#!/bin/bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
sdk=${ANDROID_HOME:?Android SDK required}
out=$(realpath -m "${1:?output server jar}")
tools=$sdk/build-tools/35.0.0
platform=$sdk/platforms/android-36
version=3.3.4
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

curl -fsSL --retry 3 --proto '=https' -o "$work/source.tar.gz" \
  "https://codeload.github.com/Genymobile/scrcpy/tar.gz/refs/tags/v$version"
echo "03b72d1f71ca7783cff2995ca7cd8c67b9b75038a3cc35e443a1913e951b49dd  $work/source.tar.gz" | sha256sum -c -
tar xzf "$work/source.tar.gz" -C "$work" --strip-components=1
git -C "$work" apply "$here/patches/scrcpy-display-focus.patch"
git -C "$work" apply "$here/patches/scrcpy-shortcut-exit.patch"
src=$work/server/src/main
mkdir -p "$work/generated/com/genymobile/scrcpy" "$work/classes" "$(dirname "$out")"
for file in "$src"/aidl/android/*/*.aidl; do
    "${DROIDDECK_AIDL:-$tools/aidl}" -I"$src/aidl" -p"$platform/framework.aidl" -o"$work/generated" "$file"
done
cat > "$work/generated/com/genymobile/scrcpy/BuildConfig.java" <<JAVA
package com.genymobile.scrcpy;
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String VERSION_NAME = "$version";
}
JAVA
# javac splits an @file on whitespace, so list the sources relative to $work, which may contain spaces.
(cd "$work" && find server/src/main/java generated -name '*.java' > sources &&
    javac --release 8 -encoding UTF-8 -classpath "$platform/android.jar" -d classes @sources)
jar cf "$work/server.jar" -C "$work/classes" .
java -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 21 \
  --lib "$platform/android.jar" --output "$out" "$work/server.jar"
