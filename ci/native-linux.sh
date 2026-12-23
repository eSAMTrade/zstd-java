#!/usr/bin/env bash
# Builds the Linux native libraries for the given os.arch values with Debian cross compilers.
# Meant for a throwaway container, whose glibc becomes the oldest one the libraries run on:
#   docker run --rm -v "$PWD:/work" -w /work ubuntu:20.04 ci/native-linux.sh amd64 arm
set -euo pipefail

declare -A triplet=(
    [amd64]=x86_64-linux-gnu [i386]=i686-linux-gnu [aarch64]=aarch64-linux-gnu
    [arm]=arm-linux-gnueabihf [ppc64]=powerpc64-linux-gnu [ppc64le]=powerpc64le-linux-gnu
    [s390x]=s390x-linux-gnu [riscv64]=riscv64-linux-gnu [loongarch64]=loongarch64-linux-gnu
)
declare -A cflags=([arm]="-marm -march=armv6kz+fp" [s390x]="-march=z196")

packages=(openjdk-17-jdk-headless)
for arch in "$@"; do
    if [[ $arch == amd64 ]]; then
        packages+=(gcc libc6-dev)
    elif [[ $arch == loongarch64 ]]; then
        packages+=(gcc-14-loongarch64-linux-gnu libc6-dev-loong64-cross)
    else
        packages+=("gcc-${triplet[$arch]//_/-}" "libc6-dev-${arch/#arm/armhf}-cross")
    fi
done
# Debian package names differ from os.arch for some architectures
packages=("${packages[@]/libc6-dev-aarch64-cross/libc6-dev-arm64-cross}")
packages=("${packages[@]/libc6-dev-ppc64le-cross/libc6-dev-ppc64el-cross}")

export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -qq -y --no-install-recommends ca-certificates-java "${packages[@]}" > /dev/null

for arch in "$@"; do
    compiler=${triplet[$arch]}-gcc
    [[ $arch == amd64 ]] && compiler=gcc
    [[ $arch == loongarch64 ]] && compiler+=-14
    CC="$compiler ${cflags[$arch]:-}" ./gradlew --no-daemon :jvm:compileNative -PtargetOs=linux -PtargetArch="$arch"
done
