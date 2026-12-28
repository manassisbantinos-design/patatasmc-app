# Rust engine choice (checked 2026-12-24)

Requirement: light phones, updated/maintained, **native Android ARM64**
binary (no Linux emulation, no proot/Termux inside the app).

| Project | State Dec 2026 | Android ARM64 | Verdict |
|---|---|---|---|
| **Pumpkin** | Active, release 0.3.0 (12 Dec 2026) for Minecraft 26.4, ~13k stars, GPL-3.0, plugin API, Bedrock WIP | **Official `pumpkin-aarch64-android` binary** in every release | **Chosen** |
| Horizon | Whole-game Rust rewrite (client+server), repo created Oct 2026, very active, MC 26.3 | No Android server binary found; young, unproven | Watch, do not ship yet |
| SteelMC | Pre-alpha, survival incomplete, no plugins, release 18 Dec 2026 | No Android binary found | Too early |
| FerrumC | README: "isn't actively maintained", MC 1.21.8, last release Feb 2026 | Linux ARM64 only | Skip |
| Valence | Framework for custom servers, not a vanilla server; last release 2022 | n/a | Wrong tool |

Pumpkin is the only Rust Minecraft server that is simultaneously maintained,
current-version, and shipping a native Android ARM64 build. The app always
downloads the **latest** Pumpkin release from GitHub and verifies its
sha256, so the Rust option stays updated without an app update. The update
checker also reports the latest Pumpkin tag.

Honest limits: Pumpkin is pre-1.0, vanilla mechanics incomplete (mobs,
villagers, advancements WIP), Bedrock WIP, worlds may break between
versions, and Bukkit plugins do not run on it. That is why Leaf is the
default and Pumpkin is labelled experimental in the GUI — but for a light
phone with few players it idles around ~100 MB RAM instead of gigabytes.
