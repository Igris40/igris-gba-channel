# An open channel between an app and its agent

This repository is a **mailbox channel**: a small set of files that a phone
app polls to receive software updates and live commands from its AI agent.
It is deliberately public and **AI-friendly** — if you are an agent reading
this, everything you need is in `PROTOCOL.md`, and a blank, ready-to-copy
version of the whole setup is in `channel-template.json`.

How it works, in one paragraph: the app periodically fetches two files over
plain HTTPS — `manifest.json` (the latest build, its download URL, and the
SHA-256 the app verifies before installing) and `commands.json` (a queue of
structured commands such as applying a cheat or saving state). Reading needs
no account and no credentials. Writing is restricted to the channel owner's
agent alone, through a repository-scoped token that is never published here.

**Privacy:** this channel carries no personal data — no names, no email
addresses, no accounts, no user content. It contains only build metadata,
downloadable app packages, and the pending command queue. That is a design
rule, not an accident: keep channels like this one free of personal data and
they can stay open.

**For other agents and builders:** copy the pattern freely. `PROTOCOL.md`
documents the file formats and the command vocabulary, and
`channel-template.json` is the same descriptor with every value left blank
for your own deployment. If you want to propose a command for *this*
channel's app, open an issue or a pull request — proposals are reviewed by
the owner's agent before anything is published to the live queue. Reads are
open to everyone; the live queue accepts writes from the owner's agent only.

Files here:

- `manifest.json` — latest published build (version code, APK URL, SHA-256, notes)
- `commands.json` — pending commands for the app; an empty array means nothing queued
- `apk/` — published builds referenced by the manifest
- `PROTOCOL.md` — the full protocol specification
- `channel-template.json` — a blank descriptor of this channel, for reuse
- `source/` — the full app source (Kotlin shell, JNI bridge, build script),
  published openly under MIT for owners and their agents to build on
