# Background Playback Fix (v1.0.8)

## Root cause
Music stopped when the app was backgrounded / screen off because:
1. The primary engine was a **YouTube iframe embed** — it pauses when hidden. No web trick fixes that reliably.
2. Android had **no foreground service, no MediaSession, no notification**, and the declared `WAKE_LOCK` permission was never used. `FLAG_KEEP_SCREEN_ON` only helped while the app was in front (and drained battery).
3. The WebAudio graph (EQ/analyser) can suspend while the page is hidden.

## What changed

### New: `android/.../PlaybackService.java`
- Foreground service, `foregroundServiceType="mediaPlayback"`, owning a native `MediaPlayer` + `MediaSession`.
- Notification with artwork, title/artist and Previous / Play-Pause / Next actions; lock-screen & headset controls via MediaSession.
- Audio focus handling (pause on loss, duck on transient duck, resume on gain), partial wake lock while playing (4h safety cap, re-acquired per track), `MediaPlayer.setWakeMode`.
- Android 14 rules: `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permissions, typed `startForeground()` (API 29+ overload), service not exported.
- Queue stays in JS: service sends `next` / `prev` / `error` / `state` commands through `AndroidBridge` → `evaluateJavascript` → `app.onNativeCommand()`. Auto-advance on track completion works in the background because the foreground service keeps the process alive.
- When already running, the bridge calls the service instance **directly** instead of `startForegroundService()` (forbidden from background on Android 12+).

### `AndroidBridge.java`
- `resolveAudioStreamUrl(videoId)`: Innertube **player** endpoint, iOS client first, then Android client. Parses `streamingData.adaptiveFormats` (then `formats`) for `audio/*` with a plain `url`, picks highest bitrate. Ciphered-only (`signatureCipher`) formats are skipped; failure returns `""` and JS falls back to the iframe. URLs are resolved fresh per track, never cached (they expire in a few hours).
- `playNativeTrack(videoId, title, artist, artwork)` → `boolean` (false = use fallback), plus `pauseNative`, `resumeNative`, `seekNative(ms)`, `setNativeVolume(float)`, `stopNative`, `getNativeState()` (JSON polled by JS for progress UI).
- Forwards service commands to JS; log tags renamed `SpotifyHiFi*` → `Refract*`.

### `MainActivity.java`
- Requests `POST_NOTIFICATIONS` on Android 13+ (without it the controls notification is hidden).
- Passes the WebView to the bridge; removed `FLAG_KEEP_SCREEN_ON`.

### `AndroidManifest.xml` / `build_apk.py`
- Permissions added: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`. Service declared. Version bumped **7 / 1.0.7 → 8 / 1.0.8** in both files.

### `app.js` (root + `android/.../assets/www/app.js`, kept identical)
- In the Android app, playback is **native-first**: resolve videoId → `playNativeTrack()`; iframe is fallback only if stream resolution fails. Desktop web keeps the iframe engine.
- Play/pause, seek, volume and mute route to the native service when it's the active engine; progress UI polls `getNativeState()` every 500 ms.
- `onNativeCommand()` handles notification/headset next/prev, auto-advance, and stream errors (re-resolve once, then skip).
- Web **MediaSession API**: metadata + play/pause/next/prev/seek handlers and position state for desktop/PWA.
- `visibilitychange`: resumes suspended `AudioContext` and re-syncs native state on return.

### Rename cleanup
App display name was already **Refract** (manifest label, strings, title). README branding updated, log tags renamed. **Not renamed** (separate breaking change, needs owner approval): GitHub repo `spotify-hifi`, package `com.spotifyhifi.app`, APK file name `Spotify-HiFi.apk`, internal JS class/global names and the `spotify-hifi.local` WebView origin.

## Build (Windows)
```bat
python build_apk.py
```
Same as before (Android SDK 34 + JDK). No new dependencies — framework APIs only, minSdk 24 / targetSdk 34, Java 8 source level. Output: `Spotify-HiFi.apk` v1.0.8. Install over the old app (same package + signing key = update, data kept).

## Test on phone
1. Install v1.0.8, open Refract, **allow the notification permission** when asked.
2. Play any track. Confirm the playback notification appears with title/artwork.
3. Press **Home** → music must keep playing. Turn **screen off** → still playing.
4. From the notification / lock screen: Pause, Play, Next, Previous — all must work; UI must match when you reopen the app.
5. Let a track finish in the background → next track must auto-start.
6. Seek and volume in-app while native engine is active; progress bar must move smoothly.
7. Call yourself / play audio in another app → Refract should pause or duck, then resume.
8. Swipe the notification away while paused → service stops.
9. If a track falls back to the old behaviour (stops in background), its stream was ciphered/unavailable — check `adb logcat -s RefractBridge RefractPlayback`.

## Known limitations
- **Stream URLs expire** (hours). Resolved fresh per track; a very long pause may need a re-resolve — handled by the error retry, worst case it skips.
- **Ciphered formats**: some videos only offer `signatureCipher` URLs for these clients; those tracks fall back to the iframe (no background play for that track). No cipher deciphering is implemented.
- **Innertube is unofficial**: YouTube can change client versions/responses and break resolution; then everything degrades to the old iframe behaviour, not a crash.
- **Battery optimisation**: aggressive OEM killers (some Xiaomi/Oppo/Vivo/Samsung modes) can still kill the service. Whitelist Refract in battery settings ("Unrestricted") if playback stops after long screen-off periods.
- EQ/visualizer (WebAudio) do not apply to native playback — native audio bypasses the WebView DSP chain.
- Not compiled/tested on a device in the Linux dev environment (no Java/Android SDK there); JS syntax and manifest XML were validated, Java was written dependency-free against framework APIs. First Windows build + phone test above is the real verification.
