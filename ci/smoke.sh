#!/usr/bin/env bash
# Runs ci/smoke/Smoke.java against a jar in an emulated container:
#   ci/smoke.sh <jar> <docker platform> <image>
# The image needs a JDK on PATH, or apt and openjdk-25 (there is no 32-bit x86 image with one).
set -euo pipefail

jar=$(realpath "$1")
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac --release 8 -Xlint:-options -cp "$jar" -d "$classes" "$(dirname "$0")/smoke/Smoke.java"
chmod 755 "$classes"

docker run --rm --platform "$2" -v "$jar:/smoke/zstd.jar:ro" -v "$classes:/smoke/classes:ro" "$3" sh -ec '
    command -v java > /dev/null || { apt-get update -qq; apt-get install -qq -y openjdk-25-jdk-headless > /dev/null; }
    java -cp /smoke/zstd.jar:/smoke/classes Smoke
    # the JNI path, on JVMs that would otherwise use FFM
    java -Djdk.util.jar.enableMultiRelease=false -cp /smoke/zstd.jar:/smoke/classes Smoke
'
