# FoxyCast 🦊 — Phone + TV (v2.2)

Fast screen sharing on your own WiFi. **Two simple apps, no modes:**

- **FoxyCast Phone** (`foxy-cast-phone.apk`, sender only) — install on phone.
- **FoxyCast TV** (`foxy-cast-tv.apk`, receiver only) — install on TV box.

## Use
1. TV: open **FoxyCast TV** → **📺 Receive on this TV**.
2. Phone: open **FoxyCast Phone** → **🔍 Find TV** → **📱 Share my screen** → allow capture.
3. Phone screen + media audio play on TV. Phone mutes only after real audio is captured; if muting kills capture on your ROM it auto-unmutes (audio on both). **Phone sound** toggle overrides.
4. Stop: tap **⏹ Stop** (always visible on TV while receiving), or Stop on phone.

No touchpad, no remote-control, **no Accessibility permission** (removed in
v2.1 — it triggered Play Protect). An external USB mouse / the TV's own
remote works on the TV app itself only, like any TV app: Android shows the
real mouse pointer, D-pad/OK navigate the menu, click/Menu/Back while
receiving shows the menu. It never taps or controls the phone.

Rotate phone: stream resizes, TV refits fullscreen, aspect preserved.

## Install / updates
Install Phone APK on phone and TV APK on TV once (allow unknown apps if
asked). Uninstall the old single FoxyCast. After that, each app checks its
own `version-phone.json` / `version-tv.json` and updates in-app from GitHub
releases — tap **Check for update → Update → Install** (Android always asks
you to tap Install; silent sideload updates are not possible).

## How it works / known-good core
MediaProjection → VirtualDisplay → hardware H.264 (480p-class, dims aligned
to 16, fixed 2 Mbps, v1 encoder/decoder format) → TCP local WiFi →
hardware decoder → SurfaceView. Audio: AudioPlaybackCapture (Android 10+,
RECORD_AUDIO, never mic) → ADPCM → TV AudioTrack; failure = video-only.
DRM/opt-out apps (Spotify/Netflix class) show black/silent by Android design — test audio with a local video/music app or browser. Phone status tells you if audio was captured or silent; TV status shows 🔊 when non-silent audio arrives. TV app unmutes/raises its media volume if it was 0.

## Build
JDK 17 + Android SDK 34, no Gradle: `./build.sh` builds both APKs with the
same `debug.keystore` (back it up, never commit it — updates need same key).

Release checklist: bump versionCode/Name in both manifests, build, create
GitHub release `vX.Y` with **both** APK assets, update both version-*.json, push.
