# Unreleased

## ARMv8.0 / Bionic Proton

- Add a Bionic NDK build of LSE-Emu to the versioned DroidDeck-Bionic runtime pack.
- Gate the Bionic preload and its `LSE_EMU*` defaults on the absence of the CPU `atomics` feature; preserve user overrides through the existing shared/per-game environment configuration.
- Add an AArch64 ELF/PE LSE-instruction scanner and QEMU regression coverage for Cortex-A53 and Cortex-A57, including a test-only simulated patch-syscall failure to verify trap fallback.
- Record SM6115 / Snapdragon 662 with Adreno 610v1 as experimental, not yet device-validated.

## Not claimed by this development update

- Wine/Proton, wineserver, services.exe, winedevice.exe or DELTARUNE startup on the physical SM6115 device.
- A source-built ARMv8-A Proton/FEX WCP or a new build-time compatibility tool.
- Steam UI performance improvements or instrumentation.
- An Adreno 610 Vulkan profile, DXVK/VKD3D version choice, or driver change.

Device verification is still required. The QEMU tests do not model Android 16 SELinux, app seccomp, KGSL, or Wine/FEX signal-handler interactions.
