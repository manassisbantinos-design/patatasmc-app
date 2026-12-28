# FerriteCore into Leaf — honest assessment (2026-12-25)

User request: "Όχι Fabric, στο Leaf" — FerriteCore's RAM saving inside
Leaf, not by switching engine to Fabric. Short answer: **there is no
toggle, plugin jar or config that does this.** FerriteCore is a
Fabric/NeoForge **coremod**: it uses Mixin to rewrite Minecraft
internals. Leaf is a Paper/Bukkit fork with no Mixin/mod loader, so
dropping the FerriteCore jar into `plugins/` does nothing (it is not a
Bukkit plugin) and bundling it would be fake. The only real route is
a **Leaf fork** that reimplements FerriteCore's server-side
optimisations as Leaf/NMS patches. That is a separate project
(scaffold: `~/workspace/patatas-leaf/`), not an app build.

## What FerriteCore actually does (server-relevant parts)

From FerriteCore's own `summary.md` (branch `26.1`, MIT licence).
Most of its headline savings are **client-only** (model predicates,
multipart models, baked quads, ModelResourceLocation strings — a
dedicated server never loads those). The server-side parts are:

1. **BlockState neighbours (`fastmap`)** — vanilla keeps a
   `Table<Property, Comparable, State>` per blockstate for
   `StateHolder#with(...)`; FerriteCore replaces it with one compact
   `FastMap` (multi-dimensional array / bitmask) per block.
   Modpack figure ~600 MB → ~7 MB. **This is the main prize.**
2. **BlockState property storage** — each state stores an
   `ImmutableMap<Property, Comparable>`; FerriteCore swaps in a
   FastMap-backed map. Modpack figure ~170 MB.
3. **BlockState cache deduplication (`blockstatecache`)** — identical
   collision/render `VoxelShape`s are interned instead of duplicated
   per state. Modpack figure ~200 MB.
4. **ThreadingDetector (`threaddetec`)** — one detector object per
   chunk section; FerriteCore replaces it with a byte field.
   10–15 MB, **disabled by default upstream** (rare races).
5. **Data components** (`datacomponents`, newer) — patched
   data-component map compaction.

## Expected gain on Leaf/phone (estimate, not measured)

The modpack numbers do **not** transfer: a vanilla-content Leaf
server has far fewer blockstates than a modpack. On the test phone
Leaf idles at ~335 MB RSS / TPS 20.0 (0.3.0, verified). Porting
(1)+(2) is estimated at **20–60 MB less heap (roughly 5–15% of idle
RAM)**, (3) maybe a further 10–30 MB. TPS gain: ~0 (FerriteCore is a
RAM optimisation, CPU impact near zero by design). The real value on
a 4 GB phone is headroom: fewer OOM kills, more view distance/players
for the same heap. Anyone quoting "600 MB saved" for Leaf is quoting
the modpack client figure.

## Smallest safe prototype patch

Port **only (1) FastMap neighbours**, behind a Leaf config flag
(`performance.ferrite-fastmap`, default off in prototype):

- New code in `leaf-server/src/main/java/org/dreeam/leaf/ferrite/`:
  a clean-room/MIT-attributed FastMap keyed by property-value indices.
- One minecraft-patch touching `net.minecraft.world.level.block.state.StateHolder`
  (neighbour table construction + `with(...)` lookup) and
  `StateDefinition` (building the per-block map once).
- No world-format change: blockstate IDs, palettes and saved chunks
  are untouched, so worlds stay vanilla/Leaf compatible both ways.
- Config off = exact vanilla code path, so A/B RAM measurement on
  the same world is one restart apart.

Then, only if the prototype measures well: (2) property storage,
then (3) shape interning. Skip (4) — upstream itself ships it off.

## Files/modules a fork touches

- `leaf-server/minecraft-patches/features/NNNN-Ferrite-fastmap.patch`
  (StateHolder / StateDefinition / BlockStateBase cache hooks).
- `leaf-server/src/main/java/org/dreeam/leaf/ferrite/` (FastMap,
  config, metrics logging of states/table bytes before/after).
- `leaf-server/src/main/java/org/dreeam/leaf/config/` (new flag).
- Build: paperweight — `./gradlew applyPatches` then the paperclip
  jar task; needs **JDK 25** for Leaf 26.1.2, network for Mojang/
  Paper dependencies, several GB disk, ~10–30 min first build on a
  desktop (estimate). This VM has JDK 17 only, so no fork build was
  verified here.
- App side (later, only with a verified fork jar): PatatasMC would
  download the Patatas Leaf build instead of stock Leaf, same
  cache/world/saves; that is an engine-source change, not a toggle.

## Risks

- **Plugin compatibility:** plugins using NMS reflection on
  StateHolder internals (rare, mostly optimisation/anti-xray plugins)
  can break; Bukkit API surface is unchanged.
- **Update burden:** every Leaf/Minecraft update means rebasing the
  patch onto new NMS; StateHolder changes upstream = manual merge.
  This is the real cost, not the first port.
- **Correctness:** a neighbour-lookup bug corrupts blockstate
  transitions (redstone, doors, fluids) in subtle ways; needs the
  FerriteCore FastMap test suite ported + a soak test world.
- **Licence:** FerriteCore is MIT (attribution required); Leaf/Paper
  is GPL-3.0 — compatible for a fork, keep notices.
- **World compatibility:** none expected (no format change), but a
  prototype must still prove load/save round-trip on a real world.

## Time estimate (estimate)

- Prototype patch (1) building + booting + RAM A/B on desktop:
  **1–2 weeks** of sessions for someone new to paperweight/NMS.
- Stable enough to ship in the app (tests, config, soak, rebase
  process): **3–6 weeks**. Ongoing per-Minecraft-version rebase:
  days each time.
- "Quick fork" in an afternoon: **not feasible honestly.** The
  scaffold in `~/workspace/patatas-leaf/` is the starting point,
  not a working fork.

## What Leaf already has (enabled in PatatasMC today)

Ferrite-inspired RAM discipline already shipping in the app, no fork
needed: compressed oops/class pointers + G1 string deduplication
(JVM), LZ4 region compression + network compression 128, DAB +
entity activation ranges + inactive villagers off, async
pathfinding/chunk-send/lighting with phone-capped threads, view 6 /
simulation 3 defaults with auto-TPS view lowering, and (0.3.2)
Patatas OpenJDK boost: AppCDS class cache + G1 conditional card
marking + idle periodic GC returning heap to Android.
