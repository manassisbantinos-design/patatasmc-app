# PatatasMC

**Free, open-source Minecraft server on your Android phone. No ads, no premium, no locked tunnel.**

PatatasMC turns an old (or current) ARM64 Android phone into a real Minecraft
server your friends can join from anywhere — Java Edition and Bedrock
(phone/console) together.

## Why

Existing phone-hosting apps lock the useful parts behind premium: permanent
address, unlimited public sessions, no ads. PatatasMC does the opposite:

- **Free public address** through a [Playit.gg](https://playit.gg) tunnel —
  no port forwarding, no premium tier from us.
- **No ads, ever.** Nothing to unlock.
- **Open source (GPL-3.0).** Read it, fork it, improve it.
- **One tap for kids:** pick a name, press **Create & Start**, share the address.
  No Termux, no commands, no code.

## Features (0.3.3, batch prep — no APK yet)

- **Leaf server** (fast Paper fork) by default, version picker fed live from
  the official Leaf API. Leaf 1.21.x runs on Java 21, Leaf 26.x on Java 25 —
  the matching Android OpenJDK runtime is downloaded automatically.
- **Pumpkin** (Rust server, very light, experimental) as an alternative engine,
  using its official Android ARM64 binary.
- **Fabric + NeoForge** engines for **mods and Modrinth modpacks**
  (.mrpack install with hash-verified files), curated mods plus search
  for any mod matching your engine.
- **Guided setup** for kids (name, version, Play, Connect free, share
  address) and an Advanced mode with settings sections.
- **Simple Voice Chat** and **squaremap** live-map toggles.
- **Local web dashboard** (same Wi-Fi, token link): status, console,
  commands from any browser. No account, no cloud.
- **Import your world / map** (Advanced): pick a zip or a whole
  folder from the phone; level.dat is validated, region/datapacks/
  playerdata are kept, and the current world is backed up first.
- **Cloud backup** by sharing a world backup zip to Drive/Files.
- **Save slots** like a videogame: named snapshots of the world +
  playerdata + config on the phone; load one any time (current world
  is backed up first). Easy has a simple Saves button, Advanced the
  full manager (rename/delete).
- **Saved downloads are reused**: Java, server, plugins/mods, Geyser
  and friends download once, then every later start reuses the saved
  files — console says `[PatatasMC] Using cached … (no download)`.
  The world is likewise reused, never regenerated on re-entry.
- **Auto-sleep** after 15 empty minutes; joining the address wakes
  the server again.
- **Bedrock cross-play** one tap: Geyser + Floodgate, so phone/console players
  join the Java server on port 19132.
- **Plugins** one tap from Modrinth (ViaVersion, LuckPerms, EssentialsX,
  Vault, GriefPrevention, AuthMe, SkinRestorer, Chunky, CoreProtect,
  WorldEdit), matched to your Minecraft version and hash-verified — plus a
  **search box for any plugin**: type a name, pick from Modrinth results,
  it downloads and installs automatically.
- **RAM and CPU sliders** that respect the phone: the app shows free RAM, a
  recommended heap, and lets you go up to ALL free RAM (max-max) with a clear
  out-of-memory warning above the recommendation (warn, not block).
- **Playit.gg tunnel** for a free public address (read from the agent
  IPC and stored, so Running/Copy show it instead of the LAN IP),
  plus LAN address for same-Wi-Fi play and router port-forwarding
  as a fallback.
- **Patatas OpenJDK boost:** AppCDS class cache (built on first full
  boot, reused after, no download), G1 conditional card marking and
  idle periodic GC that hands RAM back to Android. FerriteCore stays
  a Fabric/NeoForge mod — putting it into Leaf means a Leaf fork;
  see [docs/FERRITE-LEAF.md](docs/FERRITE-LEAF.md).
- **Leaf phone optimizations** applied once, then your edits win:
  async pathfinding/mob spawning/chunk send/entity tracker with
  phone-capped threads, DAB, Paper chunk caps. No parallel world
  ticking or mob-spawn cuts.
- **Console** in the app, server commands, foreground service with a Stop
  notification, wake lock, battery-optimisation exemption prompt.
- Offline/cracked mode toggle (off by default, clearly labelled less safe),
  with AuthMe in the plugin list for login passwords.
- **Updates keep everything:** install the new APK over the old one
  (do not uninstall first) and your world, plugins, files, settings and
  already-downloaded Java/server stay put — valid caches are reused,
  nothing re-downloads.
- **No account, local only.** Unlike premium phone-hosting apps, nothing here
  needs an account or a subscription: the server, world, backups and settings
  live on the phone. (Playit only needs its free account if you want the
  public tunnel; same-Wi-Fi play needs nothing.)
- **Whitelist + Players button:** invite-only mode, add friends / make OP
  without typing commands.
- **World backups, restore and import** (zip on the phone), a simple
  **file manager** with a text editor for config files, and an
  **update checker** for Leaf/plugins.
- **Auto-restart on crash** (max 3), **battery/thermal warnings** in plain
  language, and **crash explanations** a kid can act on ("ran out of RAM",
  "port already used", …) instead of raw stack traces.
- **Feedback / problem button:** opens your own mail app addressed to the
  maintainer — no account, no backend, nothing sent until you press send.
  Device details are included only if you tick the box.
- **Native ARM64 only:** the Java runtime, Pumpkin (Rust) and Playit agent
  are all native ARM64 processes. No Linux emulation, no proot, no Termux
  inside the app, no x86 translation. ARMv8 tuning (GC threads, heap,
  Tokio/Rayon workers) follows your RAM/core sliders — see
  [docs/ARM64.md](docs/ARM64.md) and [docs/RUST.md](docs/RUST.md) for why
  Pumpkin is the Rust engine and why Corretto/GraalVM cannot run on Android.

## Requirements

- Android 9 or newer, **ARM64** phone (almost every phone since 2016).
  32-bit phones cannot run modern Minecraft servers.
- 3 GB RAM minimum, 4–6 GB recommended. Keep the phone **charging** and on
  Wi-Fi; hosting is heavy work and phones get warm.
- First start downloads about **150 MB** (Java + Leaf + Geyser/Floodgate +
  Playit). Pumpkin is about **225 MB** on its own. After that, everything is
  cached on the phone.

## How it works

The APK itself is small and contains **no Minecraft binaries**. On first
start the app downloads each piece from its project's official source and
verifies checksums where the project publishes them:

| Piece | Source | Licence |
|---|---|---|
| Leaf server jar | `dl.leafmc.one` v3 API (sha256) | GPL-3.0 |
| Android OpenJDK 21/25 | AngelAuraMC/Amethyst builds (sha256) | GPL-2.0 + Classpath Exception |
| Geyser + Floodgate | `download.geysermc.org` v2 | MIT |
| Pumpkin Android ARM64 | Pumpkin-MC GitHub releases (sha256) | GPL-3.0 |
| Playit agent aarch64 | playit-cloud GitHub releases (sha256) | BSD-2-Clause |
| Plugins | Modrinth API (sha512) | per plugin |

You accept the [Minecraft EULA](https://www.minecraft.net/eula) in the app
before the first start. PatatasMC is **not an official Minecraft product.
Not approved by or associated with Mojang or Microsoft.**

### Playit first-time setup (once)

1. Start the server with the tunnel switch on.
2. Tap **Open Playit claim** and connect the agent to a free Playit account.
3. In the Playit dashboard create a **Minecraft Java** tunnel to
   `127.0.0.1:25565`. For Bedrock, add a **UDP** tunnel to `127.0.0.1:19132`.
4. Share the public address the app shows (e.g. `*.tun.ply.gg`);
   Copy address copies that public address, not the LAN IP. Once
   claimed, the button shows Connected instead of claim again.

## Building

See [docs/BUILDING.md](docs/BUILDING.md). Short version: JDK 17, Android SDK
34, `./gradlew assembleDebug`.

## Status / honesty box

Status as of 2026-12-26 22:44 EET: **not proven usable/stable
(~65% usable / ~35% stable estimate, unchanged).** 0.3.0 was
phone-verified (Leaf Done, TPS 20, Geyser ready); 0.3.3 is
staged locally with further unpushed fixes, **no APK yet**,
phone-unverified, and nothing is published. Paired forks:
Patatas Leaf CI #38 green at `b8e62a5`, Patatas Java CI #26
green at `d8f765e5508c` — CI green is not boot/gain proof, and
their licence choice is still a pre-publish blocker.
**No publish without Manassis approval.** What still needs a
real phone test is listed in [docs/TESTING.md](docs/TESTING.md).
Do not trust a "works on all phones" claim from anyone,
including us, until that checklist is green.

## Licence

GPL-3.0 — see [LICENSE](LICENSE). Downloaded components keep their own
licences (table above).
