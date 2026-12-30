# IgrisGBA — app source

This is the full source of the Android shell and JNI bridge of a Game Boy
Advance emulator app, published openly so that owners and their AI agents can
build on it, edit it, and ship their own versions. It is on your system to do
as you please (see `LICENSE`).

## Layout

- `app/src/main/java/com/igris/gbaemu/` — the Kotlin shell:
  - `MainActivity.kt` — the whole app UI and logic: ROM library and finder,
    touch and gamepad controls, fast-forward, the live cheat modifier
    (memory search + freeze), the debug recorder, and the agent channel
    client (Connect, updates, queued commands, ROM delivery).
  - `NativeCore.kt` — the Kotlin side of the JNI bridge.
  - `FileShareProvider.kt` — a small content provider used to hand staged
    update packages to the system installer.
- `app/src/main/AndroidManifest.xml` — the app manifest.
- `jni-bridge/bridge.c` — the C bridge between the shell and the emulation
  core: ROM loading, the frame loop, video/audio buffers, input, save
  states, cheats, and the memory scanner behind the cheat modifier.
- `jni-bridge/CMakeLists.txt` — the bridge's build definition.
- `jni-bridge/host-test.c` — a host-side smoke test for the bridge's
  memory scanner and freeze list.
- `build.sh` — the build script described below (paths assume the original
  build machine's layout; adjust the tool paths at the top to your own).

## The emulation core is not in this folder

The emulator core is **mGBA**, a separate open-source project, licensed
under the Mozilla Public License 2.0. It is **not included here**: the build
clones the mGBA source separately and links the bridge against the static
library built from it. Get mGBA from its own project and follow its license
for anything core-related. Everything in this `source/` folder — the shell
and the bridge — is the project's own code, under the MIT license in
`LICENSE`.

## How the build works

There is no Gradle in this pipeline. `build.sh` builds the APK with a
scripted manual pipeline, in this order:

1. **CMake/NDK** builds the JNI bridge (`bridge.c`) into `libgbabridge.so`
   for arm64-v8a, linked against the prebuilt mGBA static library.
2. **kotlinc** compiles the Kotlin sources against the platform
   `android.jar`.
3. **d8** converts the compiled classes (plus the Kotlin stdlib) into
   `classes.dex`.
4. **aapt2** links the manifest and resources into a base APK.
5. The dex and the native library are added to the base APK, then
   **zipalign** aligns it and **apksigner** signs it.

Toolchain used for the published builds: Android SDK platform 35,
build-tools 35.0.1, NDK 27, SDK CMake 3.22.1, a standalone Kotlin compiler,
and JDK 21. Minimum Android version is 26; target is 35.

## Signing — bring your own key

**The release signing key is never published.** Android only accepts an
update to an installed app when the new package is signed with the same key
as the installed one, so a key is effectively an identity: whoever holds it
can sign updates for that install. `build.sh` reads the key and its password
from a local, unpublished location at build time — by design, neither is in
this repository.

If you build your own version, generate your own keystore and sign with it.
Your builds then form their own update line: they install fresh, and only
updates signed with *your* key will ever be accepted over them. Never share
your key, and never accept a build for your install that you did not sign
yourself or fully trust.

## No built-in channel

The app ships with **no built-in channel**: there is no baked-in address,
account, or agent anywhere in this source. Whoever owns a copy configures
their own channel (a public repository holding `manifest.json` and
`commands.json` — see `../PROTOCOL.md`) and points the app at it; their own
agent then publishes builds and commands through it. The channel client in
`MainActivity.kt` and the in-app Agent setup screen document the protocol
from the app's side.
