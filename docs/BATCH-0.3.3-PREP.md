# Batch 0.3.3 prep — no APK yet (2026-12-25)

Lock-in state: versionName 0.3.3 / versionCode 30 staged.
Single batch build only when parent/user says build; install
over 0.3.2, never uninstall first (world/cache/saves live in
app-private filesDir). Nothing published.

## In the batch (all local, phone-unverified)

- WifiLock HIGH_PERF + LOW_LATENCY with wake lock,
  CHANGE_WIFI_STATE (ServerService.kt, AndroidManifest.xml).
- Leaf cache sha256 gate, atomic Installer writes,
  Geyser/Floodgate weekly validated refresh (Installer.kt).
- Sleeping/claimPending = busy for world change
  (MainActivity.kt serverBusyForWorldChange).
- Save-slot zip open-check + atomic meta (SaveSlots.kt).
- CDS key without jar mtime (ServerEngine.kt).

- Bedrock off parks Leaf jars; Fabric seed; NeoForge/Pumpkin
  switch disabled/explained (Installer/ServerEngine/MainActivity).
- Playit per-port addresses/stale-clear/claim-redaction/log-tail/
  60s backoff/playitd-only fallback (ServerEngine/Installer/Models).
- UI live regions, descriptions, 13sp minimum hints, 48dp targets.
- Backup atomic .part + verified world/level.dat before publish;
  no session.lock/key.pem, no symlink escape from world folders.
- Import zip duplicate/deep entries rejected, space check /16 MB.
- Playit Connected only when agent online (claimed+offline =
  Reconnect, tap restarts agent); supervisor crash-loop cap
  10 unhealthy exits; generation captured inside lock.
- Players dialog Bedrock .Name whitelist copy + one-name
  validation; Bedrock phone/Windows copy; Easy guided card
  hidden after setup done (claimed + address).

## Compile-only check (no APK)

VM route (Java TCP blocked, offline local-maven, in-process):

```bash
cd ~/workspace/patatasmc-app
export JAVA_HOME=$PWD/.toolchain/jdk ANDROID_HOME=$PWD/.toolchain/android-sdk
export GRADLE_USER_HOME=$PWD/.toolchain/gradle-home
AVAIL=$(awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo)
export GRADLE_OPTS="-Xmx${AVAIL}M -Dfile.encoding=UTF-8"  # dynamic max
.toolchain/gradle-8.9/bin/gradle --no-daemon --offline \
  -I .toolchain/local-maven-init.gradle compileDebugKotlin --console=plain
```

Verified 2026-12-25: compileDebugKotlin BUILD SUCCESSFUL
(dynamic heap 679M, 1m57s, only deprecation warnings;
manifest extractNativeLibs warning pre-existing). No APK built.
Re-verified 2026-12-25 21:17 Athens after Geyser/Playit/UI
next-wave fixes: BUILD SUCCESSFUL, compileDebugKotlin
UP-TO-DATE (dynamic heap 1416M). package-apk.sh GRADLE_OPTS
now dynamic max MemAvailable (was fixed 1024m).
Re-verified 2026-12-25 ~22:30 Athens after usable wave
(Playit semantics/crash cap/whitelist/guided): real
compileDebugKotlin BUILD SUCCESSFUL 1m29s, dynamic heap
1429M, only pre-existing deprecation warnings. No APK.

Normal PC: `./gradlew :app:compileDebugKotlin`.
Full APK later: `.toolchain/package-apk.sh` (VM) or
`./gradlew assembleDebug` (normal PC), then copy to
`PatatasMC-0.3.3-debug.apk`, record size + sha256 in CHANGELOG.

## Phone gate (Huawei P Smart S, Kirin 710)

Baseline to beat/hold: Leaf 26.1.2 Done 81.9 s, TPS 20.0,
idle RAM 335 MB, Geyser ready.

- [ ] Install over 0.3.2: world/saves/cache/Java still there
- [ ] Start: cached Java + cached Leaf log lines, no downloads,
      same world/position/inventory, Done, TPS 20
- [ ] Stop: save-all flush, WifiLock released log line
- [ ] Start again: CDS using cached archive, no downloads
- [ ] Screen off 60 min running: WifiLock acquired log,
      Playit address joins from outside, TPS 20 on wake
- [ ] Create slot → change blocks → Stop → load slot → Start:
      reverted, before-load-slot backup exists
- [ ] Slot create/load while auto-sleep armed: blocked/busy,
      no wake-join race
- [ ] Airplane-mode Start after cache warm: boots offline
- [ ] Backup world now → share zip → restore it: same world,
      no .part left in backups list
- [ ] Import a duplicate-entry / oversized zip: rejected,
      live world untouched
- [ ] Outside Java + Bedrock join (still the public gate)
- [ ] Airplane mode + claimed: button Reconnect (not
      Connected); tap reconnects, same address
- [ ] Whitelist Bedrock .Name add works; name with space
      rejected with toast, no console command sent
- [ ] Easy after setup: guided card gone, Play+address fit

## Known open (not in this batch)

- JRE re-extract not staged; plugin data not in save slots;
  uninstall deletes app data (backup/export unresolved);
  sleeping holds wake+wifi locks (battery copy);
  targetSdk 28 / Play blockers unchanged. See
  REGRESSION-AUDIT-CACHE-SAVE-WAKE.md.
