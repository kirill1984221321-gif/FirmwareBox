# Firmware Box
Build: push to GitHub and download the APK from Actions, or open in Android Studio. Not yet compiled or tested.

Engine (required to boot): put an Android arm64 build of qemu-system-aarch64 at
app/src/main/jniLibs/arm64-v8a/libqemu.so. It needs vvfat support, 16 KB page alignment,
and must be static or have its dependency .so files beside it.

Boots: a Linux/Android kernel that supports the QEMU "virt" board, plus optional ramdisk and raw images.
Does not boot: most phone vendor firmware (tied to its own hardware).
Display is the serial console. No graphics, touch or guest audio yet.
