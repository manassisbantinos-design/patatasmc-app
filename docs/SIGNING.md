# Permanent APK signing key

Problem (2026-12-31 phone test): CI and local builds used different
debug keys, so a new APK would not install over the old one.
Uninstalling loses app data/world. Fix: ONE permanent key for
every build (debug and release), forever.

## How it works now (code-ready)

- `app/build.gradle.kts` reads `PATATAS_KEYSTORE`,
  `PATATAS_STORE_PASSWORD`, `PATATAS_KEY_ALIAS`,
  `PATATAS_KEY_PASSWORD` from the environment. If the keystore
  file exists, debug + release both sign with it. Otherwise the
  machine debug key is used (fork PRs, local dev without key).
- CI (`.github/workflows/build.yml`) decodes the keystore from
  the `PATATAS_KEYSTORE_BASE64` secret into `$RUNNER_TEMP`
  (outside the workspace: never cached, uploaded or committed)
  and passes the passwords from secrets. Missing secret = loud
  `::warning::`, build still succeeds with the debug key.
- The private key is NEVER committed: `.gitignore` blocks
  `*.jks` / `*.keystore`. Do not commit a shared debug keystore
  either -- anyone could then sign as the app.

## One-time setup (owner only)

1. Create the key once, on a trusted machine, and back it up
   offline (losing it = users can never install-over again):
   `keytool -genkeypair -v -keystore patatas.jks -alias patatas -keyalg RSA -keysize 4096 -validity 10000`
2. In GitHub repo Settings -> Secrets and variables -> Actions,
   add: `PATATAS_KEYSTORE_BASE64` (output of
   `base64 -w0 patatas.jks`), `PATATAS_STORE_PASSWORD`,
   `PATATAS_KEY_ALIAS` (= `patatas`), `PATATAS_KEY_PASSWORD`.
3. Next CI build is permanent-key signed. Verify with
   `apksigner verify --print-certs app-debug.apk` and keep the
   printed SHA-256 fingerprint in the release notes.

## Migration note

Phones with an old debug-signed install cannot install-over the
first permanent-key APK (different signature). Those users must
back up/export the world first, uninstall once, install the
permanent-key build, restore. Every update after that installs
over with data intact. Never rotate the key after release.
