# FoxyCast 🦊

Fast screen sharing on your own WiFi. **One APK, both modes** — install the
same `foxy-cast.apk` on the phone and on the TV box.

- **TV:** open FoxyCast → **📺 Receive on this TV**. It shows the TV IP.
- **Phone:** open FoxyCast → **🔍 Find TV on WiFi** (or type the TV IP) →
  **📱 Share my screen** → allow screen capture.

Phone screen appears on the TV. Tap **Stop** on either side to end.

## How it works

```
Phone (sender)                                    TV box (receiver)
MediaProjection → VirtualDisplay                  TCP :48765
  → hardware H.264 encoder (480p, adaptive 0.5-2 Mbps)  ──▶  → hardware H.264 decoder
  → TCP, no cloud, local WiFi only                  → SurfaceView, render immediately
```

- Discovery: UDP broadcast on port 48766, with manual IP entry as fallback.
- Package `com.litfoxy.cast` · version 1.1 (2) · minSdk 23 · targetSdk 34.
  Built for old/spoofed Android TV boxes (e.g. MXQ-style) and modern phones.
- Debug-signed for sideloading, not Play Store.

## Install

1. Copy `foxy-cast.apk` to phone and TV box (USB stick, Drive, WhatsApp to yourself).
2. Tap it. If blocked: allow "Install unknown apps" for your file manager, retry.
3. Play Protect may warn (debug-signed sideload) → "Install anyway".
4. Both devices on the **same WiFi**. No internet needed after install.

## Limits (v1)

- Video only — no audio yet.
- 480p default + adaptive bitrate for weak TV boxes/WiFi. Auto-reconnect
  if the TV decoder or WiFi hiccups; keepalive ping/ack both ways.
- DRM apps (Netflix etc.) show black — Android blocks capture, same as Miracast.
- Rotating the phone mid-share auto-resizes the stream (portrait/landscape);
  TV refits fullscreen, aspect preserved, no crop/stretch.

## Build

Needs JDK 17 + Android SDK (`platforms;android-34`, `build-tools;34.0.0`).
No Gradle — manual pipeline (aapt2 → javac → d8 → zipalign → apksigner):

```bash
./build.sh
```

GitHub Actions (`.github/workflows/build.yml`) builds the APK on every push
and uploads it as the `foxy-cast-apk` artifact.

## Updates (no manual APK installs)

FoxyCast checks `version.json` in this repo on launch (and via the
**Check for update** button). If a newer `versionCode` exists, the button
becomes **Update available** — tap it, the APK downloads in-app and Android
asks you to tap **Install** (Android never allows silent sideload installs).

Release checklist for a new version:
1. Bump `versionCode`/`versionName` in `AndroidManifest.xml`, build with
   `./build.sh` **using the same `debug.keystore`** (different key = update
   refused; keep that keystore backed up, never commit it).
2. Create a GitHub release `vX.Y` and upload the APK asset named in
   `version.json`'s `apkUrl`.
3. Update `version.json` (versionCode, versionName, apkUrl) and push.
4. The repo + release must be **publicly readable** — the app fetches them
   without a GitHub login. A private repo returns 404 to the updater.
