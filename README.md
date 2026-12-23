# Firmware Box
CI builds a static QEMU 10.0.2 (GPLv2, source: download.qemu.org, recipe: ci/engine.sh) and a test Linux guest (Alpine kernel + BusyBox), then packs both into the APK.

Boots kernels for the QEMU "virt" board. Phone vendor firmware does not boot. Console only.

UML backend (used when the firmware is a .tar.gz rootfs or .ext4 image): prebuilt kernel, umnet and passt from
https://github.com/zalexdev/linux-um-arm64 (kernel GPLv2, passt GPL-2.0+/BSD), pinned in ci/uml.sh.

32-bit (armeabi-v7a): QEMU only, guest RAM capped at 512 MB. UML is arm64 only.
32-bit engine is QEMU 9.2.4: 10.x dropped 64-bit guests on 32-bit hosts.

The APK also contains AEmulator Plus v0.0.0.3.23 (GPL-3.0, https://github.com/somerandomusernam2/AEmulator-Plus), merged at build time by ci/merge.py. The combined APK is distributed under GPL-3.0.
