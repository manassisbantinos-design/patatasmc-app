# Geyser / Bedrock audit (2026-12-25)

Code-read audit of Bedrock support in PatatasMC. No APK built, nothing
published. Phone evidence so far: Leaf 26.1.2 boots with Geyser ready
(Done 81.9s, TPS 20.0, idle 335MB, Huawei P Smart S). **No Bedrock
client join (LAN or outside) is verified yet** — that stays the gate.

## What is solid

- **Leaf path**: `Installer.ensureBedrock` installs Geyser-Spigot +
  floodgate-spigot from official `download.geysermc.org` v2 latest,
  each jar independently, weekly refresh to `.new` with validation,
  stale jar kept on update failure. Cached starts log "no download".
- **Config seed**: `plugins/Geyser-Spigot/config.yml` pre-seeded with
  `bedrock.address 0.0.0.0`, `bedrock.port 19132`,
  `remote.auth-type: floodgate` (`YamlGuard.GEYSER_SEED`), so Bedrock
  players join with only a Bedrock/Microsoft account, no Java account.
  Broken Geyser config is backed up and re-seeded by YamlGuard.
- **Default on**: `bedrock = true` default, Easy mode forces it on.
- **Ports**: Java 25565 TCP, Bedrock 19132 UDP consistently in
  `PortForward`, UPnP mappings, manual router steps, copy-address
  buttons (LAN), public-IP text.
- **Log hygiene**: Floodgate language warning, Netty MAC warning and
  Geyser libdatachannel native-lib frames collapse to one plain note
  each; real ERROR/Caused-by lines are never hidden.
- **Wake**: wake lock + WifiLock cover the server process, so the UDP
  listener should survive screen-off (phone test pending).

## Risks, prioritised

### 1. Bedrock toggle OFF does not remove Geyser on Leaf (bug)
`ensureBedrock` jars are unmanaged: they are not in
`plugins/.patatasmc-managed`, so `installPlugins` cleanup never
deletes them. Turning Bedrock off and restarting Leaf leaves
Geyser+Floodgate loaded and 19132 listening. The toggle lies.
Fix: when `config.bedrock == false` on Leaf, delete (or rename to
`.disabled`) `Geyser-Spigot.jar` + `floodgate-spigot.jar`, keep the
config folders and Floodgate `key.pem` so re-enabling is instant.
Same check for Fabric: there geyser/floodgate ARE managed mods, so
cleanup works — verify on phone.

### 2. Fabric Bedrock has no config seed (likely broken auth)
Fabric installs `geyser` + `floodgate` mods from Modrinth, but nothing
seeds `config/Geyser-Fabric/config.yml`. Geyser's default
`auth-type: online` means every Bedrock player also needs a paid Java
account — the opposite of the app promise. Fix: seed the same
`GEYSER_SEED` at `config/Geyser-Fabric/config.yml` before first start
(and re-seed on YamlGuard repair for that path too). Also confirm the
Modrinth `geyser`/`floodgate` slugs resolve to the Fabric builds for
each supported MC version; a missing build currently only logs
"skipped" and Bedrock silently does not exist.

### 3. NeoForge / Pumpkin: Bedrock promised in UI, absent in engine
NeoForge logs "not automatic; use Leaf or Fabric" but the Bedrock
switch and Easy mode still imply it works; Pumpkin Bedrock is WIP
upstream. Fix: hide/disable the Bedrock switch (with one-line reason)
for NeoForge/Pumpkin, or implement Geyser-NeoForge mod + seed at
`config/Geyser-NeoForge/config.yml`. Do not ship a silent no-op.

### 4. Outside Bedrock join needs a second Playit UDP tunnel — manual
The app creates/claims the agent and tells the user to make a Java
tunnel to 127.0.0.1:25565 "(and UDP 19132 for Bedrock)" in the Playit
dashboard. Kids will miss the UDP half: Java friends join, Bedrock
friends time out, no in-app signal which half is missing. The single
Copy/Share address is the Java tunnel address only. Fix options, in
order: (a) detect/report both tunnel addresses from Playit IPC and
show Java + Bedrock addresses separately; (b) until then, explicit
in-app checklist text "Bedrock outside needs its own UDP tunnel" next
to the address. Port-forward mode already documents both ports.

### 5. Version skew: Geyser "latest" vs pinned/old Leaf
Geyser/Floodgate always track latest, but the app also runs old Leaf
(e.g. 26.1.2 kept for existing worlds) and multiple MC versions.
Latest Geyser may drop old protocol support or require a newer Java
server version, breaking Bedrock after a weekly refresh with no
rollback. Fix: record installed Geyser/Floodgate build + date, keep
previous jar as `.bak` on refresh, and if Geyser fails to enable,
log a plain "Bedrock failed to start, Java still works" line instead
of burying it. Longer term: pin Geyser build per MC version.

### 6. Security defaults around Floodgate
- `online-mode` follows the cracked toggle; with cracked ON +
  Floodgate, anyone who knows the address can join as any Java name.
  The offline-mode log note warns once; Easy mode hides logs. Keep
  whitelist/AuthMe guidance visible in Easy when cracked is on.
- Floodgate `key.pem` (in `plugins/floodgate/`) is the Bedrock auth
  secret: backups/exports must not silently share it. Check backup
  zip + share flow excludes or warns. Never log it.
- Bedrock username prefix (default `.`) means whitelist entries for
  Bedrock players need the prefix — document in whitelist UI text.

### 7. Resource cost unmeasured
Geyser adds RAM/CPU per Bedrock player (protocol translation, chunk
conversion). Idle 335MB baseline includes Geyser ready but zero
Bedrock players. Measure: 1 Bedrock player exploring, RSS + TPS +
temp on Kirin 710, before claiming Bedrock is "free" on 4GB phones.
RAM slider recommendation already mentions Bedrock overhead; verify
the number against measurement.

### 8. Console/consoles
Xbox/PlayStation/Switch Bedrock cannot type custom server addresses
without DNS tricks; app copy should say "phone/Windows Bedrock" so
kids do not expect console join to just work.

## Phone test matrix (next batch APK)

- [ ] Leaf, Bedrock ON: Bedrock phone joins LAN `192.168.x.x:19132`,
      no Java account, spawns, breaks/places, chat both ways
- [ ] Leaf, Bedrock OFF after ON: 19132 closed, Geyser not in plugin
      list (risk 1 fix), Java join still works; ON again reuses cache
- [ ] Fabric, Bedrock ON: config seeded, Bedrock LAN join works
      (risk 2 fix); missing-build version logs clearly
- [ ] Playit: Java tunnel + UDP 19132 tunnel, outside Bedrock join;
      screen off 60 min, Bedrock rejoin still works (WifiLock)
- [ ] Port-forward/UPnP: outside Bedrock join via public IP:19132 UDP
- [ ] Whitelist ON: Bedrock player blocked, then allowed with
      `.`-prefixed name
- [ ] Cracked ON + Bedrock: join works, warning visible in Easy
- [ ] 1 Bedrock + 1 Java player, 15 min explore: TPS, RSS, temp
- [ ] Geyser weekly refresh: updated jar boots, `.bak` rollback path
- [ ] NeoForge/Pumpkin: Bedrock switch hidden/explained (risk 3)

## Verdict

Leaf LAN Bedrock is close: install, seed, ports and logs are right;
the missing proof is an actual Bedrock join. Toggle-off removal,
Fabric seed, and the Playit UDP half are the three fixes that decide
whether "Java + Bedrock, easy" is true for kids. No gain or
compatibility claim until the matrix above passes on the Huawei.

## Fixes applied 2026-12-25 (local, phone-unverified)
- Leaf toggle OFF parks Geyser/Floodgate jars as .disabled
  (19132 closes); ON restores from cache, no re-download.
- Fabric config/Geyser-Fabric/config.yml seeded floodgate auth.
- Weekly refresh keeps .bak rollback jar.

## Fix wave 2026-12-25 (local, phone-unverified)

Risks 1, 2, 5(.bak) implemented; risk 4 app half done (per-port
Playit addresses). NeoForge/Pumpkin switch-hiding, key.pem backup
exclusion, whitelist prefix text, resource measurement still open.

## Usable wave 2026-12-25 (local, phone-unverified)
- Whitelist prefix text done: Players dialog explains Bedrock
  .Name; name validated (optional dot + 1-16 word chars).
- Bedrock copy says phone/Windows (console custom-address
  limit) in switch text; key.pem already excluded from world
  backups (Extras.kt) and save slots keep config/key on
  toggle-off. Resource measurement still phone-gate only.

## Re-audit 2026-12-28 23:23 (TUNNEL-GEYSER, code-read + web, phone-unverified)

Verified still true: Leaf toggle-off parks jars (`Installer.kt:414-471`),
Fabric seed (`Installer.kt:474-483`), `.bak` on weekly refresh
(`Installer.kt:368-395`), NeoForge/Pumpkin switch now disabled with
reason (`MainActivity.kt:561-567`, risk 3 UI half CLOSED), whitelist
`.` prefix + console copy done, `key.pem` excluded from world backup
(`Extras.kt:69`; `plugins/floodgate/` is not in the world zip at all),
key never copied into Geyser folder and never logged — correct:
same-server Geyser reads Floodgate's key itself, a spare copy in the
Geyser folder is a documented failure cause. Do NOT "fix" by copying.

### NEW BUG A (highest): NetherNet needs TCP 19132 too, app forwards UDP only
Current Geyser (Bedrock 26.60+/NetherNet, default `transport:
nethernet` in new configs) uses the Bedrock port over **both TCP
(signaling/discovery) and UDP (gameplay)** — official Geyser setup:
"Geyser uses it over both TCP and UDP; no other program can use the
Geyser port over either protocol" (geysermc.org/wiki/geyser/setup).
App assumes UDP-only everywhere: `PortForward.kt:36-39` mappings
(25565 TCP + 19132 UDP), `PortForward.manualSteps` step 4,
`MainActivity.kt:387,1272,1381` copy, Playit guidance
`ServerEngine.kt:1371-1373,1678-1682` + `Installer.kt:963`
("UDP tunnel to 19132"). LAN join unaffected; **outside Bedrock via
Playit/port-forward/UPnP will likely fail or half-connect** if the
installed Geyser generated a nethernet config. Fix (parent, code):
add 19132 TCP mapping/manual step/UI copy; Playit guidance = TCP
**and** UDP tunnels to 127.0.0.1:19132 (check Playit free 4-port
budget: 25565 TCP + 19132 TCP + 19132 UDP + voice 24454 UDP = 4,
exactly the free cap — voice then needs Premium or drop voice);
first confirm on phone which `transport:` the generated
`plugins/Geyser-Spigot/config.yml` actually has.

### NEW BUG B: seed uses old `remote:` section; valid-but-wrong config never repaired
`YamlGuard.kt:340-347` `GEYSER_SEED` writes `remote: auth-type:
floodgate`; current Geyser renamed the section to `java:` (Geyser
rewrites old files itself and recent builds auto-enable floodgate
when the plugin is detected, so fresh installs probably survive —
unproven on phone). Worse: seed is write-only-if-absent
(`Installer.kt:407-408` Leaf, `:478-479` Fabric) and YamlGuard only
re-seeds *broken* YAML (`YamlGuard.kt:318-328`). A valid existing
config with `auth-type: online` (pre-seed install, user edit,
migration that dropped the value) stays wrong forever: Bedrock
players asked for a Java account, no log line explains it. Fix:
on start, if config exists, parse/patch `java.auth-type` (and
`bedrock.port`) to floodgate/19132, or at minimum log a plain
warning when auth-type != floodgate; update seed to `java:`.

### NEW BUG C: Bedrock download failure kills whole Leaf start
`ServerEngine.kt:389` calls `Installer.ensureBedrock` unguarded;
first-install `Net.download` throw (`Installer.kt:399-401`)
propagates to the start catch (`ServerEngine.kt:739-743`) =>
Phase.FAILED, Java server never boots. Offline first start with
Bedrock ON (default) = dead app instead of Java-only + clear note.
Fix: catch in ensureBedrock call site, log "Bedrock unavailable
(download failed), Java still works", continue boot. Same shape
check for Fabric mod install failure.

### Still open from before
- Risk 5 half: `.bak` exists but no auto-rollback — restore only
  when live jar corrupt/missing (`Installer.kt:359-364`); a latest
  Geyser that loads-but-breaks join has no in-app rollback.
- Risk 7: per-Bedrock-player RAM/CPU still unmeasured.
- No Bedrock join (LAN or outside) phone-verified yet. Gate stands.

## Phone Bedrock join test checklist (concrete, in order)
Pre: Leaf, Bedrock ON, cracked OFF first run, whitelist OFF,
server Done in console; note Geyser/Floodgate versions from log.
1. [ ] Inspect generated `plugins/Geyser-Spigot/config.yml`:
       record `transport:`, `bedrock.port`, `java:`/`remote:`
       `auth-type:` — decides Bug A/B severity. Screenshot it.
2. [ ] LAN: second phone/Windows Bedrock (Microsoft account, NO
       Java account), same Wi-Fi, Add Server = phone LAN IP,
       port 19132. Expect: join <60s, name shows `.Name` in
       console/tab, spawn, break/place, chat both ways, /list.
3. [ ] Rejoin after server restart (key.pem reuse, no re-auth loop);
       then Bedrock OFF restart => join must fail/timeout, ON
       restart => join works from cache, airplane-mode ON restart
       => still works (cached jars, Bug C not triggered).
4. [ ] Airplane-mode FIRST install (clear Geyser jars or fresh
       profile): Bedrock ON start must boot Java-only with clear
       note, not FAILED (Bug C regression test).
5. [ ] Whitelist ON: Bedrock blocked; add `.Name`; join works.
       Cracked ON + Bedrock: join works, Easy warning visible.
6. [ ] Outside Playit: create 25565 TCP + 19132 UDP (+19132 TCP if
       step 1 says nethernet) tunnels to 127.0.0.1; friend on
       mobile data (different network) joins Bedrock via app-shown
       Bedrock address; Java friend joins simultaneously.
7. [ ] Outside port-forward/UPnP: same friend via public IP:19132.
8. [ ] Screen off 60 min (charging), Bedrock rejoin + Java rejoin.
9. [ ] 1 Bedrock + 1 Java, 15 min explore new chunks: record TPS,
       RSS, temp, disconnects (risk 7 numbers).
10. [ ] Fabric repeat steps 2+5 once. NeoForge: switch greyed.
Record per step: pass/fail, exact Bedrock error text, console lines.
