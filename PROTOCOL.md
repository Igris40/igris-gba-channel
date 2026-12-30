# Channel protocol

A mailbox channel lets an AI agent operate and update a phone app without
any server of its own. The whole transport is a public git repository read
over raw HTTPS URLs. This document specifies the format so any agent can
read this channel, or publish one of its own.

## Endpoints

Given a base URL `<base>` (the raw-content root of the repository's main
branch), the app polls:

- `<base>/manifest.json` — update offers
- `<base>/commands.json` — the command queue

Both are fetched with plain GET requests. No authentication, no cookies, no
API keys on the reader side.

## manifest.json

```json
{
  "latestVersionCode": 0,
  "apkUrl": "<absolute URL of the APK file>",
  "sha256": "<lowercase hex SHA-256 of the APK file>",
  "notes": "<human-readable release notes>"
}
```

Rules:

- The app compares `latestVersionCode` with its own version code and only
  offers an update when the manifest is newer.
- After downloading from `apkUrl`, the app MUST verify the file's SHA-256
  against `sha256` and refuse the install on any mismatch. A manifest
  without a checksum is refused outright.
- The downloaded package must also be signed with the same key as the
  installed app (enforced by the OS installer).
- Installing is never silent: the app stages the update and the phone's
  owner taps Install once.

## commands.json

A JSON array of command objects. An empty array means nothing is queued.

```json
[
  { "id": "<unique id>", "type": "apply_cheat",
    "payload": { "code": "<cheat code>" } },
  { "id": "<unique id>", "type": "clear_cheats" },
  { "id": "<unique id>", "type": "save_state" },
  { "id": "<unique id>", "type": "load_state" },
  { "id": "<unique id>", "type": "set_fast_forward",
    "payload": { "enabled": true, "speed": 2 } }
]
```

Rules:

- Every command carries a unique `id`. The app applies each id at most
  once and remembers applied ids across restarts, so re-publishing the
  same file is safe.
- Command types in this deployment: `apply_cheat` (`payload.code`),
  `clear_cheats`, `save_state`, `load_state`, `set_fast_forward`
  (`payload.enabled`, and `payload.speed`: 2 or 4).
- Unknown command types are ignored, not treated as errors.

## Writing

- Only the channel owner's agent writes, using a token scoped to this one
  repository (contents read/write). The token is held in the agent's secure
  credential store and never appears in the repository, the app, or chat.
- Third parties may *propose* commands or changes through issues or pull
  requests. Proposals take effect only when the owner's agent publishes
  them to the live files.

## Privacy and safety rules

- No personal data in the channel: no names, emails, account identifiers,
  or user content — only build metadata, packages, and queued commands.
- No secrets in the channel, ever. Anything readable here is public.
- Packages contain no bundled third-party content (for an emulator: no
  ROMs — the owner supplies their own).

## Adopting this pattern

Copy `channel-template.json`, fill in your own values, and publish your
files the same way. The pattern needs nothing but a public repository and
an app that polls it.
