# FoxyCast 🦊 — Phone + TV (v2.0)

Fast screen sharing on your own WiFi. **Two simple apps, no modes:**

- **FoxyCast Phone** (`foxy-cast-phone.apk`, sender only) — install on phone.
- **FoxyCast TV** (`foxy-cast-tv.apk`, receiver only) — install on TV box.

## Use
1. TV: open **FoxyCast TV** → **📺 Receive on this TV**.
2. Phone: open **FoxyCast Phone** → **🔍 Find TV** → **📱 Share my screen** → allow capture.
3. Phone screen + media audio play on TV (phone muted; **Phone sound** toggle for both).
4. Stop: tap **⏹ Stop** (always visible on TV while receiving), or Stop on phone.
   Long-press TV screen / Menu key brings the menu back. Touch works normally.

Remote/mouse: TV remote D-pad moves cursor, OK taps phone, Back/Home go to phone,
keyboard types on phone, TV mouse/touch click = tap phone, drag = swipe.
Phone touchpad drags TV cursor. One-time on phone: **🎮 Enable remote control**
→ turn **FoxyCast Phone** ON in Accessibility (only for remote taps/typing).

Rotate phone: stream resizes, TV refits fullscreen, aspect preserved.

## Install (final manual install, then updates in-app)
Install Phone APK on phone and TV APK on TV once (allow unknown apps if asked).
Uninstall the old single FoxyCast. After that, each app checks its own
`version-phone.json` / `version-tv.json` and updates in-app from GitHub
releases — tap **Check for update → Update → Install** (Android always asks
you to tap Install; silent sideload updates are not possible).

## How it works / known-good core
MediaProjection → VirtualDisplay → hardware H.264 (480p-class, dims aligned
to 16, fixed 2 Mbps, v1 encoder/decoder format) → TCP local WiFi →
hardware decoder → SurfaceView. Audio: AudioPlaybackCapture (Android 10+,
RECORD_AUDIO, never mic) → ADPCM → TV AudioTrack; failure = video-only.
DRM apps show black/silent by Android design.

## Build
JDK 17 + Android SDK 34, no Gradle: `./build.sh` builds both APKs with the
same `debug.keystore` (back it up, never commit it — updates need same key).

Release checklist: bump versionCode/Name in both manifests, build, create
GitHub release `vX.Y` with **both** APK assets, update both version-*.json, push.
