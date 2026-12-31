# Real-device test checklist

First target: **Honor 8X (6 GB RAM, Kirin 710, ARM64)** — the same phone that
already runs PatatasMC under Termux, so we know the hardware can do it.
Nothing below is claimed working until it is ticked on hardware.

## Install & first start

- [ ] APK installs (allow unknown apps), opens, device card shows ARM64 + RAM
- [ ] RAM slider max equals ALL free RAM shown (max-max); warning appears above recommended
- [ ] EULA dialog appears once; declining does not start anything
- [ ] Notification permission + battery-optimisation prompts appear
- [ ] First start on Leaf 26.3 uses bundled Patatas Java 25 ARM64 (log says bundled, no Java download); Java 21 is fetched only for 1.21.x
- [ ] **Downloaded `java` binary actually launches** (Android 10+ W^X rule:
      apps may not exec from their data folder; we launch via
      `/system/bin/linker64` with direct exec as fallback — verify which path
      the Honor takes, and check logcat/SELinux denials if both fail)
- [ ] Leaf boots to `Done (...)! For help, type "help"`; note boot time + TPS/MSPT
- [ ] Geyser + Floodgate load, Bedrock port 19132 listening

## Joining

- [ ] Java client joins via LAN address `192.168.x.x:25565`
- [ ] Bedrock phone joins via LAN `192.168.x.x:19132` (Floodgate, no Java account)
- [ ] Playit agent starts, claim link appears, claim completes in browser
- [ ] Playit Java tunnel created to 127.0.0.1:25565, outside friend joins via `*.playit.gg`
- [ ] Playit UDP tunnel to 19132, Bedrock friend joins from outside
- [ ] Copy-address button copies the tunnel address once known

## Lifecycle

- [ ] Stop button saves world and stops cleanly; restart keeps world/settings
- [ ] App in background / screen off 30 min: server stays up (foreground service + wake lock)
- [ ] Notification Stop action works
- [ ] Console command (`say hello`, `tps`) reaches the server
- [ ] Plugins: select ViaVersion + LuckPerms, restart, both load
- [ ] Pumpkin engine: downloads (~225 MB), boots, Java client joins; note Bedrock state
- [ ] Leaf 26.x + Java 25 path boots (heavier; watch RAM on 6 GB)
- [ ] Phone temperature / battery drain after 1 h with 2–3 players, charging

## Cache / save slots / wake lock (0.3.x regression pass)

Full audit: docs/REGRESSION-AUDIT-CACHE-SAVE-WAKE.md (2026-12-25).
WifiLock implemented 2026-12-25 (HIGH_PERF+LOW_LATENCY with wake
lock, phone test pending). Top suspects: auto-sleep not
counted as busy for save-slot ops, Leaf cache-hit ignores sha256.

- [ ] Start → Done → Stop → Start: cached Java + cached Leaf log
      lines, no downloads, same world/position/inventory
- [ ] Airplane-mode Start after first download boots from cache
- [ ] MC version switch away and back: switch-back needs no download
- [ ] Save slot create → change world → load slot: world reverted,
      `backups/before-load-slot-*.zip` exists
- [ ] Screen off 60 min running: TPS 20 on wake, outside join via
      Playit still works, wake-lock + WifiLock acquired/released log lines sane
- [ ] Install-over APK update keeps world, saves and cache

## Known risks / open questions

1. **Exec of downloaded binaries (biggest risk).** If linker64 launch is
   blocked on the Honor, the fix is a small JNI launcher that loads
   `libjvm.so` in-process (the PojavLauncher/Amethyst approach) and/or
   shipping Playit/Pumpkin as `jniLibs` `.so` files. That is the Play Store
   route anyway; the MVP tries the simple route first and logs clearly.
2. **Playit agent on Android** has no official build. The Linux aarch64
   static-musl binary is what Termux users run; verify it execs and claims.
   Fallbacks: router port-forward (documented in app log) or a future
   own-tunnel. Free Playit addresses are random but stable per agent.
3. **OEM battery killers** (Huawei/Honor especially) may kill the foreground
   service despite exemptions. Document per-OEM settings if seen.
4. **Pumpkin** is pre-1.0: vanilla mechanics incomplete, Bedrock WIP, world
   format may change. Labelled experimental in the UI; Leaf is the default.
5. **Geyser config seeding**: we pre-write only `bedrock.port` and
   `remote.auth-type: floodgate`. Verify current Geyser keeps/merges it.
   Full audit + Bedrock phone matrix: docs/GEYSER-BEDROCK-AUDIT.md
   (2026-12-25): toggle-off removal, Fabric seed, Playit UDP tunnel.
