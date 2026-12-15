# VPlayer — Android Video Player

Ye ek Android video player hai jo **LibVLC** (VLC ka engine) par bana hai, isliye ye lagbhag har format chala leta hai:
MP4, MKV, AVI, MOV, WMV, FLV, WebM, 3GP, TS/M2TS, MPEG, VOB, OGV, RMVB, HEVC/H.265, AV1, plus HLS (.m3u8), RTSP/RTMP streams.
Audio bhi: AAC, AC3, E-AC3, DTS, FLAC, Opus, MP3.

## Features
- Library: folder-wise videos, "All videos", thumbnails, search, sort (name/date/size/length), watch-progress bar
- "Open file" (SD card, Downloads, Drive kahin se bhi), Network stream URL, Continue last video
- Doosre apps se "Open with VPlayer"
- Resume: jahan chhoda wahin se shuru
- Gestures: left side swipe = brightness, right side swipe = volume, horizontal swipe = seek, double-tap left/right = ±10s, double-tap beech mein = play/pause
- Playlist: next/previous, auto-next, repeat
- Speed 0.25x – 4x (awaaz ki pitch sahi rehti hai)
- Audio track select, subtitle track select, bahar se subtitle file (.srt/.ass/.vtt) load
- Audio delay aur subtitle delay (sync fix)
- Aspect ratio: Best fit / Crop / Stretch / 16:9 / 4:3 / Original
- Screen lock, rotate, Picture-in-Picture (Home dabane par bhi), sleep timer
- Hardware/Software decoder switch (agar koi video atak raha ho to Software try karein)
- Bluetooth headset / keyboard / TV remote buttons

## APK kaise banayein (GitHub Actions)
1. GitHub par naya repository banayein (public ya private).
2. Is folder ki saari files us repo mein push karein (`.github` folder zaroor shamil ho).
3. Repo mein **Actions** tab kholein → "Build APK" apne aap chalega (~5–8 min).
4. Run khatam hone par neeche **Artifacts** mein `VPlayer-APK` download karein, zip kholein.
5. Phone ke hisaab se APK chunein:
   - `app-arm64-v8a-release.apk` → aaj kal ke lagbhag sabhi phones (sabse behtar)
   - `app-armeabi-v7a-release.apk` → purane 32-bit phones
   - `app-universal-release.apk` → har phone par chalega, par size bada hai

Har build ke baad APK repo ke **Releases** page par bhi aa jaati hai — phone se seedha download karein.

### (Optional) Apni signing key
Bina key ke har build alag debug key se sign hoti hai, to naya version install karne se pehle purana uninstall karna padega.
Is jhanjhat se bachne ke liye repo ke Settings → Secrets → Actions mein ye 4 secrets daalein:
`KEYSTORE_BASE64` (keystore file ka base64), `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

Keystore banane ke liye (computer par):
```
keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias vplayer
base64 -w0 release.jks
```

## License note
LibVLC LGPL-2.1 license ke under hai — app ko personal use ya open-source rakhne mein koi dikkat nahi.
