#!/usr/bin/env bash
# Builds the baktraq firmware.
#
# It fetches xiaozhi-esp32 (MIT) at the commit our patch was made for, applies patches/upstream.patch,
# adds the files in src/ and components/, and compiles with Espressif's Docker image.
# Needs: git, Docker, about 6 GB of disk, and 10 to 30 minutes the first time.
#
#   ./build.sh           the firmware people install
#   ./build.sh test      the same, plus a serial console for testing without pressing buttons
set -euo pipefail

UPSTREAM=https://github.com/78/xiaozhi-esp32
COMMIT=c435f99a88066029ec2dbd2d758c8cc9d051565b
IMAGE=espressif/idf:release-v6.1

here="$(cd "$(dirname "$0")" && pwd)"
work="${BAKTRAQ_WORK:-$here/work}"
variant="${1:-release}"
defaults="sdkconfig.defaults;sdkconfig.defaults.esp32s3;sdkconfig.defaults.baktraq"
build="build-baktraq"
case "$variant" in
    release) ;;
    test) defaults="$defaults;sdkconfig.defaults.baktraq-test"; build="build-baktraq-test" ;;
    *) echo "usage: build.sh [test]"; exit 2 ;;
esac

if [ ! -d "$work/.git" ]; then
    git init -q "$work"
    git -C "$work" remote add origin "$UPSTREAM"
fi
echo "Fetching xiaozhi-esp32 at ${COMMIT:0:7} ..."
git -C "$work" fetch -q --depth 1 origin "$COMMIT"
git -C "$work" checkout -q -f FETCH_HEAD
git -C "$work" clean -qfd -- main
rm -f "$work/main/assets/lang_config.h"   # the list of sounds: made again by the build, so that new sounds are in it
git -C "$work" apply "$here/patches/upstream.patch"
cp -r "$here/src/." "$work/"
rm -rf "$work/baktraq-components"
mkdir -p "$work/baktraq-components"
cp -r "$here/components/esp-wifi-connect" "$work/baktraq-components/"

echo "Compiling ($variant) ..."
docker run --rm -v "$work":/project -w /project -e HOME=/tmp "$IMAGE" \
    idf.py -B "$build" -DSDKCONFIG="sdkconfig.baktraq-$variant" "-DSDKCONFIG_DEFAULTS=$defaults" -DIDF_TARGET=esp32s3 build

echo
echo "Built: $work/$build"
echo "Pack it for the flasher:"
echo "  python ../flasher/baktraq_flash.py make-bundle \"$work/$build\" baktraq-firmware.zip --version <version>"
