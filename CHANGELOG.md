# Changelog

## 0.3.28 (2027-01-02, phone-unverified)

- Plugins/Mods dialogs mutated the live selection on every
  checkbox tap, so Cancel (or Back) cancelled nothing: the
  change stayed in memory and the next server start saved and
  applied it, e.g. a plugin the user unchecked then cancelled
  was removed anyway. Both dialogs now edit a copy and apply
  it only on Done. Found by NVIDIA helper audit (helpers 13
  and 14 independently), verified in code by Muse.

## 0.3.27 (2027-01-02, phone-unverified)

- Playit text fallback could record a Bedrock (19132) or voice
  (24454) tunnel address as the Java address: the log/stdout
  regex fed the Java slot only, the first address found was
  persisted, and a different (real Java) address was then
  refused until IPC confirmed -- friends got a dead address.
  The fallback now skips Bedrock/voice tunnel lines; the
  port-aware IPC parser stays authoritative. Found by NVIDIA
  helper audit, verified in code by Muse.

## 0.3.26 (2027-01-02, phone-unverified)

- Web-dashboard token was generated with Kotlin's default
  Random (48-bit-seed PRNG): the 24-char token looked strong
  but was guessable by another device on the Wi-Fi, and it is
  the only thing keeping them out of the dashboard. Now
  generated with SecureRandom. Existing tokens keep working.
  Found by NVIDIA helper audit, verified in code by Muse.

## 0.3.25 (2027-01-02, phone-unverified)

- Easy-mode plugin protection was in-memory only: the Easy
  config sets managePlugins=false so cleanup never deletes
  Advanced's managed plugin jars, but Prefs.load never read
  the field, so a service start without the one-shot
  pendingConfig override (process death between Play and
  service start) loaded the default true and could delete
  managed jars Easy was meant to protect. Prefs.load now
  derives managePlugins from the saved easyMode flag.
  Found by NVIDIA helper audit, verified in code by Muse.

## 0.3.24 (2027-01-01, phone-unverified)

- Backup/save-slot verification was central-directory only:
  BackupManager checked world/level.dat exists and SaveSlots
  checked entry count, neither read entry data -- a zip whose
  data was torn by storage-full/crash mid-write passed as
  good and failed only at restore/load time. New
  BackupManager.verifyZip inflates every entry to EOF (CRC
  checked by ZipFile), verifies byte counts, and requires a
  non-empty world/level.dat; both backup and save-slot
  creation use it before publishing. Found by NVIDIA helper
  audit, verified in code by Muse.

## 0.3.23 (2027-01-01, phone-unverified)

- Download disk-fill guard: Net.streamToPart checked the size
  only after the whole body was written, so a server sending
  more than declared -- or a chunked body with no length at
  all (Fabric/NeoForge/modpack downloads have no pinned size)
  -- could fill the phone to 0 free bytes before anything
  aborted, and the retry loop then resumed appending onto the
  oversized .part. Now overshoot past the declared total
  aborts mid-stream and drops the .part (retry starts fresh),
  a 64 MB free-space margin aborts chunked/endless bodies
  (same guard BackupManager already had), and storage-full
  fails immediately with a clear message instead of 6 futile
  retries; the .part is kept so Play after freeing space
  resumes. Found by NVIDIA helper audit, verified in code
  by Muse.

## 0.3.22 (2027-01-01, phone-unverified)

- Folder (SAF tree) world import had none of the zip path's
  guards: a DocumentFile display name is provider-controlled
  text, so ".." or "a/b" would write outside staging, and
  providers that allow same-name siblings (Drive) let a
  second level.dat/region file silently overwrite the first
  -- the swapped-file trick the zip duplicate guard stops.
  copyDir now rejects blank/./../slash names and duplicate
  sibling names per folder, like extractZip. Found by NVIDIA
  helper audit, verified in code by Muse.

## 0.3.21 (2027-01-01, phone-unverified)

- Parked-jar data loss: rememberInCache swallowed copy
  failures (e.g. disk full) yet still wrote the cache index,
  and parkLiveJar then deleted the live jar unconditionally
  -- the only good bytes gone, index pointing at a missing
  or truncated cache file, offline switch-back unrecoverable.
  rememberInCache now returns true only when the cached jar
  verifies afterwards and writes no index entry on failure;
  parkLiveJar deletes the live jar only on a proven cache
  copy, otherwise renames it to "<name>.parked" (not loaded
  by the server, bytes kept, log names the file for manual
  restore). Found by NVIDIA helper audit, verified in code
  by Muse.

## 0.3.20 (2027-01-01, phone-unverified)

- World-import duplicate-entry guard bypass: the guard was
  keyed on the raw zip entry name, so "world//level.dat",
  "./world/level.dat" or "world/./level.dat" did not match
  an earlier "world/level.dat" and silently overwrote it --
  the swapped level.dat trick the guard exists to stop.
  Entry names are now normalised (empty and "." segments
  dropped) before the duplicate check and extraction, and
  ".." segments are rejected outright. Found by NVIDIA
  helper audit p17, verified in code by Muse.

## 0.3.19 (2027-01-01, phone-unverified)

- YamlGuard false positive: the tab-indentation check ran
  before the block-scalar check, so a valid config whose
  block-scalar content (MOTD/lore/free text under `|` or `>`)
  contained a tab after its content indent was flagged
  corrupt, backed up and deleted/regenerated on start --
  losing the user's settings. Block-scalar content lines
  now skip the tab check; lines that end the block scalar
  are still checked. Found by NVIDIA helper audit p10,
  verified in code by Muse.

## 0.3.18 (2027-01-01, phone-unverified)

- Fast Noise honesty fix: live Modrinth audit 2027-01-01 of all
  curated mods + boost slugs (fabric-api, chunky,
  simple-voice-chat, squaremap, geyser, floodgate, ferrite-core,
  lithium, krypton, zfastnoise) found every slug resolves and
  has a Fabric 26.3 build, but zfastnoise NeoForge builds stop
  at 26.2 (newest 1.0.40+26.2) -- there is no NeoForge 26.3
  build, so on NeoForge 26.3 the default-ON Fast Noise toggle
  installed nothing while the boosts hint said it installs as
  a mod. The NeoForge hint now says so plainly (toggle kept:
  it still works on NeoForge 26.2 and older, and the no-build
  skip/parking from 0.3.16 already handled the jar safely).
  Krypton remains Fabric-only as before. No other curated
  slug was dead.

## 0.3.17 (2027-01-01, phone-unverified)

- Fast Noise boost (Manassis reel pick): new default-ON toggle
  for Fabric/NeoForge, installs Modrinth slug zfastnoise
  matched to loader + Minecraft version on start (live check
  2027-01-01: server-required worldgen mod, builds to 26.3,
  no 26.4.1 build yet = skipped with a console note there,
  old jar parked by the 0.3.16 rule). It is a mod, not a Leaf
  plugin, so Leaf/Pumpkin hide the toggle like FerriteCore.
  Particle Core and Enhanced Block Entities from the same
  reel are client-only (Modrinth server_side unsupported),
  so they are not installed on the server.

## 0.3.16 (2027-01-01, phone-unverified)

- No-build plugin/mod no longer silently loads its old jar:
  when Modrinth has no build for the Minecraft version being
  started, the log said "skipped" but the previous version's
  managed jar stayed in plugins//mods/ and the server loaded
  it anyway. Verified live 2027-01-01: LuckPerms,
  GriefPrevention, SkinsRestorer and CoreProtect have no
  build tagged 26.4.1, so switching 26.3 -> 26.4.1 kept
  loading their 26.3 jars (incompatible-jar crash/error
  risk, and the log lied). The old jar is now parked: its
  cache copy is saved first under its own version/loader
  (switching back restores it with no download), the live
  jar and managed entry are removed, and the log says so.
  Same parking when the update check itself fails and the
  live jar is for another version. A valid cached jar FOR
  the current version is still kept if its listing was
  removed/untagged. Legacy managed entries without a
  recorded version are cached under "unknown" so the bytes
  survive without poisoning a real version's cache slot.

## 0.3.15 (2027-01-01, phone-unverified)

- Curated Vault/AuthMe could never install: their Modrinth
  slugs "vault"/"authme" are 404 (live audit 2027-01-01, all
  12 curated slugs checked for paper/26.3; the other 10
  resolve). The real Modrinth projects are VaultUnlocked
  (vaultunlocked 2.21.1, the Vault API fork) and AuthMeReloaded
  (authmereloaded 6.1.0), so the curated list now uses those
  slugs/labels. Old saved selections ("vault"/"authme") are
  migrated on load in Prefs, so an existing tick keeps working
  and the dialog/installer agree; the next save persists the
  new slugs. No jar was ever installed under the old slugs
  (404), so no stale-jar cleanup is needed.

## 0.3.14 (2027-01-01, phone-unverified)

- ViaRewind added to curated plugins: ViaBackwards alone does
  not cover very old (1.8/1.9) Java clients; ViaRewind does,
  and it hard-depends on BOTH ViaVersion and ViaBackwards, so
  selecting it auto-adds the whole chain (logged); deselecting
  it lets managed cleanup remove the auto-added jars again
  unless the 26.4.1 bridge or the user still wants them. Like
  ViaVersion/ViaBackwards/Geyser it is a protocol bridge, so
  it gets the every-start latest check (sha512 avoids
  re-download when unchanged, cached jar kept offline).
  Verified live 2027-01-01: Modrinth viarewind
  5.0.1-SNAPSHOT+425 for paper/26.3, required dependencies
  viaversion + viabackwards. Not auto-installed: three stacked
  protocol translators cost RAM/CPU on a phone, so it stays
  opt-in.

## 0.3.13 (2027-01-01, phone-unverified)

- ViaBackwards added to curated plugins: ViaVersion alone only
  lets NEWER Java clients join an older server (the 26.4.1 ->
  26.3 bridge); older Java clients joining this server need
  ViaBackwards, which was missing, so the curated label "other
  Java versions can join" was only half true. Labels now say
  newer/older honestly. ViaBackwards hard-depends on ViaVersion,
  so selecting it auto-adds ViaVersion (logged); deselecting it
  lets managed cleanup remove ViaVersion again unless the 26.4.1
  bridge or the user still wants it. Like ViaVersion/Geyser it is
  a protocol bridge, so it gets the every-start latest check
  (sha512 avoids re-download when unchanged, cached jar kept
  offline) instead of being cached forever. Verified live
  2027-01-01: Modrinth viabackwards 5.13.3-SNAPSHOT+698 for
  paper/26.3. Not auto-installed: extra protocol translation
  costs RAM/CPU on a phone, so it stays opt-in.

## 0.3.12 (2027-01-01, phone-unverified)

- Geyser/Floodgate update check every start, like ViaVersion:
  the weekly mtime rule left the Bedrock bridge up to 7 days
  stale, so a Bedrock protocol bump (26.4.1) locked new Bedrock
  clients out for days. The download.geysermc.org v2 metadata
  (small JSON, verified live: Geyser 2.13.0 build 1360,
  Floodgate 2.2.5 build 143) carries the spigot jar sha256, so
  the cached jar is hashed and re-downloaded ONLY when it
  actually changed (sha256-verified, .bak rollback kept);
  unchanged = no download. Offline/metadata failure falls back
  to the weekly rule and never blocks boot on a valid jar.
  Future-mtime jars (clock corrected back) no longer count as
  fresh. First download is sha256-verified too when metadata
  is reachable.

## 0.3.11 (2027-01-01, phone-unverified)

- Geyser/Floodgate parked-jar restore kept the jar but bumped its
  mtime to now, skipping the weekly refresh for 7 more days: a jar
  parked (Bedrock toggle off) before a new Bedrock protocol such
  as 26.4.1 stayed stale after re-enable and new clients were
  locked out. Restore now preserves the parked jar's age (same
  rule as the .bak rollback), so an old jar refreshes on the same
  start; the stale jar is still kept if that download fails.

## 0.3.10 (2026-12-31, phone-unverified)

- ViaVersion bridge update check: the cached-plugin no-download
  shortcut kept an old ViaVersion jar forever, so a phone that
  cached ViaVersion before 26.4.1 protocol support would stay
  locked out for 26.4.1 Java/Geyser clients on Leaf 26.3.
  ViaVersion now always checks Modrinth for the latest build
  (sha512 still avoids re-download when unchanged; cached jar
  is kept when the check fails offline). Verified live
  2026-12-31: Modrinth ViaVersion 5.13.3-SNAPSHOT+1192 lists
  game_versions up to 26.4.1 for paper.
- PatatasFork comment updated: Leaf CI #83 green for all 9
  versions + Paper 26.4.1 fallback; leaf-<mc> release publish
  (owner approval) is the remaining step for per-version fetch.

## Unreleased — Net download filename/path-traversal audit (2026-12-30, local only, phone-unverified)

- Gap: only Modrinth filenames were sanitised. Leaf build name
  (dl.leafmc.one + Patatas GitHub asset) and GitHub release asset
  names reached `File(downloadsDir, name)` / pipe-delimited markers
  raw, so `../../evil-arm64.tar.xz` or `a|b` from a compromised
  API/repo could write outside downloads/ or corrupt a marker
  field later reused as a filename. Both now pass
  `safeDownloadFileName` at the Net API boundary (basename only,
  no `|`/controls, char+byte length cap).
- Same boundary: remote version strings interpolated into URLs /
  cache filenames are now single-segment validated (Leaf version
  id, Fabric loader/installer, NeoForge build — `26.3/../../evil`
  passed the old NeoForge prefix check), and Modrinth search hits
  with non-plain slugs are dropped (slug becomes cache/marker
  filenames in Installer).
- Verified: helpers extracted verbatim + assertions pass;
  `Net.kt`+`PatatasFork.kt` compile with kotlinc 2.0.20 against
  android.jar. Full Gradle compile not run (daemon socket/memory
  on this VM). No push, no publish, no new APK in this change.

## Unreleased — PatatasFork 9-version audit (2026-12-30, local only, phone-unverified)

- Audit of bundled/fetch for all 9 MC versions. Bundled in APK:
  Patatas Leaf 26.1.2 + Patatas Java 25 only (asset size/sha256
  re-verified against PatatasFork pins, match). The other 8
  (26.3, 26.2, 1.21.11, 1.21.8, 1.21.7, 1.21.6, 1.21.5, 1.21.4)
  fetch Patatas Leaf from patatas-leaf tag `leaf-<mc>` if/when
  published, else stock Leaf; 1.21.x also fetch Java 21 (no
  bundled Java 21), else stock OpenJDK. Default 26.3 is therefore
  stock until a leaf-26.3 release exists — logs now say
  "stock Leaf/Java, not Patatas" instead of staying silent.
- Fixes: strict release-asset matching (whole version token,
  paperclip preferred, mojmap/sources/dev jars rejected, tagged
  release beats latest, fork fetch only for the 9 target
  versions, GitHub digest must be real hex); per-entry cache
  source check on version switch; intact cached stock Leaf/Java
  now boots offline and is restored/reused without re-download
  or re-extract instead of failing or repeating every start.
- No push, no publish, no new APK in this change.

## 0.3.5 — First green CI bundled APK (2026-12-30, phone-unverified)

- App CI #34 (b04809c) SUCCESS: first green GitHub build of the
  bundled APK (Patatas Java + Patatas Leaf inside), artifact
  patatasmc-debug-apk 129 MB. Fixes that got it green: Gradle heap
  -Xmx3g (CI OOM before) and noCompress xz/jar so the bundled Leaf
  jar is stored, not recompressed.
- Bundled asset hashes re-verified inside the local 0.3.5 APK
  against PatatasFork pins: Java 89ed1859…, Leaf 99b6ff5c… — match.
- Patatas Java CI #51 (1c8033e) and Patatas Leaf CI #62 (7f4d0ed)
  also green. No release published; phone test still pending:
  install over previous, keep 26.1.2, expect "Patatas Java 25
  ready (bundled…)" + "Patatas Leaf 26.1.2 ready (bundled)".

## 0.3.4 — Patatas Java + Patatas Leaf wired in (2026-12-29, phone-unverified)

- PatatasFork repos enabled: app downloads Patatas Java
  (manassisbantinos-design/patatas-java, tag jre<version>) and
  Patatas Leaf (manassisbantinos-design/patatas-leaf, latest
  release jar) FIRST, sha256-verified; stock OpenJDK/Leaf are
  fallback only and cached stock bits are not reused.
- No releases published yet (owner approval pending; CI artifacts
  need auth), so the verified CI builds downloaded 2026-12-29 are
  bundled in this APK and preferred: Patatas Java 25 aarch64
  (patatas-java CI #42) + Patatas Leaf 26.1.2 paperclip
  (patatas-leaf CI #54), sha256-pinned in PatatasFork.kt.
  Other Java/Minecraft versions use the download path.
- Bundled binaries are gitignored, never pushed. APK is ~130 MB
  for this test build. Phone test pending: install over 0.3.3,
  keep Minecraft 26.1.2 selected, expect logs "Patatas Java 25
  ready (bundled...)" + "Patatas Leaf 26.1.2 ready (bundled)".

## 0.3.3 — Batch prep, local APK built 2026-12-29 (phone-unverified)

- Staged 2026-12-29 10:09, NOT in the local 0.3.3 APK or
  app CI #6, phone-unverified, compile NOT verified this run
  (VM RAM ~288 MiB available, Gradle not attempted; Python
  mirror 12/12 + grep/brace checks only): WebDashboard HTTP
  head reading is now bounded — request line and each header
  line max 8192 chars, max 64 headers, connection dropped
  past that. The head was read with unbounded readLine()
  BEFORE the token check, so any device on the Wi-Fi (no
  token needed) could stream one endless line or endless
  headers and OOM the app beside the running server. Real
  browser heads are a few hundred chars per line, so normal
  dashboard use is unaffected.

- Staged 2026-12-29 09:37, NOT in the local 0.3.3 APK or
  app CI #5, phone-unverified, compile NOT verified this run
  (VM RAM ~337-376 MiB available, Gradle not attempted;
  Python mirror 6/6 + grep/brace checks only): level.dat
  gzip decompression in WorldImporter is now bounded at
  64 MiB streamed. The old cap covered only the compressed
  file, so a crafted/corrupt level.dat (gzip expands ~1000x
  on repeated bytes) could make readBytes() allocate
  gigabytes and OOM-kill the app during world import
  instead of being rejected; now it throws a clear
  "expands past 64 MB" error. Real level.dat files
  decompress to a few MB, so valid worlds are unaffected.

- Staged 2026-12-29 08:44, NOT in the 0.3.3 APK below,
  phone-unverified, compile NOT verified this run (VM RAM
  ~287-536 MiB available, Gradle not attempted; Python mirror
  9/9 + 3/3 lifecycle + grep/brace checks only): Java runtime
  cache now requires the completion marker
  (.patatasmc-java, version match) before trusting an
  extracted JRE when the saved archive is still on disk. A
  first extract interrupted by a kill/storage-full could
  leave bin/java + libjvm + libjava present but truncated;
  the old existence-only check accepted that corrupt runtime
  forever and never re-extracted. Now: no marker + saved
  archive = re-extract offline; marker is deleted before
  every in-place extract and stamped only after a complete
  runtime (bin/java+libjvm+libjava) is verified, in both the
  cached-archive and download paths; legacy no-marker
  runtimes with no saved archive are still trusted offline
  and stamped. Fork-mismatch behaviour unchanged.

- Staged 2026-12-29 07:44, NOT in the 0.3.3 APK below,
  phone-unverified, compile NOT verified this run (VM RAM
  ~536 MiB available, Gradle not attempted; Python mirror
  12/12 + grep only): Net download resume now validates the
  206 Content-Range before appending — start must equal the
  .part offset, Content-Length must match the range, and a
  known total must match the expected size. A mismatched
  range (proxy bug / upstream file changed mid-download)
  previously spliced onto the partial, undetectable for
  no-checksum downloads (e.g. Geyser "latest"); now the
  partial is discarded and the download restarts fresh.

- Built 2026-12-29 06:44 Athens, phone-unverified: the 04:44
  and 05:44 staged changes below now compile-verified
  (`compileDebugKotlin` offline BUILD SUCCESSFUL, 1m22s) and
  packaged via `.toolchain/package-apk.sh` into
  `PatatasMC-0.3.3-debug.apk` (24,847,984 bytes, sha256
  da3c99c1342baae3b4d48801479d016ad295ee61ddc448c36fec955add2af1a6,
  apksigner verify OK, v3, 1 signer, local debug key). Stock
  Java/Leaf; PatatasFork seam still disabled — no Patatas
  Java/Leaf inside this APK. Phone test still pending.

- Staged 2026-12-29 05:44, phone-unverified, compile NOT
  verified this run (VM RAM 901-1039 MB available < 1.2 GiB
  gate, compile not attempted; python/grep mirror only):
  Net.getText body capped at 4M chars (all callers are small
  JSON APIs; downloads stay streaming) and HTTP error hint
  reads at most 16K chars instead of the whole error page,
  so a huge response cannot OOM the app beside the server.

- Staged 2026-12-29 04:44, phone-unverified, compile NOT
  verified this run (VM RAM ~1.0-1.2 GiB available, Gradle
  daemon died; python/grep mirror checks only): boot-stall
  hint (process alive, no Done after 5 min -> one log line,
  never a kill, stale Stop->Start watcher cannot fire);
  pipeOutput regexes (ANSI/stack-frame/Done) compiled once
  instead of per log line; log lines capped at 2000 chars in
  buffer/console (full text in logs/latest.log).

- Staged 2026-12-28, unpushed, phone-unverified: safe JVM flags
  from user ideas, no duplicates (string deduplication,
  G1PeriodicGCInterval=120000, big-core affinity and
  simulation-distance already existed). Added:
  -XX:+UseCompactObjectHeaders ONLY on Java >= 25 (product flag
  in JDK 25, header 12 -> 8 bytes; flag does not exist on 21 and
  an unrecognized option kills the JVM -- verified exit 1 on
  JDK 17, accepted on Temurin 25). On 25 the deprecated
  UseCompressedClassPointers is no longer passed (default/implied,
  was a warning every boot); below 25 it still is.
  -XX:+UseAES only when cpuinfo reports AES (product flag,
  default true, HotSpot hardware-checks it; verified Temurin
  17/25). Rejected, documented in code: UseAESIntrinsics
  (diagnostic flag, boot-fatal without
  UnlockDiagnosticVMOptions, HotSpot enables AES intrinsics
  itself), ContendedPaddingWidth=64 (default 128 stands: only
  pads JDK-internal @Contended counters, saves KBs, risks false
  sharing on ARM 128-byte-line/prefetch cores), and
  G1PeriodicGCInterval=15000 (kept 120000: 15 s periodic GC is
  wakeups/heat/tick competition on a phone, no measurement).
- Staged 2026-12-26 21:44, unpushed, phone-unverified: WakeProxy
  sleeping-MOTD JSON now escapes the free-text server name
  (quotes/backslashes no longer make invalid JSON). Still no
  APK, nothing published, no publish without Manassis approval;
  ~65% usable / ~35% stable estimate unchanged.
- Playit Stop->Start race: old supervisor exit no longer leaves
  supervisorAlive stuck true (agent could never restart); a
  Start issued while the old supervisor winds down now spawns
  the new supervisor on its exit.
- Dynamic heap: Xms capped at Xmx (was 128 MB floor, so a heap
  under 128 MB free RAM made the JVM refuse to start).
- Bedrock OFF parking: corrupt live Geyser/Floodgate jar no
  longer deletes the valid parked (.disabled) copy and parks
  itself over it; corrupt live is dropped, parked kept, so
  re-enable still restores offline. Parking is rename-over,
  no delete-first window. Copy fallback goes via
  .disabled.tmp+rename (never truncates the valid parked jar,
  failure warns instead of aborting server start), and a
  failed corrupt-jar delete no longer logs 19132 as closed.

- World-import rollback: install destinations are registered
  before each move, so a move failing part-way no longer
  leaves a partial new world blocking restore of the old one.
- World-import level-name patch writes server.properties
  atomically (tmp+fsync+rename, no truncate-in-place, no
  copy-over fallback); failure leaves the original file
  intact so rollback stays consistent with the old world.
- Save-slot rename writes meta.properties atomically
  (tmp+rename, like create) instead of truncating it in
  place; crash mid-rename no longer loses name/date/version
  meta.
- Usable wave: Playit button says Connected only while the
  agent is actually online (claimed+offline = Reconnect free,
  tap restarts the provisioned agent, no new claim); Playit
  supervisor crash-loop cap (10 straight unhealthy exits, then
  stops to save battery, Play/Connect retries); generation
  captured inside playitLock (Stop->Start race).
- Players dialog: Bedrock whitelist names explained (.Steve),
  name validated to one player name (optional leading dot) so
  spaces cannot smuggle extra console arguments.
- Bedrock switch copy says phone/Windows (consoles cannot type
  custom addresses); Easy guided card hides once setup is done
  (claimed + address known) so Play/address fit small screens.

- Staged for the next single batch build (install over 0.3.2,
  never uninstall first). Nothing published, phone-unverified.
- WifiLock held with wake lock (HIGH_PERF screen-off +
  LOW_LATENCY foreground), CHANGE_WIFI_STATE; each lock
  acquired independently, partial failure logs the lock
  actually held, never kills server.
- Leaf cache-hit sha256 verified (live/archived/API/offline
  API-failure path too); corrupt same-size jar re-downloads
  instead of booting.
- Jar swaps are rename-over, never delete-then-rename or
  truncate-in-place (Net download, Geyser/Floodgate weekly
  refresh + .bak via tmp, cache installs); corrupt/missing
  Geyser/Floodgate auto-restores from parked/.bak copy.
- All Installer marker/index/managed/pack writes atomic.
- Geyser/Floodgate weekly refresh to .new, validated swap,
  stale jar kept on failure.
- Auto-sleep race fixed: sleeping + claimPending count busy
  for save-slot create/load/import.
- Save slot zip open-checked after create; meta tmp+rename.
- CDS key drops jar mtime (no spurious rebuild on cache copy).
- Geyser next wave: Bedrock OFF on Leaf parks Geyser/Floodgate
  jars (.disabled, 19132 really closes, config/key.pem kept,
  re-enable restores from cache); weekly refresh keeps .bak
  rollback; Fabric seeds config/Geyser-Fabric/config.yml
  (floodgate auth, not online); YamlGuard repairs/re-seeds
  Fabric/NeoForge Geyser configs too.
- Playit next wave: per-port tunnel addresses from IPC
  (Java 25565 / Bedrock UDP 19132 / Voice UDP 24454), no
  first-enabled fallback (Bedrock tunnel never poses as Java),
  stale addresses cleared when tunnels deleted/disabled,
  Bedrock address shown + shared separately, claim URL
  redacted from logs, daemon log tail-read bounded 256KB.
- NeoForge/Pumpkin Bedrock switch disabled with Leaf/Fabric
  reason instead of silent no-op; Playit destination must be
  localhost, backoff resets only after 60s alive, fallback
  download requires playitd asset (never cli).
- UI accessibility/readability: status/address polite live
  regions, copy/share/saves descriptions, minimum hint text
  13sp, 40dp touch targets raised to 48dp.
- World backup is atomic + verified: writes .zip.part, requires
  live level.dat, open-checks world/level.dat in the zip, only
  then publishes .zip (failed/partial backups never appear in
  restore list); session.lock/key.pem excluded and symlinks
  escaping the world folder are not followed into shared backups.
- World import zip hardening: duplicate entries and >32-deep
  paths rejected; storage check every 16 MB extracted (zip-bomb
  guard actually fires during one huge entry).
- Phone gate before calling it good: docs/BATCH-0.3.3-PREP.md
  checklist (cache no-download, WifiLock screen-off Playit
  join 60 min, slot load, same world, TPS 20).

## 0.3.2 — Patatas OpenJDK boost (CDS) + Ferrite-into-Leaf assessment (2026-12-25)

- User asked for Ferrite + "the other OpenJDK boost Patatas", then
  corrected: "Όχι Fabric, στο Leaf" (no Fabric, into Leaf). So NO
  Fabric boost preset was added and FerriteCore is NOT faked on
  Leaf: it is a Fabric/NeoForge coremod (Mixin), Leaf is a
  Paper/Bukkit fork, and its jar in plugins/ would do nothing.
  Full honest assessment in docs/FERRITE-LEAF.md: server-side
  Ferrite parts are FastMap blockstate neighbours, property
  storage and shape interning (most headline savings are
  client-only/modpack); porting means a Leaf fork with NMS
  patches, estimate 20-60 MB idle RAM (5-15%), TPS unchanged,
  prototype 1-2 weeks, stable 3-6 weeks. Scaffold (not a working
  fork, no build verified): ~/workspace/patatas-leaf/.
- Patatas OpenJDK boost (stock Android OpenJDK tuning; the own
  Patatas Java fork is still future):
  - AppCDS dynamic class cache for Leaf/Fabric: first full boot
    writes filesDir/patatasmc/cds/<engine-version-java-jar>.jsa
    via -XX:ArchiveClassesAtExit, kept only if the server reached
    Done; later boots reuse it with -Xshare:auto
    -XX:SharedArchiveFile (no download). Key includes engine +
    Minecraft/Java version + jar size/mtime, so version changes
    rebuild instead of reusing stale. Validated on a real JVM:
    ArchiveClassesAtExit+SharedArchiveFile together fail VM init
    (exactly one is passed), corrupt archive under -Xshare:auto
    falls back to no-CDS boot, and a final no-CDS JVM route exists
    if this Android OpenJDK ever rejects the flags. NeoForge
    (module-path launch) skips CDS. Estimate: 2-8% faster boot,
    TPS unchanged (startup boost, libraries/mods load via custom
    classloaders and are not in the archive).
  - G1: -XX:+UseCondCardMark + -XX:G1PeriodicGCInterval=120000
    (idle periodic GC hands unused heap back to Android).
    Product flags validated on a real JVM; no UseNeon/diagnostic
    intrinsic flags re-added.
  - Console logs the boost plainly (building/using/discarded CDS
    cache, Ferrite-is-a-mod note).
- Leaf-side RAM discipline already on stays on: compressed
  oops/class pointers, G1 string deduplication, LZ4 regions,
  network compression 128, DAB/entity activation, async boosts.
- Cache/world/save slots/YamlGuard/OSHI/wake-lock/polish
  preserved. Nothing published.
- Needs on-phone retest: install 0.3.2 over 0.3.1 (not uninstall)
  -> Start Leaf: "building CDS class cache" -> Done -> Stop:
  "CDS cache saved" -> Start again: "using cached CDS archive",
  same world, no downloads, TPS 20. Phone-unverified.

## 0.3.1 — Polish pass (2026-12-25)

- UI/UX only, no engine changes. 0.3.0 phone-verified core kept:
  Leaf Done, TPS 20.0, idle RAM ~335 MB, Geyser ready, cache /
  world / save slots / YamlGuard / OSHI / wake-lock / boosts.
- Easy: rounded hero card, plain status (🟢 Running / 🔵 Starting /
  🟡 Stopped) with a one-line hint ("Friends can join now",
  "Your world is safe — press Play to try again"), guided steps
  hide once running, 📋 Copy + 📤 Share address row, full-width
  🔗 Connect free, outlined 🎮 Saves button. No jargon/logs.
- Advanced: tidy section headers (World/Saves/Files, Plugins/
  Mods/Modpacks), duplicate Console heading removed, switches
  and sliders get proper touch height, long buttons wrap to two
  lines instead of clipping, live stats monospace with icons
  (🧠 Server RAM, ⚙ CPU, 📱 Phone RAM free, 🌡 battery).
- Console: harmless known warnings collapsed to one plain note
  per boot — offline-mode banner, Floodgate language, Netty MAC,
  Geyser libdatachannel native-lib frames. Real ERROR / Caused by
  lines are never hidden; stack-frame collapse unchanged.


## 0.3.0 — Saved downloads + world persistence + save slots (2026-12-25)

- User report: downloads and the world must be saved and reused on
  re-entry, not downloaded/generated again. Audit found the main
  caches already worked (0.1.11), plus these real cache misses:
  - Net.download treated ANY non-empty file as valid when no
    checksum was given, so a corrupt Geyser/Fabric/NeoForge jar
    could never be repaired; now a cache hit needs a checksum
    proof, and no-checksum .part leftovers start fresh instead of
    splicing two builds together.
  - Java: an incomplete JRE re-extract now uses the saved archive
    in downloads/ with no GitHub API call (offline-safe).
  - Leaf/Fabric: per-version saved jars (downloads/leaf/ +
    index, fabric-<version>.jar); switching A -> B archives A's
    jar, switching back reuses it. Offline Leaf no longer silently
    runs the wrong version's jar.
  - NeoForge: installed build is reused via marker/legacy scan
    with no Maven "latest" check every start (which downloaded +
    reinstalled whenever a newer build appeared).
  - Plugins/mods: per-version cache in downloads/plugin-cache and
    mod-cache with index; deselect/version-switch keeps the saved
    copy, re-select/switch-back copies from cache with no API.
    Mod cache now verifies sha512; old jars are deleted only after
    the replacement is proven.
  - Geyser/Floodgate checked/downloaded separately; Pumpkin legacy
    binary without marker and Playit fallback validate as ELF and
    are reused; modpack pack + overrides are not re-applied when
    the same pack is already installed, hash-less files skip by size.
  - A saved Minecraft version is always kept on re-entry, even if
    upstream now marks it unsupported (26.1.2): the old silent
    migration to latest forced new downloads + a world upgrade.
    Latest-supported is only the fresh-install default.
  - Update checker compared the whole Leaf marker to the file name
    and always claimed an update; fixed, log-only, cached kept.
  - Console lines are explicit: "[PatatasMC] Using cached Java/
    Leaf/plugin/… (no download)"; "Downloading …" only when a real
    download happens; status says "Preparing (saved files reused)".
- World persistence: WorldStore guard before every start pins
  level-name to the existing saved world (level.dat) across
  Easy/Advanced, server-name (MOTD only), engine/version changes
  and APK install-over; a stale level-name pointing at an empty
  folder is re-pointed instead of generating a new empty world,
  and the console logs "Existing world loaded/reused: '<name>'".
  Backups/import now follow the resolved level-name folders
  (custom worlds were missing from backups). Stop sends
  "save-all flush" before "stop" and the graceful window is
  20s + 10s before signals (second Stop still force-kills).
- Save slots (videogame-style): named snapshots of world +
  dimensions/DIM + playerdata + resume config under
  filesDir/patatasmc/saves/, listed with name/date/size/version,
  persisting across restart and install-over. Create/load only
  while stopped; loading backs up the current world first
  (before-load-slot-*.zip) and rolls back on failure, previous
  config kept under backups/config-backups/. Advanced: full
  manager (load/rename/delete, delete confirms and only touches
  the slot folder). Easy: one simple "🎮 Saves" button
  (save current / load a save).
- 0.2.9 YamlGuard, 0.2.8 OSHI/JNA + wake lock, log scroll and
  boost behaviour unchanged. Nothing published.
- Needs on-phone retest: install 0.3.0 over 0.2.9 (not uninstall)
  -> Start (cached lines, existing world reused, Done) -> join,
  place/change something, Stop -> Start again: same world, no
  downloads -> Stop -> Advanced Save slots: create slot, start,
  change something, stop, load slot, start: slot world back and
  before-load-slot backup exists. Phone-unverified.

## 0.2.9 — Configurate/YAML crash repair + stack collapse (2026-12-25)

- Phone crash after 0.2.8: Leaf died inside
  `org.spongepowered.configurate.yaml` (YamlConfigurationLoader,
  the YAML loader Paper/Leaf, Geyser/Floodgate and LuckPerms all
  use), crash report, Stopping/Saving worlds, exit code 0, wake
  lock released correctly. The root "Caused by" line was cut off
  under hundreds of stack frames, so the exact file/line is not
  proven from the screenshots. Likely causes on a phone: a config
  truncated by an earlier crash/force-kill during a save,
  duplicate keys from config patching, or a hand edit.
- New `YamlGuard`: before every start (and again after plugin/
  Geyser installs, before launch) it validates spigot.yml,
  bukkit.yml, config/*.yml and plugins/*/config.yml with a
  conservative checker (empty/truncated, invalid UTF-8, control
  chars, tab indent, duplicate sibling keys, unbalanced flow
  brackets, unquoted ':' in a value, stray top-level lines).
  Provably broken files are backed up to
  `backups/config-backups/<name>.<timestamp>.broken`, removed,
  and regenerated by Leaf/the plugin on that start; Geyser is
  re-seeded immediately (Bedrock 19132, auth-type floodgate) and
  Leaf/Paper repair re-arms the one-time phone optimizations.
  Only config files are ever touched -- never world, player data,
  plugin data folders or keys. Validator unit-checked standalone
  (16 cases: valid Paper/Geyser/LuckPerms-style configs pass,
  duplicate/tab/empty/truncated/mapping-values are flagged).
- Config writes are atomic now (temp file + fsync + rename):
  patchYaml, spigot watchdog, server.properties, eula, Geyser
  seed and the in-app file editor. A kill mid-save can no longer
  truncate a config. The editor also warns on save if the YAML
  looks broken.
- patchYaml fixed to match direct children only at the section's
  real child indent (it could match a deeper same-name key,
  replace the wrong line, then insert a duplicate sibling on the
  next start), inserts at real indents instead of assumed
  2-spaces-per-level, and refuses to add block children under a
  scalar/flow parent value.
- Console: stack frames collapse after the first 6 per stack
  ("… N more stack lines hidden (full log: logs/latest.log)");
  ERROR, exception headers and Caused by lines always show.
  Configurate/YAML failures get a plain-language root cause in
  the log and UI, and a graceful exit-0 config crash now shows
  as Failed with that reason instead of a clean Stopped.
- 0.2.8 OSHI/JNA fix, wake-lock acquire/renew/release, log
  scroll and boost behaviour unchanged.
- Needs on-phone retest: install over 0.2.8 (not uninstall,
  world/Java/plugins stay) -> Start Leaf -> either Done/Running,
  or one "[PatatasMC] Broken config repaired: <file> -- <cause>"
  line naming the exact file/line, then Done on the same or next
  start; no screen of configurate frames either way.

## 0.2.8 — OSHI/JNA Android crash fix + wake lock renewal (2026-12-25)

- Phone crash (0.2.7, Leaf 26.1.2/Java 25, Geyser loading):
  `Failed retrieving info for group memory`, OSHI
  `LinuxHardwareAbstractionLayer`/`LinuxGlobalMemory`
  ExceptionInInitializerError via JNA `NativeLong`/`Auxv`, then
  `NoClassDefFoundError: Could not initialize
  LinuxHardwareAbstractionLayer` inside `CrashReport.<init>`,
  Stopping/Saving worlds, exit code 0. Root cause: Minecraft's
  SystemReport/CrashReport hardware probe uses OSHI -> JNA, but
  the server's JNA jar only carries a glibc linux-aarch64
  `libjnidispatch.so`, which cannot load on Android bionic, so
  JNA/OSHI never initialised and the crash report masked the
  real stop reason. The screenshots do not prove an OOM root
  trigger (exit 0, worlds saved), so the all-free-RAM slider
  choice is unchanged; the existing above-recommended warning
  stays.
- Fix: bundle the bionic arm64 `libjnidispatch.so` from the
  official JNA 5.18.1 AAR in jniLibs (native dispatch 7.0.4;
  verified compatible with JNA 5.14/5.15/5.17/5.18.1 jars, and
  Leaf 26.1.2 ships JNA 5.18.1 + OSHI 6.9.0) and launch every
  JVM route with `-Djna.boot.library.path=<nativeLibraryDir>`,
  `-Djna.nosys=true`, `-Djna.tmpdir=<app tmp>`,
  `-Doshi.os.linux.allowudev=false`,
  `-Doshi.os.linux.allowsystemd=false` (no udev/systemd on
  Android). Properties validated on a real JVM; OSHI/JNA probe
  stack frames are collapsed to one console note (real crash
  lines still show).
- Wake lock: `PARTIAL_WAKE_LOCK` (WAKE_LOCK permission) is
  acquired in the foreground service before preparing/downloads,
  kept through running, stopping/world save, Playit-only claim
  and the auto-sleep wake listener, renewed every 6h against a
  12h timeout (previously it silently expired at 12h), and
  released on explicit Stop, failure and service destroy.
  Acquire/release are logged to the console with held state.
- Needs on-phone retest: install over 0.2.7 (not uninstall,
  world/Java/plugins stay) -> Start Leaf 26.1.2 -> console shows
  wake-lock acquired, no OSHI/JNA stack, Done/Running; screen
  off a few minutes, server stays up; Stop -> wake lock released
  logged. Log scroll/boost behaviour unchanged from 0.2.7.

## 0.2.7 — log scroll pull-up fix, checkbox-only auto-scroll, hide mod boosts on Leaf (2026-12-25)

- Phone report: reading logs, the view kept pulling up, and
  touching the screen flipped auto-scroll. Root causes: the outer
  page ScrollView could steal a console drag (old touch listeners
  disallowed intercept on the console's own parents, blocking
  consoleScroll too), and every paused append posted a restore to
  a stale pre-append scrollY that fought the user's drag/fling.
- Console touches are now claimed in dispatchTouchEvent: a drag
  starting inside the console frame cannot be intercepted by the
  page, inner vertical/horizontal log scrolling still works.
  Paused appends no longer restore scroll position at all; only
  a log trim restores, guarded by generation + recent-scroll
  checks so a stale post can never move the view.
- Auto-scroll checkbox is the ONLY toggle: scrolling, touching,
  the right scrollbar and Jump-to-bottom never tick/untick it.
  Scrolling up suspends following while reading (checkbox stays
  as set); following resumes at the bottom only if it is ticked.
- FerriteCore/Lithium switches hidden on Leaf/Pumpkin, Krypton
  also hidden on NeoForge (Fabric only) -- no less-RAM boost
  shown where it cannot run. Checked state kept while hidden;
  boosts hint text now matches the selected engine.
- Needs on-phone retest: install over 0.2.6 (not uninstall,
  world/Java/plugins stay) -> Leaf: no Ferrite/Lithium/Krypton
  switches; Fabric: all three. Start -> scroll logs up while
  lines stream: view stays, checkbox unchanged; tick/untick
  checkbox is the only auto-scroll change.

## 0.2.6 — Lithium + Krypton boost toggles (2026-12-25)

- Two new Advanced boost toggles, default ON: **Lithium —
  faster tick/AI/physics (Fabric/NeoForge only, not Leaf)** and
  **Krypton — faster networking (Fabric only, not Leaf/NeoForge)**.
  Modrinth checked 2026-12-25: Lithium has Fabric + NeoForge
  builds for 26.3/26.2/26.1.2/1.21.11; Krypton has Fabric builds
  for those versions and no NeoForge build, so NeoForge never
  tries to install it. Leaf/Pumpkin ignore both (mods, not plugins).
- Install on start from Modrinth (slugs `lithium`/`krypton`,
  sha512-verified) matched to loader + Minecraft version, same
  managed cache as other mods. No build for the chosen version =
  skipped with a console note, never a boot failure. Toggle OFF
  removes the managed jar on next Fabric/NeoForge start.
- Lithium/Krypton removed from the Mods dialog list so exactly
  one switch controls each; toggles are authoritative over any
  old dialog selection.
- Needs on-phone retest: install over 0.2.5 (not uninstall,
  world/Java/plugins stay), Advanced -> Fabric -> Start ->
  console installs lithium + krypton; NeoForge installs lithium
  only; Leaf installs neither.

## 0.2.5 — FerriteCore boost toggle, Fabric/NeoForge only (2026-12-25)

- New Advanced boost toggle, default ON: **FerriteCore — less
  RAM (Fabric/NeoForge only, not Leaf)**. FerriteCore is a mod,
  not a plugin, so Leaf and Pumpkin ignore the toggle entirely.
- On Fabric/NeoForge start it installs from Modrinth (slug
  `ferrite-core`, sha512-verified) matched to loader + Minecraft
  version, same managed cache as other mods. No build for the
  chosen version = skipped with a console note, never a boot
  failure. Turning the toggle OFF removes the managed jar on
  next Fabric/NeoForge start.
- FerriteCore was already in the Mods dialog list; that duplicate
  entry is removed so exactly one switch controls it. The toggle
  is authoritative over any old dialog selection.
- Needs on-phone retest: install over 0.2.4 (not uninstall, world/
  Java/plugins stay), Advanced -> Fabric or NeoForge -> Start ->
  console installs ferrite-core; Leaf start must NOT install it.

## 0.2.4 — UseNeon boot fix + RAM usable/physical (2026-12-24)

- Phone boot failure fixed: `Unrecognized VM option 'UseNeon'`
  (exit 1, all JVM routes). UseNeon was removed from HotSpot
  (JDK 23; NEON is mandatory on aarch64) -- it is never passed
  again. Auditing every ARM flag found two more boot-killers
  behind it: `UseBase64Intrinsics` was misspelled (real flag
  `UseBASE64Intrinsics`), and the AES/SHA/CRC32C/Adler32/
  vectorized-mismatch intrinsic flags are diagnostic flags that
  abort the JVM without `UnlockDiagnosticVMOptions`.
- Now only validated ARCH product flags from
  globals_aarch64.hpp (present in JDK 21 and 25) are forced,
  and only when the CPU reports the feature:
  `UseSIMDForMemoryOps` (NEON), `UseCRC32`, `UseLSE` (atomics),
  `UseSVE=1/2` (SVE silicon only). NEON/AES/SHA/CRC32C/Base64/
  Adler32/FMA/PMULL/dotprod/FP16 intrinsics are auto-detected
  and enabled by HotSpot itself -- same speed, no boot risk.
  A filter also strips any AVX/SSE/UseNeon/*Intrinsics flag.
  Generic G1/heap flags re-validated against a real JVM.
- RAM display explained: a 4 GB phone shows 3673 MB because
  Android reports USABLE RAM only -- kernel/GPU/modem reserve
  the rest before Android sees it, and it can never be given
  to the server. UI now reads "RAM 3673 MB usable of 4 GB
  physical (rest reserved by Android/kernel/GPU)"; live stats
  say "MB usable used" too. Slider/recommended math unchanged
  (it always used usable/free RAM, correctly).
- Needs on-phone retest: install over 0.2.3 (not uninstall),
  Start -> console ARMv8 line lists only forced
  SIMD/CRC32(/LSE) flags, Leaf reaches Done/Running.

## 0.2.3 — view/simulation sliders + Chunky preload + boosts (2026-12-24)

- Advanced **chunk sliders** (CHUNKS section, under CPU cores):
  **View / render distance** 2-32 chunks (default 6, phone
  recommended) and **Simulation distance** 2-32 chunks (default 3),
  with live warnings (simulation > view wastes CPU; view 12+ /
  simulation 8+ heavy for a phone). Both are saved in prefs and
  written to `server.properties` (`view-distance` /
  `simulation-distance`) on every start -- the GUI is authoritative
  now, Easy carries the saved Advanced values through unchanged.
  Applies on next start.
- **Chunky preload**: radius slider 100-5000 blocks (100-block
  steps, default 1500, shows ~chunk count) + **Pre-generate chunks
  with Chunky** button. Server Running: confirm dialog (heavy,
  keep charging), then console `chunky world <level-name>`,
  `chunky center 0 0`, `chunky radius <r>`, `chunky start`;
  progress in Console, `chunky cancel` stops. Server stopped:
  Chunky is selected (plugin on Leaf, mod on Fabric/NeoForge) and
  radius/distances saved, installs on next start, press again once
  Running. Pumpkin: honest no-plugins message.
- **Boosts (Advanced toggles, Leaf, applied every start, off =
  vanilla/Paper default written back):** auto TPS view (TPS probed
  every 60s; sustained <18 lowers saved view-distance by 1, floor 4,
  for next start -- no live console command exists in Paper/Leaf;
  >=19.8 restores toward slider value), entity boost (activation
  ranges animals16/monsters24/misc8/water8, merge-radius, armor
  stands don't tick, collisions 4, mob-spawner tick-rate 2,
  mob-spawn-range capped by simulation), redstone Alternate
  Current (technical circuits may differ), hopper boost
  (cooldown-when-full, disable-move-event, hopper-check 8),
  villager boost (activation 16, tick-inactive-villagers false,
  Leaf DAB already on), **anti-xray OFF** by default (uncheck =
  anti-xray ON engine-mode 1, ore protection at CPU cost),
  explosion boost (optimize-explosions, max-tnt-per-tick 60),
  autosave/lighting async (max-auto-save-chunks-per-tick 8,
  sync-chunk-writes false, prevent-moving-into-unloaded-chunks,
  Leaf async-lighting/async-chunk-send where the build has them),
  network compression threshold 128 (off = vanilla 256).
- Needs on-phone retest: install over 0.2.2 (not uninstall), move
  sliders, restart, check view/sim in game (F3 / mob tick range)
  and `server.properties`; Chunky button stopped -> selected,
  Running -> preload progress in Console.

## 0.2.2 — import world/map + boot/tunnel/LAN fixes + compression (2026-12-24)

- Advanced **Import world / map (zip or folder)**: pick a saved world
  or adventure map with Android's file picker (SAF, no storage
  permission). Accepts a zip/folder whose root is the world, one
  world folder inside, or a server backup (world + world_nether +
  world_the_end); region/entities/poi, datapacks, playerdata, stats
  and DIM-1/DIM1 are kept. Everything is staged first, level.dat is
  parsed as real NBT (gzip or raw, must contain a Data compound --
  Bedrock/corrupt files are rejected), zip-slip paths are refused,
  session.lock is dropped, a confirmation shows name/DataVersion/
  size/region/datapack counts, and the current world is backed up
  to backups/before-import-*.zip before anything is replaced
  (failed install rolls the old world back). Restore uses the same
  safe path with a before-restore backup -- the old code deleted
  the live world, then unzipped over it.
- Start **Failed exit 1** fixes: port 25565 is preflight-checked
  (waits 5s for a dying previous server, then fails once with the
  real reason); JVM route fallback now only retries launcher
  failures, not bind/EULA/world-lock/OOM errors Minecraft itself
  reported, and the Failed message names that reason instead of a
  generic error. Wake listener is stopped for every engine.
- **Server boots regardless of tunnel**: Playit is fully decoupled
  (already-claimed state is loaded before Start, tunnel start is
  guarded, failure only logs -- LAN play keeps working), and with
  neither tunnel nor port forwarding the server still boots for
  same-Wi-Fi friends.
- **Playit claim loop** breakers: claimed/address/secret state is
  honoured on every start path (setup never re-runs once claimed),
  setup retries cap at 5, claim links are de-duplicated,
  already-claimed CLI output is recognised, IPC failure logs once,
  and a failed/exited server no longer leaves agent + foreground
  service looping behind it (Connect free restarts the claim;
  Playit-only claim still stays online).
- **LAN IP fixed**: only Wi-Fi/Ethernet transport addresses count
  now. Mobile-data addresses (10.238.x.x) were shown as the LAN /
  port-forward target; with no Wi-Fi the card says to join Wi-Fi.
  Router gateway likewise comes from the Wi-Fi network, not mobile.
- Easy CPU: all but one core (8 -> 7, was 75% = 6).
- RAM compression/boost (safe, applied once, user edits win):
  compressed oops + compressed class pointers, G1 string
  deduplication, network-compression-threshold 256 -> 128,
  region-file-compression deflate -> lz4 (faster chunk load/save,
  larger world files; existing chunks stay readable).
- Needs on-phone retest: install over 0.2.1 (not uninstall),
  Advanced import a world zip and a world folder (confirmation,
  before-import backup, start and join), Start with tunnel on and
  off, claim state after restart, LAN IP on Wi-Fi vs mobile data.

## 0.2.1 — Stop really stops + port forwarding + CPU/RAM tuning (2026-12-24)

- Phone 0.2.0: "Stopping…" forever, pressing Stop did nothing.
  Causes: Stop button was disabled while STOPPING, a second press
  only re-sent console "stop" + another 30s wait, destroyForcibly
  alone is not a reliable SIGKILL for the native-launcher JVM, and
  a pending Playit claim kept agent + foreground service alive
  after Stop. Now: 1st press = console stop (world saves) and
  Playit/dashboard stop too (explicit Stop overrides claim
  keep-alive; Connect free restarts claim); still alive after 8s
  -> SIGTERM, after 15s -> SIGKILL to JVM pid + children; Stop
  stays enabled while STOPPING, labelled "Force stop", second
  press force-kills JVM + Playit immediately. One stop path only
  (through the service) so a double call cannot skip the save.
- Port-forwarding mode (Advanced, no tunnel): switch turns Playit
  off, card shows this phone's LAN IP + router page, copy
  Java IP:25565 / Bedrock IP:19132, exact manual router steps
  (25565 TCP, 19132 UDP, DHCP reservation, CGNAT warning),
  UPnP button asks the router to open both ports automatically
  (SSDP + SOAP AddPortMapping, user tap only, remove button too),
  public-IP button (one IP-echo request, user tap only, CGNAT
  called out). Running address/Copy prefer LAN in this mode.
- CPU optimize: JVM pinned to the big cores when sysfs exposes
  per-core max frequency (toybox taskset on the server pid,
  logged, Android refusal is a no-op); GC/JIT/ForkJoin/Netty
  thread caps tightened from the core slider; Leaf async
  pathfinding/chunk/entity-tracker caps tightened (optimizations
  marker v2 re-applies once); view-distance 6 / simulation 3
  (4 at 2 GB+ heap) seeded once and no longer overwritten, so
  user edits in server.properties survive.
- ARMv8 full: /proc/cpuinfo feature detection (NEON, SVE/SVE2,
  CRC32, AES, SHA1/2/512, dotprod, FP16, LSE atomics, PMULL),
  shown in Advanced device line + console. JVM flags pin only
  detected features (UseNeon/UseCRC32/UseAESIntrinsics/
  UseSHA*Intrinsics/UseLSE, UseSVE=1/2 only with real SVE/SVE2
  silicon); dotprod/FP16 have no HotSpot flag and are not faked.
  No x86 AVX/SSE flags ever on ARM. Unreadable cpuinfo = no
  forced flags, HotSpot auto-detects.
- RAM dynamic to the end: slider max follows ALL free RAM live
  (1s refresh, was frozen at app open: max 1084 while 1305 MB
  free), a slider parked at max follows the new max, OOM warning
  updates live and still warns instead of blocking. Dynamic
  heap: Xms low (heap/4, 128-384 MB), Xmx = slider value up to
  all free RAM, heap grows only as needed.
- Needs on-phone retest: install over 0.2.0 (not uninstall),
  Stop once (saves, agent offline), Stop again while stopping
  (force-kill), port-forward card LAN IP + UPnP on home Wi-Fi,
  console ARMv8 + affinity lines, RAM slider max = free RAM.

## 0.2.0 — polish + Anvil-like features, all free (2026-12-24)

- UI polish (original design, no copied assets): hero header with
  Free/No ads/No premium/Open source, guided-setup steps card in
  Easy, Advanced settings sections (Server software / Play together
  / Console), dark/emerald cards throughout.
- New attention icon: original potato-block (grass top, potato
  sides with spots, sprout) on emerald glow, adaptive + round icon.
- Engines: Fabric (official meta.fabricmc.net server launcher) and
  NeoForge (official installer run once, unix_args parsed) join
  Leaf + Pumpkin. Mods: curated list + any Modrinth mod search
  matching the engine; modpacks: Modrinth .mrpack install
  (index files sha512 + overrides, zip-slip guarded).
- Extras toggles: Simple Voice Chat (UDP 24454), squaremap live
  map, Geyser/Floodgate mods on Fabric for Bedrock.
- Local web dashboard (same Wi-Fi, port 8090, random token link):
  status, address, live stats, console, send commands. No account.
- Cloud backup: share/save any world backup zip to Drive/Files via
  Android share sheet; import zip already existed.
- Auto-sleep: empty 15 minutes -> server sleeps, wake listener on
  25565 answers pings "sleeping" and a join attempt restarts it.
- APIs verified live 2026-12-24: Fabric loader/installer, NeoForge
  version naming (1.21.11->21.11.x, 26.3->26.3.x), Modrinth search.
- Honest limits: unverified on phone (Fabric/NeoForge first boot,
  modpack, dashboard, wake). Voice chat outside needs a Playit UDP
  tunnel for 24454. Bedrock on NeoForge not automatic. Dashboard
  and squaremap are LAN-only unless the user tunnels them.

## 0.1.15 — logs really pause + latest Leaf by default (2026-12-24)

- Phone 0.1.13/14: scrolling up in Advanced logs still got pulled
  back down by new lines, even with Auto-scroll unticked. Causes:
  follow-scrolls posted by earlier lines fired unconditionally
  after the user scrolled up (burst logs queue many posts), and
  the selectable/focusable console text requested its rectangle
  on screen on every append, dragging the view to the newest line.
- Robust pause: any deliberate drag on the logs or the right
  scrollbar pauses following immediately and cancels queued
  follow-scrolls (generation counter, re-checked at fire time);
  while paused, appends restore the exact pre-append scroll
  position if layout moved it; console text is read-only
  (not focusable/selectable). Following resumes only via
  Jump to bottom, ticking Auto-scroll, or dragging back to the
  very bottom.
- Version picker: default is now the latest supported Leaf
  (live API 2026-12-24: 26.3 SUPPORTED, 26.2 SUPPORTED,
  26.1.2 UNSUPPORTED upstream, 1.21.11 SUPPORTED). A saved
  older/unsupported version migrates to latest on open unless
  the user explicitly picks it in the spinner (explicit picks
  are remembered and respected). Labels: "latest" / "supported" /
  "older version" -- no more scary "old/unsupported" (26.1.2
  still downloads and runs; Leaf just no longer supports it).
  Fresh-install defaults are 26.3 / Java 25.
- Backups/Files/Players buttons no longer wrap mid-word
  (single line, tighter padding, smaller text).
- Needs on-phone retest: install over 0.1.14, Advanced logs,
  scroll up while lines arrive -- view must stay; picker opens
  on Minecraft 26.3 (latest) unless 26.1.2 is re-picked manually.

## 0.1.14 — Playit public address + Leaf phone optimizations (2026-12-24)

- Phone 0.1.13: server Running and Playit tunnel created
  (lotion-strike.tun.ply.gg, agent Connected), but the app showed the
  LAN address 10.x:25565, Copy address copied LAN, and the Playit
  claim button restarted the claim flow. Cause: the address parser
  only recognised *.playit.gg, the daemon does not reliably print
  the tunnel address, and claimed state was not stored/shown.
- Playit IPC subscribe client: reads TunnelState display_address +
  destination directly from playitd's Unix socket (line JSON,
  hello -> subscribe -> snapshot/lifecycle events), picks the enabled
  tunnel to local port 25565, and stores the public address in prefs.
  Log/regex fallback now also matches *.tun.ply.gg, *.ply.gg,
  *.joinmc.link and paid *.playit.* domains. Running and Copy address
  prefer the public address; LAN is only a labelled fallback.
- Claimed state persisted (provisioned secret / tunnel seen): the
  button shows Connected (Easy) / Playit connected (Advanced) and
  copies the address instead of restarting claim. Stopping the agent
  no longer forgets the address or claimed state.
- Leaf phone optimizations, applied once (marker file; later user
  config edits are preserved, comments/order/other lines untouched):
  async pathfinding (threads capped by core slider, CALLER_RUNS),
  async mob spawning/chunk send/playerdata save/entity tracker,
  async target-finding/locator when the Leaf build has them, DAB,
  biome cache, mob-despawn/item/rail/sleeping-block-entity tweaks,
  virtual-thread executors; Paper chunk worker/io caps, chunk
  load/send/generate rate smoothing, per-player mob spawns, gentler
  autosave, optimize-explosions; sync-chunk-writes off. Deliberately
  not enabled: parallel-world-ticking, mob-spawn throttling/limit
  cuts, faster-random worldgen (gameplay/world changes).
- Needs on-phone retest: install over 0.1.13 (world/Java/plugins/
  Playit secret kept), Play -> Running shows the *.tun.ply.gg public
  address, Copy copies it, button says Connected, console logs the
  one-time Leaf optimizations line.

## 0.1.13 — logs stay where you read them (2026-12-24)

- Phone 0.1.12: every new log line forced the console to the
  bottom, so scrolling up to read old logs was impossible. Cause:
  only scrollbar-dragging turned auto-scroll off; a normal finger
  scroll up left the Auto-scroll toggle on, and the next line
  yanked the view back down.
- Auto-scroll now follows only while the console is already at
  the bottom with the toggle on. Any scroll up (finger, fling, or
  the right-edge scrollbar) pauses following and unticks
  Auto-scroll; new lines stay below and a "↓ Jump to bottom
  (N new)" button appears over the logs. Tapping it, ticking
  Auto-scroll, or scrolling back to the bottom resumes following.
- Drags starting on the logs no longer get stolen by the outer
  page scroll, and trimming old lines past the size cap shifts
  the scroll position so the text being read does not jump.

## 0.1.12 — tmpdir/watchdog/status/logs/ARM boost (2026-12-24)

- Phone 0.1.11: server BOOTED (world created, spawn prepared,
  Geyser/Floodgate up, live RAM 468 MB) but status still said
  "Downloading / preparing…", watchdog ERROR dump (Netty lock stack),
  SystemReport getFileStore stack, and ImageIO
  NoSuchFileException: /tmp.
- tmpdir: Android has no /tmp but the JVM defaults java.io.tmpdir
  there. All JVM routes now get -Djava.io.tmpdir=<app tmp> (plus
  user.home/user.dir/headless; TMPDIR env already matched), so
  ImageIO/Geyser temp files work.
- SystemReport: harmless Android disk-info stack collapsed to one
  note in the console instead of a screen of frames.
- Watchdog longer for phones: server.properties max-tick-time
  60000 -> 300000 and spigot.yml settings.timeout-time 60 -> 300
  (patched in place, other user lines preserved;
  restart-on-crash off, the app owns auto-restart). World gen /
  plugin startup stalls no longer dump/kill the server.
- Status: new STARTING phase after the process launches ("Starting
  server…" / Easy "Starting…", no longer "Downloading" while
  booting); Running on Done -- detection now strips ANSI colours
  and matches Done (...)! / "For help, type" (colour codes could
  split the old exact-match line).
- Logs (Advanced): fat draggable scrollbar on the right edge --
  drag up for old logs, down for newest; dragging away from the
  bottom turns auto-scroll off. Horizontal slide for long lines
  kept. Android's built-in scrollbar is not draggable, hence custom.
- ARM boost: Aikar-style G1 sizing now also below 2 GB heap (4 MB
  regions; Easy ~1.2 GB previously got none), UnlockExperimentalVM
  Options, DisableExplicitGC, PerfDisableSharedMem,
  jdk.nio.maxCachedBufferSize, compressed oops/class pointers,
  tiered compilation, GC/JIT thread caps by core slider,
  ActiveProcessorCount + UseStringDeduplication kept. GC test
  logic: G1 below 8 GB heap (phone path, lower overhead), generational
  ZGC only at 8 GB+ where it wins and the phone can afford it.
  HotSpot aarch64 NEON/CRC32/AES intrinsics stay auto-detected --
  no GraalVM/Corretto Android port exists (glibc only, docs/ARM64.md),
  and forcing unknown flags would stop the JVM starting.
- Easy stays clean: name + version + Play/Stop + status/address +
  Connect free only, plain Preparing/Starting/Running words.
- Needs on-phone retest: install over 0.1.11 (world/Java/plugins
  kept), Play -> Starting -> Running at Done, no /tmp or watchdog
  dump, drag log scrollbar.

## 0.1.11 — resumable downloads + Easy UI cleanup (2026-12-24)

- Phone 0.1.10: repeated `Checksum mismatch for server.jar`, download
  reaching 76/80 MB then `ERROR: /data/... ENOENT`, status Failed.
  Leaf API itself verified live 2026-12-24: 26.1.2 build 3,
  size 83696220, sha256 0aa13363… matches the jar downloaded here byte
  for byte -- the file/checksum were right, our downloader was not:
  no resume (a dropped 4G connection near the end restarted 80 MB and
  a truncated stream read as checksum mismatch), the .part file was
  deleted on every attempt, the old jar was deleted before its
  replacement was verified, no size/storage check, and two start
  threads could race the same .part (one deleting/renaming the
  other's file = ENOENT).
- Fix: resumable downloads (HTTP Range, keep .part across attempts and
  app restarts), up to 6 retries with backoff, expected-size check
  from the Leaf API, full-size-but-wrong-bytes discards and
  re-downloads fresh, atomic rename only after checksum passes (old
  jar survives a failed update), clear not-enough-storage error,
  identity encoding, one-writer lock per destination, atomic
  preparing claim so extra Play taps cannot race downloads. Cached
  jar trusted only when name+size match the build (marker now
  name|size|sha256); a truncated cache re-downloads.
- Persistence across APK updates: world, plugins + data, server
  files, settings and downloads all live in filesDir, which Android
  keeps when the new APK installs over the old (same package/signing;
  uninstall or Clear storage would wipe it). Cache-first validation:
  valid cached Java (bin/java+libjvm+libjava), Leaf jar (marker
  mcVersion|name|size|sha256 + valid jar), plugins (managed
  file|sha512|mcVersion + valid jar), Geyser/Floodgate and Pumpkin
  are reused with no network and no re-download; only missing,
  truncated or wrong-version pieces download, resumably.
- UI: Easy/Advanced buttons now show which mode is actually on
  (before, Easy always looked selected while Advanced jargon showed).
  Easy = name + version + Play/Stop + Running/address + Connect free
  only: device/RAM/Leaf/Java/footer/feedback/logs all hidden, plain
  error text. Buttons no longer clip ("Create & Start" / "Playit
  claim" cut off): single line, zero insets, taller buttons.

## 0.1.10 — Playit claim "Agent is offline" fix (2026-12-24)

- Phone screenshot: Playit claim page `Agent is offline / Checking
  every 5 seconds`. Root causes, all in our lifecycle code:
  1. `playit-cli setup` was force-killed after 90s. That CLI is the
     process polling claim_exchange, so killing it abandoned the
     claim (sign-up in the browser takes longer than 90s).
  2. Every server exit called `stopPlayit()` -- including JVM route
     fallback and auto-restart -- and Stop killed the agent too, so
     the claim page flipped to offline mid-claim.
  3. Plain `State(...)` transitions wiped `claimUrl` on restart.
  4. No foreground protection for the agent while Chrome was in
     front finishing the claim.
- Fix: Playit lifecycle decoupled from Minecraft lifecycle.
  Supervisor keeps playitd + setup alive/reconnecting with backoff
  (daemon crash, setup failure, 30 min link expiry restarts setup
  only with a fresh link; daemon never touched by setup timeout).
  Agent stays online through server crash/fallback/auto-restart and
  through Stop while a claim is pending (press Stop again after
  claiming to take it offline). Provisioned secret (size check only)
  skips re-setup. Claim/address fields preserved across restarts.
- Connect free now starts/keeps the agent even with the server
  stopped, under the foreground service + wake lock, and opens the
  claim page automatically once the agent is online and the link
  arrives -- never a stale link with a dead agent behind it.
- Still needs on-phone retest: claim page should stay online,
  complete sign-in/claim, then create Minecraft Java tunnel
  127.0.0.1:25565 (UDP 19132 Bedrock) in the dashboard.

## 0.1.9 — full audit fix (2026-12-24)

- Critical JVM launcher bug: after server `main()` returned, the launcher
  exited the process, killing the non-daemon server threads it had just
  started. It now calls `DestroyJavaVM`, which waits for those threads
  exactly like the normal `java` launcher.
- Start guard covers the whole preparing/download window (no double-start
  race); Stop during preparing cancels the pending launch. JVM route
  fallback window widened to any failure before `Done` (10 min).
- Easy mode no longer overwrites saved Advanced settings/plugins; the
  service receives the Easy config as a one-shot override. Connect free
  stays tappable with an explanation before the claim link arrives.
  Copy address no longer copies the "(same Wi-Fi)" suffix.
- Cached Leaf jar is reused when the version check fails offline.
  Managed plugin jars are tracked: updates/deselection remove old jars
  instead of leaving duplicates Paper loads twice. Chunky/custom
  Modrinth search unchanged.
- Foreground service notification follows live state, service/wake lock
  stay until the world saved (STOPPED), no sticky restart loop.
- Zip-slip prefix checks hardened; feedback shows the real app version.

## 0.1.8 — Unsupported Java + Playit DNS loop + Advanced live stats (2026-12-24)

- Phone 0.1.7: UI said Running but Leaf died `Unsupported Java detected
  (25.0.5-internal, non official...) Only general availability...` and
  Playit looped `Preparing setup... ClientError(RequestError(
  https://api.playit.gg/claim/setup...))`.
- Java: Android OpenJDK builds are `-internal`; added official Paper
  property `-DPaper.IgnoreJavaVersion=true` to every JVM route.
  UI now stays Preparing until Leaf `Done`, only then Running.
- Playit root cause: static-musl agent/CLI read `/etc/resolv.conf`,
  which Android does not have (bionic/netd), so DNS failed forever.
  Bundled binaries string-patched (`/etc/resolv.conf` -> `./resolv.conf`,
  `/etc/hosts` -> `./hosts`, same-length, sha256 in docs/ARM64.md);
  app writes Android DNS servers + 8.8.8.8/1.1.1.1/9.9.9.9 fallbacks
  into the Playit working folder. Claim setup capped at 90s, repeated
  lines hidden, plain timeout error. Claim link still opens once in
  browser to connect free Playit account (phone or computer).
- Advanced live data every 1s: server RAM (RSS), server CPU% of phone
  and of 1 core, system RAM used/free, battery temperature/charge and
  CPU/SoC thermal-zone temperature when the phone exposes them.

## 0.1.7 — libc++_shared + Playit daemon/CLI fix (2026-12-24)

- Phone 0.1.5 logs: `dl failure on line 532`, `failed .../lib/server/libjvm.so, because dlopen failed`, exit 6 on all JVM routes, plus Playit IPC socket/secret error.
- Root cause JVM (verified by downloading the exact JRE25 tarball and readelf): flat `lib/` layout, and the tarball ships NO `libc++_shared.so`, yet `libjvm.so`, `libjava.so`, `libjli.so` and `bin/java` all DT_NEEDED it. Bundled Android NDK r27c arm64 `libc++_shared.so` (sha256 f9992c4b...) in jniLibs, nativeLibraryDir first in LD_LIBRARY_PATH, launcher dlopens it by absolute path before libjvm, `java.library.path` set. Symbol check: r27c libc++ covers libjvm/libjava/libjli C++ undefined symbols (rest from bionic libc).
- Root cause Playit: bundled `libplayit.so` is playitd daemon v2, bare launch used nonexistent default socket/secret paths. Now explicit app-private `--socket-path/--secret-path/--log-path`, stale socket removed, bundled `playit-cli` v2.1.1 aarch64 as `libplayitcli.so` (sha256 52560eb0...) runs `setup` against the socket to print the claim link; claim/address parsed from daemon+CLI.
- APK grows (~18 MB native libs). Still needs on-phone retest: Leaf Done, Playit claim.

## 0.1.6 — Easy auto 75% + big buttons (2026-12-24)

- Easy setup: kids press Play, then just Running status + address.
  No sliders/logs/jargon in Easy (Advanced unchanged).
- Automatic Easy RAM = 75% of currently free (maximum) RAM, measured
  fresh at Play press (test phone 1597 MB free -> 1197 MB), and
  automatic CPU = 75% of cores rounded up (8 cores -> 6).
- Big Easy Start/Stop buttons (76dp, 20sp) and larger Running/address.

## 0.1.5 — JVM actually starts + Easy/Advanced (2026-12-24)

- Phone test 0.1.4 still died `Permission denied` exec'ing
  `jre25/bin/java` in an auto-restart loop. Diagnosis: the libjli
  `JLI_Launch` route re-execs `bin/java` (blocked by W^X), tar
  extraction never preserved modes and an already-extracted JRE
  skipped chmod, and launcher printf logs were buffered/lost.
- Fix: native launcher now dlopen()s `lib/server/libjvm.so` and
  calls `JNI_CreateJavaVM` + jar Main-Class directly (execs nothing
  downloaded), unbuffered write(2) logs, routes tried in order
  (launcher -> direct Java -> linker64) with diagnostics logged,
  chmod always applied, symlink-aware extraction, Geyser cached,
  auto-restart only after a server that ran >=60s (no crash loop).
- UI: start screen Easy setup vs Advanced. Easy = server name +
  Minecraft version + Play, simple survival, tunnel/Bedrock/RAM
  automatic, no Leaf/Java/RAM/plugins/logs jargon. Advanced = all
  options, console logs slide sideways + scroll old logs with
  auto-scroll toggle. Mode remembered.
- Still needs on-phone retest for Leaf Done/Playit claim.

## 0.1.4 — W^X exec fix, server actually starts (2026-12-24)

- Real-phone test (Android 10, arm64): downloads OK, start failed with
  `Permission denied` exec'ing downloaded `jre25/bin/java`, and Playit
  died in linker64 with `unexpected e_type: 2` (static ET_EXEC binary;
  linker64 only accepts PIE/ET_DYN). Root cause: Android 10+ W^X —
  apps targeting SDK 29+ may not execve() files from their data folder.
- Fix, layered: (1) native JVM launcher `libjvmlauncher.so` packaged in
  jniLibs (extractNativeLibs, nativeLibraryDir stays executable) that
  dlopen()s the downloaded JRE's `libjli.so` and calls `JLI_Launch`
  in-process — the PojavLauncher/Amethyst route, no downloaded file is
  execve()d; source in `native/`, exit 127 falls back to direct Java.
  (2) Playit agent bundled as jniLibs `libplayit.so`
  (playit-linux-aarch64 v2.1.1, sha256-verified) instead of a
  downloaded binary. (3) `targetSdk 28` (Termux route) so direct exec
  of downloaded Java/Pumpkin keeps working for sideload/GitHub
  installs; Play Store would require a recent targetSdk and the
  launcher-only route. (4) linker64 is now only a last resort and
  only for PIE (ET_DYN) binaries, never for static ET_EXEC.
- APK grows to ~16 MB (bundled Playit). Still needs the on-phone
  retest: Leaf Done/TPS, Playit claim, Pumpkin boot.

## 0.1.3 — Leaf download HTTP 403 fix (2026-12-24)

- Leaf downloads failed with `HTTP 403 .../versions/26.1.2/builds/latest`.
  Cause: Cloudflare in front of `dl.leafmc.one` blocks plain app
  User-Agents (verified live: `PatatasMC/0.1.2 (...)`, curl, Dalvik and
  Java UAs all got the Cloudflare challenge page; the endpoint itself is
  correct). Downloader now sends the standard Mozilla-compatible UA
  `Mozilla/5.0 (compatible; PatatasMC/0.1.3; Android)`, verified 200 for
  the versions list and `builds/latest` of all 9 Leaf versions
  (26.3–1.21.4) plus the jar host `dl-data.leafmc.one`.
- HTTP errors now include a short server hint instead of only the code.

## 0.1.2 — RAM slider max-max (2026-12-24)

- RAM slider maximum is now ALL currently free RAM exactly as Android
  reports it (test phone: 1597 MB free → slider max 1597 MB, not the
  1536 MB 256-step rounding from 0.1.1). 1 MB steps, no hidden reserve.
  Above the recommended heap (1024 MB on that phone) the out-of-memory
  warning still shows instead of blocking the choice.

## 0.1.1 — version picker + RAM + plugin search (2026-12-24)

- Version picker now shows ALL Leaf versions from the official API
  (9 on 2026-12-24: 26.3, 26.2, 26.1.2, 1.21.11, 1.21.8–1.21.4),
  supported and old/unsupported clearly labelled with Java version;
  same list built in so it is complete offline/before the fetch returns,
  with a status line showing how many versions loaded. Tolerant parsing:
  one odd API entry no longer drops the whole list.
- RAM slider no longer hard-capped at the safe value: it goes up to near
  free RAM (test phone 3673 MB total / 1597 MB free: recommended 1024 MB,
  slider max 1536 MB). Above recommended shows a warning (Android may kill
  the server, out of memory) instead of blocking. Heap starts at Xms 512 MB.
- Chunky included in the one-tap plugin list, plus a custom plugin search
  box: type any name, search Modrinth (Paper/Spigot/Bukkit), pick a result,
  matching build downloads/installs automatically (sha512-verified).

## 0.1.0 — MVP (2026-12-24)

- One-tap Leaf server on ARM64 Android, live version picker from the Leaf API
  (Java 21 for 1.21.x, Java 25 for 26.x, Android OpenJDK auto-download)
- Pumpkin (Rust) experimental engine via its official Android ARM64 binary
- Bedrock cross-play one tap (Geyser + Floodgate)
- Free public address via Playit.gg tunnel, LAN address, port-forward fallback
- One-tap Modrinth plugins, hash-verified
- RAM/CPU sliders capped by real free memory so Android stays alive
- Console, commands, foreground service, wake lock, EULA gate
- No account, local only: whitelist/Players, world backup/restore/import,
  file manager with config editor, update checker (Leaf/plugins/Pumpkin)
- Auto-restart on crash (max 3), battery/thermal warnings, plain-language
  crash explanations, feedback/problem button via mail app (opt-in device info)
- Native ARM64 only (Java/Pumpkin/Playit), ARMv8 tuning per RAM/cores,
  no Linux emulation/proot/Termux inside
- No ads, no premium, GPL-3.0, no Minecraft binaries in the APK
- Debug APK built + signature-verified 2026-12-24 (6.2 MB); real-phone
  test still pending, see docs/TESTING.md
