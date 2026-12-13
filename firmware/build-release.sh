#!/usr/bin/env bash
# Build one ESP32-C3 app for both the USB image and the Android OTA assets.
set -euo pipefail
cd "$(dirname "$0")"

env_name=esp32c3_sx1278_ble
build=".pio/build/$env_name"
packages="${PLATFORMIO_PACKAGES_DIR:-${PLATFORMIO_CORE_DIR:-$HOME/.platformio}/packages}"
assets=../android/codec2talkie/src/main/assets
full=loracar-esp32c3-sx1278-full.bin

pio run -e "$env_name"
mkdir -p dist "$assets"
python "$packages/tool-esptoolpy/esptool.py" --chip esp32c3 merge_bin -o "dist/$full" \
    --flash_mode keep --flash_freq keep --flash_size keep \
    0x0 "$build/bootloader.bin" \
    0x8000 "$build/partitions.bin" \
    0xe000 "$packages/framework-arduinoespressif32/tools/partitions/boot_app0.bin" \
    0x10000 "$build/firmware.bin"

cp "$build/firmware.bin" dist/firmware.bin
cmp -i 65536:0 "dist/$full" dist/firmware.bin
(cd dist && sha256sum "$full" firmware.bin > SHA256SUMS && sha256sum -c SHA256SUMS)
cp dist/firmware.bin "$assets/firmware.bin"
sha256sum dist/firmware.bin | cut -d ' ' -f1 > "$assets/firmware.sha256"
