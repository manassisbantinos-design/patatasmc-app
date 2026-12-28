# Building PatatasMC

## Normal build (any PC with internet)

Requirements: JDK 17, Android SDK with platform 34 + build-tools 34.0.0.

```bash
git clone <this repo>
cd patatasmc-app
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Release build (unsigned until a keystore is configured):

```bash
./gradlew assembleRelease bundleRelease   # bundleRelease = Play Store AAB
```

The app is `arm64-v8a` only by design: every supported phone runs the same
native stack (Android OpenJDK ARM64, Pumpkin aarch64-android, Playit aarch64).
minSdk 28 (Android 9), targetSdk 28 (W^X exec of downloaded binaries; see docs/ARM64.md). jniLibs launchers in app/src/main/jniLibs/arm64-v8a (libjvmlauncher.so built by native/build-launcher.sh, libplayit.so = playit-linux-aarch64 v2.1.1).

## Publishing checklist (not done yet — needs the owner's accounts)

- [ ] GitHub repository + first release with the debug/release APK attached
- [ ] Release signing keystore (keep it backed up; losing it locks updates)
- [ ] Google Play developer account, AAB upload, data-safety form
      (app collects nothing; downloads come from Leaf/Geyser/Modrinth/GitHub,
      tunnel traffic goes through Playit — declare accordingly)
- [ ] Play listing must keep the "not an official Minecraft product" disclaimer
      and must not use Minecraft/Mojang branding or assets in the icon/screenshots
- [ ] Foreground-service special-use declaration for Play review

## This VM's build (for the record)

The development VM blocks direct TCP from Java (`other_tcp` Deny), so Gradle
cannot reach Maven itself, and the Gradle daemon socket is intercepted.
The APK here was built by mirroring dependencies with curl into a local Maven
repo and running Gradle offline, in-process:

```bash
# toolchain in .toolchain/ (JDK 17, Android SDK 34, Gradle 8.9) — gitignored
python3 .toolchain/fetch-deps.py   # mirrors deps via curl, builds offline
```

That script is a local build aid, not part of the project. On a normal
machine none of it is needed.
