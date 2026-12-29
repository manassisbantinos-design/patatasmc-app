# Playit tunnel audit (2026-12-25, terminal/code-read only)

Scope: `ServerEngine.kt` Playit supervisor/IPC, `Installer.ensurePlayit*`,
`ServerService.kt`, `MainActivity.kt` claim UI, `Models.kt` prefs.
No code changed, no APK built, nothing phone-proven in this pass.
Known-good baseline from phone: agent claimed, Java tunnel
`lotion-strike.tun.ply.gg` → 127.0.0.1:25565 existed, Running/Done shown.
Outside Java/Bedrock join still unverified.

## Solid

- Supervisor decoupled from Minecraft lifecycle: daemon crash → backoff
  relaunch (2→30s), setup CLI beside daemon with 30-min cap, 5-try setup
  cap, explicit Stop kills agent even mid-claim, claim-pending keeps agent
  online only in standalone Connect-free mode.
- Generation counter stops supervisor/setup/IPC loops on intentional stop;
  SIGTERM then SIGKILL escalation for playitd, CLI killed directly.
- Claimed state restored from prefs + secret-file presence, so claim does
  not loop on every app restart. Secret contents never read/logged; IPC raw
  lines never logged.
- Address discovery is layered: IPC subscribe snapshot/events
  (`display_address`+`destination`, prefers destination port 25565),
  daemon-log scan, stdout regex incl. `*.tun.ply.gg`/`*.ply.gg`/
  `*.joinmc.link`. Stored address survives restart and beats LAN in UI,
  Copy and Share.
- Bundled static-musl playitd + playit-cli v2.1.1 in jniLibs (W^X-safe),
  app-private socket/secret/log paths, string-patched `./resolv.conf` +
  `./hosts` with real Android DNS + public fallbacks.
- Foreground service + wake/Wifi locks cover Playit-only claim mode;
  tunnel failure never blocks server boot (LAN fallback logged).

## Risks, ranked

1. **Bedrock/voice tunnels invisible.** State holds one `playitAddress`.
   IPC picks the 25565 tunnel, else *first enabled* — so a Bedrock-only
   (UDP 19132) or voice (UDP 24454) tunnel would be shown/copied as the
   main address, and with several tunnels the Bedrock/voice addresses are
   never surfaced at all. Java+Bedrock friends cannot both get an address
   from the app today. Fix: per-port address fields (25565/19132/24454)
   from the same IPC walk; drop the first-enabled fallback.
2. **Manual dashboard step remains.** After claim the log/UI tell the user
   to create the Minecraft Java tunnel to 127.0.0.1:25565 (and UDP 19132)
   in the Playit dashboard by hand. No auto-create via IPC/API. This is
   the biggest Easy-mode friction and the likeliest "Connected but nobody
   can join" cause (wrong local IP/port typed in dashboard is also
   accepted: IPC checks only the destination *port* suffix, not
   127.0.0.1).
3. **Stale address never invalidated.** Stored `playitAddress` is only ever
   overwritten by a newer one. Tunnel deleted/disabled/recreated in the
   dashboard, agent removed from account, or secret revoked → app keeps
   showing/copying the dead address and "Connected". IPC snapshot with
   zero enabled tunnels should clear/flag it.
4. **`playitOnline` means socket exists, not cloud-connected.** Set true
   once `playitd.sock` appears; claim button/notification say "agent
   online / Connected" even if DNS/firewall blocks api.playit.gg.
   No external reachability/join verification anywhere.
5. **Claimed heuristic has no recovery.** `playit.toml` length >10 ⇒
   claimed forever, setup never re-runs, no reset/re-claim UI. Corrupt or
   partial secret, or account-side agent deletion, bricks the tunnel
   until app data is cleared (which also endangers world/saves).
6. **Claim link logged raw.** `handlePlayitLine` logs every daemon/CLI
   line verbatim (`[playit] $line`), including the
   `playit.gg/claim/...` URL — anyone with the log/console screenshot
   during the claim window can claim the agent to their account.
   Redact claim URLs before logging (UI already opens it directly).
7. **Unbounded daemon log + full-file read.** `playitd.log` is never
   rotated/truncated; `parsePlayitLogFile` does `readLines().takeLast(300)`
   — whole file into memory on every daemon start. Long uptime on a
   4GB phone = slow start/OOM risk. Tail-read + size cap.
8. **Crash-loop battery drain.** Backoff attempt resets as soon as the
   socket appears (`onHealthy`), so a daemon that creates its socket then
   dies loops every ~4s forever with wake/Wifi locks held. Reset backoff
   only after e.g. 60s alive; cap total restarts like setup's 5 tries.
9. **DNS resolver frozen at daemon start.** `resolv.conf` rewritten only
   in `runPlayitOnce`; Wi-Fi↔mobile switch or DNS change mid-session
   leaves stale servers until daemon restart. Also writes IPv6 DNS
   verbatim — untested with the musl resolver.
10. **Fallback download unpinned.** If bundled `libplayit.so` is missing,
    `ensurePlayit` downloads from the *latest* GitHub release and its
    asset pick can fall through to a `cli` asset as the daemon. Pin
    version + require `playitd` in the name; bundled path is the norm.
11. Minor: address regex on log lines can pick a Bedrock/voice address as
    the Java address (same class as #1); claim regex only matches
    `playit.gg/claim/`; destination parse via `substringAfterLast(":")`
    breaks on IPv6 destinations; `startPlayit` reads `playitGeneration`
    outside `playitLock` (narrow race with Stop→Start).

## Phone checklist (next batch, Huawei P Smart S)

- [ ] Fresh claim: Connect free → browser claim → address appears without
      manual dashboard tunnel creation, or exact manual step recorded.
- [ ] Outside Java join via `*.tun.ply.gg`; outside Bedrock join via its
      UDP tunnel address shown in app (needs fix #1 first).
- [ ] Delete/disable tunnel in dashboard → app stops showing it (#3).
- [ ] Airplane-mode start: UI must not claim "Connected" (#4).
- [ ] Screen-off 60 min: tunnel still joins from outside (WifiLock).
- [ ] Stop → agent offline in dashboard; Start → same address back.
- [ ] Log/console contains no claim URL (#6).

## Fixes applied 2026-12-25 (local, phone-unverified)
- Per-port Java/Bedrock/voice addresses, no first-enabled fallback,
  stale cleared when IPC shows tunnels but none for that port.
- Claim URL redacted in log; daemon log tail-read bounded 256KB.
- Backoff resets only after daemon alive 60s (crash-loop guard).
- IPC tunnel accepted only if destination is loopback
  (127.0.0.1/localhost/[::1]) with matching port.

## Fix wave 2026-12-25 (local, phone-unverified)

Risks 1, 3, 6, 7 implemented (per-port addresses, stale clear,
claim redaction, bounded tail read). Manual dashboard tunnel
creation, playitOnline semantics, re-claim recovery, crash-loop
cap, DNS refresh, pinned fallback still open.

## Usable wave 2026-12-25 (local, phone-unverified)
- playitOnline semantics in UI: Connected only while agent
  online; claimed+offline shows Reconnect and tap restarts
  the provisioned agent (no new claim, address kept).
- Crash-loop cap: supervisor gives up after 10 straight
  unhealthy daemon exits (60s healthy resets), logs retry
  via Play/Connect; generation captured inside playitLock.
- DNS resolver file is rewritten on every daemon (re)start,
  so a Wi-Fi change + reconnect picks up new DNS servers.
Still open: manual dashboard tunnel creation, re-claim
recovery, pinned fallback version.

## Re-audit 2026-12-28 23:23 (TUNNEL-GEYSER, code-read + web, phone-unverified)

Verified fixed since 2026-12-25: per-port IPC addresses + loopback-only
destination + stale clear (`ServerEngine.kt:1646-1685`), claim URL
redacted (`:1492-1496`), bounded 256KB log tail (`:1542-1556`),
crash-loop cap 10 + 60s healthy reset (`:1186-1204,1307-1311`),
fallback download requires `playitd` asset (`Installer.kt:982-988`,
still unpinned "latest" — risk 10 half-open), generation captured
inside lock (`:1168-1175`).

### NEW BUG D: regex fallback can overwrite Java address with Bedrock/voice one
`recordPlayitAddress` (`ServerEngine.kt:1425-1436`) unconditionally
sets `playitAddress` (the Java slot) + prefs from any address-shaped
text in daemon stdout (`:1511`) or log-file tail (`:1553-1556`),
with no port/protocol knowledge. A Bedrock/voice tunnel line scanned
before IPC connects (log scan runs at daemon start, `:1321`) shows/
copies the wrong address as Java until IPC next overwrites it; if
IPC is broken, it stays wrong. Fix: regex fallback only when no IPC
snapshot seen yet this run, and never overwrite an IPC-confirmed
address; or drop log-scan recording entirely (IPC + stored prefs
already cover it).

### NEW BUG E: IPC addrFor is protocol-blind (matters with NetherNet)
`addrFor(port)` (`ServerEngine.kt:1652-1658`) matches destination
port + loopback only, not tunnel protocol/type. With Geyser
NetherNet needing 19132 TCP **and** UDP (see GEYSER-BEDROCK-AUDIT
Bug A), `firstOrNull` may surface the TCP signaling tunnel as "the
Bedrock address" while UDP is missing (or vice versa), and a UDP
25565 tunnel would pose as Java. Fix: match protocol field from IPC
tunnel object if present; surface Bedrock only when required
protocol(s) exist, else log which half is missing. Needs one real
IPC snapshot dump (redacted) to confirm field names — phone task.

### Still open
Manual dashboard tunnel creation (risk 2, biggest Easy friction),
re-claim recovery (risk 5), `playitOnline` = socket exists not
cloud-reachable (risk 4; UI wording improved, semantics unchanged),
unpinned fallback version (risk 10 half). Outside join unverified.

## Tunnel alternatives vs Playit (free, no card, Android, UDP) — 2026-12-28
| Option | Free/no card | UDP 19132 | Friends install? | Android host feasibility | Verdict |
|---|---|---|---|---|---|
| **Playit (current)** | Free, 4 ports, persistent address | Yes, own tunnel | No — just address | Bundled static-musl agent already works | **Keep default.** Only option: public address + UDP + zero friend setup. Watch 4-port cap if NetherNet adds 19132 TCP (25565+19132TCP+19132UDP+24454 voice = 4). |
| Pinggy | Free, no signup, no card | Yes but CLI-only (beta); SSH carries TCP only | No | Poor: UDP needs Pinggy CLI (Node SDK = Linux glibc arm64, not Android bionic; no bundled binary), free tunnels die at **60 min** with new random port each time | Reject for Easy. Emergency Java-only via SSH would still need an SSH client in-app. 60-min re-share kills kids' use. |
| ZeroTier | Free Personal: 10 devices, 1 network, non-commercial | Yes, inside virtual LAN (multicast too, LAN discovery bonus) | **Yes** — every friend installs ZeroTier One, joins Network ID, host authorizes each device | Official Android app, but uses the single Android VPN slot (conflicts with any other VPN); cannot bundle/embed easily | Best **fallback** for a trusted small group if Playit down/CGNAT; not Easy default (per-friend install+authorize, 10-device cap, no consoles). |
| Tailscale | Free Personal: 6 users, unlimited devices/user, non-commercial | Yes inside tailnet; **Funnel (public) is TCP/TLS only, no UDP** | **Yes** — every friend needs account + app; sharing can limit to host device | Official Android app, same single-VPN-slot conflict | Fallback only, heavier than ZeroTier (accounts). No public Bedrock address possible via Funnel. |
Sources (checked 2026-12-28): pinggy.io pricing/UDP pages (free 60-min,
UDP via CLI beta), ZeroTier/Tailscale free-plan limits as listed
Nov-Dec 2026 (10 devices/1 network; 6 users). No signup/payment/keys
were created for this audit.

## Phone tunnel checklist additions
- [ ] Dump one redacted IPC snapshot: confirm protocol/type field
      names for Bug E fix; confirm Bedrock tunnel object shape.
- [ ] Create 19132 TCP+UDP Playit tunnels (if nethernet): app shows
      Bedrock address only when both exist; delete UDP half =>
      app/log says which half missing, Java unaffected.
- [ ] Daemon log containing Bedrock address first: Java slot never
      shows it (Bug D regression).
- [ ] Free-port budget: 4 tunnels coexist on free account or exact
      dashboard error recorded.
