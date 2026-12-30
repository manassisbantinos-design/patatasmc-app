# ARM32 (armeabi-v7a) support

Requested 2026-12-29/30: phones with a 64-bit CPU locked to a
32-bit OS (`Build.SUPPORTED_ABIS` = armeabi-v7a, no arm64-v8a).

## What works in code (0.3.6, phone-unverified)

- APK `abiFilters = arm64-v8a + armeabi-v7a` (universal APK;
  ARM32 phones also download the bundled ARM64 JRE asset they
  never use, ~38 MB — ABI splits are a later optimisation).
- `Installer.isArm32Only()` gate: Leaf/Fabric/NeoForge allowed,
  Pumpkin blocked with a clear message (no ARM32 Pumpkin build).
- Java download is arch-aware: ARM32 picks an
  arm32/armeabi/armv7 tarball (never arm64/aarch64), Patatas
  repo first, stock AngelAuraMC Android OpenJDK fallback.
  Bundled Patatas Java 25 is ARM64-only and is skipped on ARM32.
- Heap capped at 1536 MB (slider, Easy, recommended, and at
  start) — 32-bit address space.
- JVM flags: no LP64-only flags on ARM32 (compressed oops /
  class pointers / compact object headers), no ZGC (aarch64/
  x86_64 only), no aarch64 HotSpot feature flags
  (UseLSE/UseSVE/UseCRC32/UseSIMDForMemoryOps).
- Native: `libjvmlauncher.so` built for armeabi-v7a from the
  same `native/jvm_launcher.c` (ARM32 `_start`), plus ARM32
  `libc++_shared.so` / `libjnidispatch.so`. Playit linux-armv7
  is glibc-dynamic (interp /lib/ld-linux-armhf.so.3) and cannot
  run on Android bionic, so ARM32 has no Playit tunnel yet:
  LAN/port-forward only, with a clear in-app message. Binaries are committed as `.b64` text under
  `app/src/main/jniLibs-b64/` (push path is UTF-8-only) and
  decoded into `jniLibs/` by the `decodeJniLibsB64` Gradle task.
- Launch routes use `/system/bin/linker` + `/system/lib` on
  ARM32 instead of the 64-bit variants.

## Java32 build

OpenJDK 25 still has an ARM32 HotSpot port (only 32-bit x86
was removed, JEP 503). `patatas-java` CI gains a
`build-jre25-arm32` job using the recipe's
`ci_build_arch_aarch32.sh`; artifact
`patatas-java-jre25-arm32-unmodified`. Until that job is green
and a release is published (owner approval), ARM32 phones use
stock Android OpenJDK ARM32 if upstream publishes one for the
requested Java version, and fail with a clear message if not.

## Honest limits

- Not phone-tested: no ARM32 device in hand. Boot, Done/TPS/RAM
  and Playit claim on ARM32 are unverified.
- Minecraft 26.x/1.21.x servers are heavy for a 1.5 GB heap;
  expect small view distance, few players, no big plugins.
- Geyser/Bedrock and plugin native libraries may lack ARM32
  builds; Java-only join is the safe baseline.
- No proven gain claims; this is compatibility, not speed.
