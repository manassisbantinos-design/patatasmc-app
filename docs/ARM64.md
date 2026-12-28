# Native ARM64 (ARMv8) — runtime choice and tuning

Everything PatatasMC runs is **native ARM64**. No x86, no emulation, no
translation layer:

| Piece | Binary | Why |
|---|---|---|
| Leaf (Java) | Android OpenJDK 21/25, `arm64-v8a`, built for Android **bionic** (AngelAuraMC/Amethyst builds) | Only Java builds that run directly inside an Android app |
| Pumpkin (Rust) | Official `pumpkin-aarch64-android` | Native Rust, no JVM at all, ~100 MB idle |
| Playit tunnel | Linux `aarch64` static-musl agent | No official Android build; static binary is what Termux users run |
| This app | Kotlin, `arm64-v8a` only | One ABI, smaller APK, no 32-bit compromises |

## GraalVM or Amazon Corretto? (evaluated 2026-12-24)

The Honor 8X Termux server used Amazon Corretto, and GraalVM was the other
candidate. Both are excellent **on Linux**. Neither ships an Android build:

- **Amazon Corretto 21/25 ARM64** targets RPM/Debian Linux with **glibc 2.17+**
  (and Alpine/musl). Android uses **bionic**, not glibc, so the Corretto
  `java` binary cannot start directly from an Android app — it only worked on
  the Honor because Termux/proot provided a glibc Linux userland. Licence is
  fine (GPL-2.0 + Classpath Exception, free redistribution), compatibility is
  the blocker.
- **GraalVM ARM64** likewise targets Linux AArch64 with glibc 2.17+. Its
  Native Image can cross-compile *your own* code for Android AArch64, but
  Leaf is a huge dynamic plugin server (reflection, classloaders, runtime
  plugin jars) — exactly what Native Image cannot take as-is. GraalVM CE is
  GPL-2.0+CE; Oracle GraalVM has its own licence terms. Either way there is
  no Android JVM build to download.

**Chosen:** Android OpenJDK (the PojavLauncher/Amethyst lineage), GPL-2.0+CE,
native ARM64 HotSpot with C2 JIT compiled for ARMv8. That is the same class
of runtime Corretto is — OpenJDK HotSpot — just built for Android's libc.
If a future Corretto/GraalVM Android build appears, swapping is one URL in
`Installer.ensureJava`.

## JVM tuning applied (Leaf)

Scaled by the RAM/core sliders in the GUI (`Arm64Tuning.jvmFlags`):

- `-Xms = -Xmx` (no heap resizing pauses), G1GC, `MaxGCPauseMillis=100`
- `ActiveProcessorCount`, `ParallelGCThreads`, `ConcGCThreads` follow the
  core slider, so big.LITTLE phones are not oversubscribed and the UI/Android
  keep CPU headroom
- String deduplication (cheap RAM saving on a phone)
- Java 25 only: `-XX:+UseCompactObjectHeaders` (object header
  12 → 8 bytes). The flag does not exist on Java 21 and an
  unrecognized VM option kills the JVM, so it is gated on the
  installed runtime version; on 25 the deprecated
  `UseCompressedClassPointers` is dropped (default/implied)
- `-XX:+UseAES` when `/proc/cpuinfo` reports AES (product flag,
  HotSpot hardware-checks it). `UseAESIntrinsics` is deliberately
  never passed: it is a diagnostic flag, boot-fatal without
  `UnlockDiagnosticVMOptions`, and HotSpot enables AES intrinsics
  itself
- `G1PeriodicGCInterval=120000` (2 min idle GC returns heap to
  Android); 15000 was rejected — a periodic GC every 15 s is
  wakeups/heat on a phone with no measured gain
- `ContendedPaddingWidth` left at the HotSpot default 128:
  64 would only shrink padding on JDK-internal `@Contended`
  counters (KBs) while risking false sharing on ARM cores with
  128-byte effective cache lines / adjacent-line prefetch
- At ≥2 GB heap: Aikar-style G1 sizing (`G1NewSizePercent=30`,
  `G1HeapRegionSize=8M`, `InitiatingHeapOccupancyPercent=15`, …)
- Deliberately **no** `AlwaysPreTouch`: forcing the whole heap resident
  fights Android's low-memory killer on 4–6 GB phones
- RAM slider is capped by real free memory minus an Android reserve
  (max(1 GB, 25% of total)), so the server can never take max-max RAM

Server defaults are phone-sized too: view-distance 6, simulation-distance 4,
max-players 20. Raise them in `server.properties` on stronger phones.

## Pumpkin tuning

Native Rust binary; worker pools capped at the core slider via
`TOKIO_WORKER_THREADS` and `RAYON_NUM_THREADS`. No heap to tune; idle RAM is
roughly an order of magnitude below Leaf. Trade-off: pre-1.0 vanilla parity,
Bedrock still WIP, no Bukkit plugins (its own WASM plugins via ppm later).

## Per-device guidance

- **4 GB phone:** Leaf 1.21.11, 1.5–2 GB heap, 4 cores, view-distance 4–6,
  or Pumpkin if RAM is the limit.
- **6 GB (Honor 8X class):** Leaf 1.21.11, 2–2.5 GB heap, 4–6 cores.
  Leaf 26.x/Java 25 works but is heavier; 1.21.11 is the sweet spot.
- **8 GB+ flagship:** 3–4 GB heap, 6–8 cores, view-distance 8–10.
- Always charging, Wi-Fi, case off if it gets hot: sustained all-core load
  throttles ARM SoCs, and throttling — not RAM — is the usual TPS killer.

## W^X: why downloaded binaries would not start (fixed 0.1.4)

Real-phone test 2026-12-24 (Android 10): JRE/server/Geyser downloaded
fine, then `Permission denied` exec'ing `jre25/bin/java` and Playit
`unexpected e_type: 2` in linker64. Android 10+ W^X: an app targeting
SDK 29+ cannot execve() files in its writable data folder, and
linker64 only loads PIE (ET_DYN) binaries — Playit is static ET_EXEC,
and bin/java re-execs itself, so the linker64 route cannot work.

Layered fix: jniLibs launchers extracted to nativeLibraryDir (the one
executable app location) — `libjvmlauncher.so` dlopen()s the JRE's
libjli.so and calls JLI_Launch in-process (PojavLauncher/Amethyst
route), `libplayit.so` is the bundled Playit agent — plus
targetSdk 28 (Termux route) keeping direct exec of downloaded
Java/Pumpkin working for sideload/GitHub. Honest limit: Play Store
requires a recent targetSdk, so a Play build must rely on the
launcher route alone and Pumpkin (225 MB downloaded binary) would
need bundling or a Rust-in-process redesign there.
