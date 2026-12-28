# UI polish audit — 2026-12-25 (code-read, not phone-proven)

Scope: `activity_main.xml` (1133 lines, 85 ids, 94 hardcoded texts) +
`MainActivity.kt` setMode/renderState. No APK built for this audit.

## Already good
- Easy mode truly hides Advanced container, device/version-status jargon,
  feedback; big 80dp Play/Stop, 19sp; mode toggle shows selected state.
- Contrast passes WCAG AA: body #D7E4DC on #18211C = 12.6:1, muted
  #7E9286 = 5.0:1, accent #4ADE80 = 9.2:1, white on primary = 5.4:1.
- Touch targets: 22 views minHeight 48dp, 10×52dp, 4×56dp; only 5 at
  40dp (below 48dp guideline — find & raise in next batch).
- English-only public UI, no Greek strings; disclaimer in footer.

## Fix in next batch (ranked)
1. **Accessibility zero**: no `contentDescription`, no
   `announceForAccessibility` anywhere. Status changes (Stopped→Running,
   address ready) are silent to TalkBack. Add live-region on statusText
   + announce on Done/address; contentDescriptions on icon-ish buttons.
2. **Small text**: 12 views at 12sp, 19 at 13sp, 1 at 11sp. Kids/parents
   on 4GB phones: raise hints to ≥13sp, footer 12→13sp. Easy hint 14sp OK.
3. **Hardcoded everything**: 94 texts in XML + more in Kotlin, strings.xml
   has only app_name; 20 hardcoded hex colors, no colors.xml/dimens.
   Blocks i18n + consistent theming. Extract strings/colors in one batch
   (mechanical, low risk) before Play Store.
4. **Emoji as icons**: 🥔📋📤🔗🎮⚙⚡🎙🗺🌐💤🔓📦🔎💬 — renders vary by
   OEM/font, TalkBack reads them verbosely. Keep 🥔 brand + 🎮 Saves;
   drop emoji from Advanced switch labels (⚡×12 is noise), keep text.
5. **Advanced density**: 12 boost switches + play-together + port-forward
   + world + plugins + console in one scroll. Add collapsible section
   headers (BOOSTS collapsed by default?) or sticky section chips.
   Long switch labels wrap to 3 lines — shorten, move detail to hint.
6. **Anti-xray switch is inverted** ("Anti-xray OFF" ON = protection off)
   — classic misread. Rename "Ore protection (anti-xray)", default ON,
   invert logic mapping carefully + migration of saved pref.
7. **Guided setup card** always shows in Easy even after first successful
   run; hide/collapse once address claimed + one Done seen.
8. **Hero card** takes ~1/3 screen in Easy before Play button; shrink in
   Easy after first run (title 32→22sp, drop feature lines) so Play +
   address fit without scroll on small phones.
9. **Toast-only feedback** (LONG) for copy/share/errors; add Snackbar with
   action where useful (e.g. address copied → Share). Dialogs: 15+
   AlertDialog sites, check destructive ones (load slot/delete/import)
   have clear title + consequence + cancel default focus.
10. **SeekBars** (RAM/cores/view/sim/chunky): no tick labels, value only
    in label text; add step snapping display + TalkBack value description.

## Verify on phone (next batch APK)
- Easy first screen: Play visible without scroll, Huawei P Smart S.
- TalkBack pass: status/address announced, switches readable.
- Font scale 1.3×: no clipped button text, switch labels wrap clean.
- Landscape: hero + status not pushing Play off-screen.
