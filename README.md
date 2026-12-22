# Firmware Box
CI builds a static QEMU 10.0.2 (GPLv2, source: download.qemu.org, recipe: ci/engine.sh) and a test Linux guest (Alpine kernel + BusyBox), then packs both into the APK.

Boots kernels for the QEMU "virt" board. Phone vendor firmware does not boot. Console only.
