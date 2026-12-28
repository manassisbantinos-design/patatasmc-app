# Regression audit — cache / save slots / wake lock (2026-12-25, Batch H)

Local code audit only. No APK built, nothing published, no push
(this folder is not a git checkout). Line refs are to the 0.3.2 tree.
Phone-verified state carried in: Leaf 26.1.2 Done 81.9 s, TPS 20.0,
idle RAM 335 MB (2026-12-25). Cache-hit / save-load / screen-off
behaviour below is **code-read, not phone-proven**, unless stated.

## Verdict summary

| Area | State | Worst risk |
|---|---|---|
| Download cache | Strong: checksum-gated, `.part` resume, per-version indexes | Leaf sha256 cache check implemented 2026-12-25 |
| World / save slots | Strong: WorldStore pin, backup-before-load, rollback, stopped-only UI | sleeping/claimPending counted busy 2026-12-25 |
| Wake lock | Correct lifecycle, 6 h renewal vs 12 h timeout | WifiLock implemented 2026-12-25 (HIGH_PERF + LOW_LATENCY, held with wake lock) — phone screen-off test pending |

## 1. Cache (Installer.kt, Net.kt, ServerEngine CDS)

### What is solid
- Everything lives in `filesDir/patatasmc/` (`Paths`, Models.kt:219-239),
  so install-over APK updates keep Java/Leaf/plugins/world/saves.
  Uninstall still deletes it (known, unresolved — backup/export needed).
- `Net.download` (Net.kt:82-140): per-destination lock, cache hit only
  when a checksum proves byte-identity, `.part` resume, oversize `.part`
  discarded, no-checksum downloads never Range-append onto a stale
  `.part`, storage pre-check with a clear error.
- Java: cached JRE reused with no network if `bin/java` + `libjvm.so` +
  `libjava.so` present (Installer.kt:33-45); saved `.tar.xz` re-extracts
  offline, validated against marker name+size+sha256 (87-117).
- Leaf: per-MC-version cache index `downloads/leaf/index.txt`;
  switching version archives the outgoing jar (rename) instead of
  overwriting, switch-back is offline (176-302). Offline reuse only
  when the marker proves the jar is the requested MC version — the old
  "run whatever jar is there" bug is fixed (245-258).
- Plugins/mods: per slug+MC+loader cache, sha512-verified live and
  cached jars, deselect keeps the saved copy (336-~700).
- AppCDS archive keyed by engine+MC+Java+jar name/size/mtime, kept
  only after a Done boot, `-Xshare:auto` falls back safely, folder
  capped at 4 archives (ServerEngine.kt:733-800).

### Regression risks / fixes for next batch
1. **Leaf cache-hit ignores sha256.** Marker/index store sha256
   (`mcVersion|fileName|size|sha256`) but both cache-hit branches
   (Installer.kt:217-227 live jar, 230-240 archived jar) check only
   `isValidJar` + size. A same-size corrupt jar (bit-rot, bad copy)
   boots and fails weirdly instead of re-downloading. Fix: hash when
   sha256 present (jar is ~50-60 MB, hash is <1 s on Kirin 710);
   on mismatch fall through to the API/download path.
2. **Marker/index writes are not atomic.** `.leaf-build`, `index.txt`,
   `.patatasmc-java` use plain `writeText` (Installer.kt:78, 199, 236,
   264, 302). Kill/power-loss mid-write truncates the marker → next
   start needs network to re-validate, breaking the offline promise.
   Fix: route through existing `AtomicFiles.writeText`.
3. **Geyser/Floodgate cached forever.** `ensureBedrock` (310-334)
   reuses any manifest-valid jar, no version/hash — a stale Geyser
   silently stays after MC updates until manually deleted. Fix:
   store build id/hash marker like Leaf, or age-check (e.g. re-check
   API weekly, keep cache on failure).
4. **JRE re-extract is not staged.** `extractTarXz` writes over the
   live runtime dir; an interrupted extract leaves a mixed runtime
   that the presence check (bin/java+libjvm+libjava) may accept.
   Legacy archive pick by filename `-<version>` match (107-117) can
   also grab the wrong archive. Fix: extract to `jre<N>.staging`,
   verify, rename; drop the loose filename fallback or require the
   marker.
5. **CDS key includes jar mtime** (ServerEngine.kt:772-775): copying
   the same Leaf jar back from cache changes mtime → CDS rebuilt
   once. Harmless, one slower boot; drop mtime, keep size+name
   (or hash prefix) if it ever annoys.

## 2. World persistence + save slots (SaveSlots.kt, WorldImport.kt, MainActivity.kt)

### What is solid
- `WorldStore.resolveLevelName` (SaveSlots.kt:77-108): existing world
  always wins over a stale/blank `level-name`; never renames/moves/
  deletes a world folder; Paper `_nether`/`_the_end` not mistaken
  for standalone worlds; path-traversal level names rejected.
- Slot create: stopped-only (UI re-checks at dialog, prompt and
  confirm — MainActivity.kt:1645, 1690, 1780), `session.lock`
  excluded, zip written to `save.zip.tmp` then renamed, failure
  deletes the partial slot folder (SaveSlots.kt:190-261).
- Slot load: config staged first with canonical-path traversal
  check, current world backed up (`before-load-slot-*.zip`) and
  rolled back on failure via `WorldImporter.install`, pre-load
  config kept in `backups/config-backups/pre-slot-*`, `level-name`
  pinned to `world` (310-388). Delete is canonical-path confined
  to the saves folder; rename/delete confirm in UI.
- Stop path protects the save: `save-all flush` then `stop`,
  20 s graceful + 10 s SIGTERM before SIGKILL, second Stop
  force-kills (ServerEngine.kt:890-970).

### Regression risks / fixes for next batch
1. **Auto-sleep is not "busy".** `serverBusyForWorldChange()`
   (MainActivity.kt:1856-1859) checks `isRunning` + PREPARING/
   STARTING/RUNNING/STOPPING — but sleeping state is phase STOPPED
   with the WakeProxy/Playit wake listener live. A friend joining
   during a slot create/load can start the engine mid-zip/mid-swap.
   Fix: include `state.sleeping` (and claimPending) as busy, or
   cancel sleep before world operations.
2. **Slot meta written after the zip, non-atomically**
   (SaveSlots.kt:248-257). Crash between rename and meta write →
   slot lists with folder-id name and default level/MC/engine
   (loadable, but mislabelled). Fix: write meta first to `.tmp`,
   rename both, or `AtomicFiles` for meta.
3. **Plugin data not in slots.** Slot = world + dimensions +
   playerdata + 6 config files. LuckPerms/economy/claims data
   under `plugins/` does not travel with the slot, so loading an
   old save keeps today's permissions/balances. Document in UI
   text, or optionally include `plugins/*/data`-style folders.
4. **WorldStore tie-break can surprise.** With several real worlds
   and a stale level-name it picks most region files, then newest
   `level.dat` (94-97) — an imported map bigger than the main
   world wins silently (logged, nothing deleted). Acceptable, but
   the log line is the only signal; keep.
5. **No fsync before rename** on slot zip/meta: power loss on
   cheap flash can leave a renamed-but-truncated zip that only
   fails at load time (backup-before-load still protects the live
   world). Low priority; `ZipFile` open-check after create would
   catch most of it cheaply.

## 3. Wake lock (ServerService.kt)

### What is solid
- `PARTIAL_WAKE_LOCK` acquired in `onStartCommand` before the
  engine thread starts (preparing/downloads covered) and for
  Playit-only claim mode; kept through running, stopping/world
  save and auto-sleep listener; released on explicit Stop (after
  STOPPED), FAILED, and `onDestroy` (ServerService.kt:49-179).
- Non-reference-counted, 12 h timeout, renewed every 6 h via main
  Handler — a wedged process cannot leak the lock forever, a
  multi-day server never silently loses it at 12 h.
- Explicit Stop kills Playit even with a claim pending; FAILED
  ends the service instead of looping the agent (0.2.0 phone bug).
- Manifest has `WAKE_LOCK`; foreground service + notification
  with Stop action.

### Regression risks / fixes for next batch
1. **WifiLock — implemented 2026-12-25, phone test pending.**
   CPU stays awake, but Wi-Fi radio can still doze
   (DTIM/power-save), especially Huawei/Honor — Playit tunnel
   and LAN joins may stall/drop with screen off while TPS
   looks fine. `ServerService` now holds two WifiLocks with
   the wake lock (acquired in `acquireWakeLock`, re-checked
   on the 6 h renewal, released in `releaseWakeLock` on
   Stop/FAILED/destroy; failure logs and never kills the
   server) + `CHANGE_WIFI_STATE` in the manifest.
   Correction to the original fix sketch: LOW_LATENCY alone
   would not have worked screen-off — it is documented
   active only screen-on + app foreground. HIGH_PERF is the
   mode active screen-off/background (deprecated API 34,
   system converts it to low-latency there; API 29 Huawei
   holds it as-is), so both are held. Still the top
   screen-off suspect to verify on the Huawei P Smart S:
   log must show `WifiLock acquired (highPerf held=true…`
   and the Playit address must join after 60 min screen-off.
2. **Renewal depends on the main thread.** If the UI thread is
   wedged >6 h the 12 h timeout fires and the CPU can sleep
   mid-server. Acceptable trade-off; note only.
3. **Sleeping holds the lock indefinitely** (by design, wake
   listener) — battery drain while "sleeping" is real; UI copy
   should say so. Huawei unrestricted-battery setting may still
   be required despite the lock (TESTING.md OEM note).

## Phone regression checklist (next batch, Huawei P Smart S)

- [ ] Start → Done → Stop → Start: log shows cached Java + cached
      Leaf, no download lines, same world/position/inventory
- [ ] Airplane mode Start after first download: boots from cache
- [ ] Switch MC version away and back: switch-back offline, no download
- [ ] Create save slot → play/change blocks → Stop → load slot →
      Start: world reverted, `before-load-slot-*.zip` exists
- [ ] Load slot while auto-sleep armed + friend joins: no race
      (expect current build to allow it — risk 2.1)
- [ ] Screen off 60 min, server running: TPS 20 on wake, Playit
      address still joins from outside; log shows WifiLock acquired/released (3.1)
- [ ] Screen off during first download: download completes
- [ ] Notification Stop screen-off: world saved, wake lock released
      log line present, battery drain stops
- [ ] Install-over APK update: world/saves/cache all still there

## Implemented 2026-12-25 speed batch (local, no APK, phone test pending)
- Leaf cache-hit sha256 verified (live + archived + API branch); mismatch re-downloads.
- All Installer marker/index/managed/pack writes atomic via AtomicFiles.
- Geyser/Floodgate weekly refresh, stale jar kept on update failure.
- serverBusyForWorldChange includes sleeping + claimPending.
- Save slot zip open-checked after create; meta written tmp+rename.
- CDS key drops jar mtime.
- WifiLock already implemented earlier same day.
- Compile check: Kotlin 2.0.20/JDK17, no errors in Installer/SaveSlots/ServerEngine; MainActivity errors only missing appcompat/generated binding in this ad-hoc classpath (pre-existing env, not code).
