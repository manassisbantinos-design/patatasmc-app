# Third-party notices

PatatasMC itself is GPL-3.0 (see [LICENSE](LICENSE)). The APK bundles a
few prebuilt native binaries in `app/src/main/jniLibs/arm64-v8a/`; they
stay under their own licences:

| Binary | Project | Licence |
|---|---|---|
| `libplayit.so`, `libplayitcli.so` | Playit agent / CLI (playit-cloud GitHub releases) | BSD-2-Clause |
| `libjnidispatch.so` | JNA 5.18.1 (official AAR, bionic arm64) | Apache-2.0 or LGPL-2.1-or-later (dual) |
| `libc++_shared.so` | LLVM libc++ (Android NDK) | Apache-2.0 with LLVM exception |
| `libjvmlauncher.so` | PatatasMC's own launcher, source in `native/` | GPL-3.0 |

Full licence texts are available from each upstream project.

Everything else (Leaf server jar, Android OpenJDK, Geyser/Floodgate,
Pumpkin, plugins) is **not** bundled or redistributed here: the app
downloads it at runtime from each project's official source. See the
table in [README.md](README.md#how-it-works).

PatatasMC is not an official Minecraft product. Not approved by or
associated with Mojang or Microsoft.
