#!/bin/sh
# Gradle launcher for this project.
# Downloads Gradle 8.9 into the Gradle user home on first use, then runs it.
# Needs curl or wget, plus unzip.
set -e

GRADLE_VERSION=8.9
GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
DIST_DIR="$GRADLE_USER_HOME/hdr-lut-camera-gradle"
GRADLE_BIN="$DIST_DIR/gradle-$GRADLE_VERSION/bin/gradle"
URL="https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"

if [ ! -x "$GRADLE_BIN" ]; then
    mkdir -p "$DIST_DIR"
    ZIP="$DIST_DIR/gradle-$GRADLE_VERSION-bin.zip"
    echo "Downloading Gradle $GRADLE_VERSION into $DIST_DIR ..."
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL -o "$ZIP" "$URL"
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$ZIP" "$URL"
    else
        echo "ERROR: curl or wget is needed to download Gradle $GRADLE_VERSION." >&2
        exit 1
    fi
    if command -v unzip >/dev/null 2>&1; then
        unzip -q -o "$ZIP" -d "$DIST_DIR"
    else
        echo "ERROR: unzip is needed to unpack Gradle $GRADLE_VERSION." >&2
        exit 1
    fi
    rm -f "$ZIP"
fi

exec "$GRADLE_BIN" "$@"
