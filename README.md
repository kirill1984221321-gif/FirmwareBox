# Firmware Box
CI builds a static QEMU 10.0.2 (GPLv2, source: download.qemu.org, recipe: ci/engine.sh) and a test Linux guest (Alpine kernel + BusyBox), then packs both into the APK.

Boots kernels for the QEMU "virt" board. Phone vendor firmware does not boot. Console only.

UML backend (used when the firmware is a .tar.gz rootfs or .ext4 image): prebuilt kernel, umnet and passt from
https://github.com/zalexdev/linux-um-arm64 (kernel GPLv2, passt GPL-2.0+/BSD), pinned in ci/uml.sh.
