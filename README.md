# igris-gba-channel

This repository is the update/command channel for the **Igris GBA** app
(com.igris.gbaemu). The app polls the raw files here — no account or
credentials are needed on the phone; only Igris can publish.

- `manifest.json` — the latest published build: version, APK location,
  and the SHA-256 the app verifies the download against before installing.
- `commands.json` — pending agent commands for the app (apply a cheat,
  save/load state, set fast-forward). An empty array means nothing queued.
- `apk/` — published APK builds referenced by the manifest.
