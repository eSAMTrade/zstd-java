#!/usr/bin/env bash
# Cross compiles the FreeBSD native libraries with clang against the headers and libraries of a
# FreeBSD release. Needs clang, lld, curl and a JDK.
set -euo pipefail

release=${FREEBSD_RELEASE:-14.4}
declare -A target=([amd64]=x86_64 [i386]=i386)

for arch in amd64 i386; do
    sysroot=$(mktemp -d)
    curl -fsSL "https://download.freebsd.org/releases/$arch/$release-RELEASE/base.txz" |
        tar -xJ -C "$sysroot" ./usr/include ./usr/lib ./lib
    CC="clang --target=${target[$arch]}-unknown-freebsd$release --sysroot=$sysroot -fuse-ld=lld" \
        ./gradlew --no-daemon :jvm:compileNative -PtargetOs=freebsd -PtargetArch="$arch"
    rm -rf "$sysroot"
done
