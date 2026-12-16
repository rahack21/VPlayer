# VPlayer — Android Video Player

An Android video player built on **LibVLC** (the VLC engine), so it plays almost every format:
MP4, MKV, AVI, MOV, WMV, FLV, WebM, 3GP, TS/M2TS, MPEG, VOB, OGV, RMVB, HEVC/H.265, AV1, plus HLS (.m3u8) and RTSP/RTMP streams.
Audio: AAC, AC3, E-AC3, DTS, FLAC, Opus, MP3.

## Features
- **Library:** folders, All videos, Continue watching, thumbnails with quality badges, list/grid view, search, sort, pull to refresh
- **Video menu (long-press):** play, play from beginning, share, file details
- **Open anything:** files from any app or storage location, network stream URLs, "Open with VPlayer" from other apps
- **Gestures:** swipe left side for brightness, right side for volume, horizontally to seek; double-tap to skip
- **Playback:** resume, playlist with auto-next, repeat, 0.25x–4x speed, sleep timer, picture-in-picture
- **Tracks:** audio track and subtitle selection, external subtitle files (.srt/.ass/.vtt), audio and subtitle delay
- **Video:** aspect ratio modes, rotation, screen lock, hardware/software decoder switch, volume boost up to 200%
- **Settings:** dark / light / system theme, AMOLED black, 7 accent colours, gesture toggles, subtitle size/colour/background/encoding, seek step, default speed, orientation and more

## Building the APK (GitHub Actions)
Every push to `main` builds the app and publishes the APKs on the repository's **Releases** page.

Which APK to install:
- `app-arm64-v8a-release.apk` — most phones (recommended)
- `app-armeabi-v7a-release.apk` — older 32-bit phones
- `app-universal-release.apk` — any device (larger download)

### Optional: your own signing key
Without a key, each build is signed with a temporary debug key, so you have to uninstall the old version before installing a new one.
To avoid that, add these repository secrets (Settings → Secrets and variables → Actions):
`KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

Create a keystore on a computer:
```
keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias vplayer
base64 -w0 release.jks
```

## License
LibVLC is licensed under LGPL-2.1.
