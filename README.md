# FoxyCast 🦊 — Phone + TV (v2.5)

Fast screen sharing on your own WiFi. **Two simple apps, no modes:**

- **FoxyCast Phone** (`foxy-cast-phone.apk`, sender only) — install on phone.
- **FoxyCast TV** (`foxy-cast-tv.apk`, receiver only) — install on TV box.

## Use
1. TV: open **FoxyCast TV** → **📺 Receive on this TV**.
2. Phone: open **FoxyCast Phone** → **🔍 Find TV** → **📱 Share my screen** → allow capture.
3. Tap Share: FoxyCast asks for the Microphone permission first (Android requires it to capture other apps' media audio; the mic itself is never used). Denying it offers Settings or explicit video-only — never silent video-only.
4. Phone screen + media audio play on TV. **Phone sound OFF** hard-mutes the phone (stream-mute + volume 0) as soon as audio is captured, only once capture is running and heard — never when capture failed; on ROMs where muting also silences capture, the phone drops to minimum volume and TV audio is boosted instead. **Phone sound ON** = audio on both. Original phone volume/mute is restored on Stop.
5. Stop: tap **⏹ Stop** (always visible on TV while receiving), or Stop on phone.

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
RECORD_AUDIO, never mic) → raw PCM → TV AudioTrack; failure = video-only.
DRM/opt-out apps (Spotify/Netflix class) show black/silent by Android design — test audio with a local video/music app or browser. Phone status tells you if audio was captured or silent; TV status shows 🔊 when non-silent audio arrives. TV app unmutes/raises its media volume if it was 0.

## Build
JDK 17 + Android SDK 34, no Gradle: `./build.sh` builds both APKs with the
same `debug.keystore` (back it up, never commit it — updates need same key).

Release checklist: bump versionCode/Name in both manifests, build, create
GitHub release `vX.Y` with **both** APK assets, update both version-*.json, push.
