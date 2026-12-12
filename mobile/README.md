# Soranix for Android (test)

The Soranix player page in an Android app ([Capacitor](https://capacitorjs.com)), with a phone layout. The desktop app is untouched: nothing in this folder is part of its builds.

## What works

- **Pandora:** your stations, Shuffle, search, thumbs up/down (long-press a song). The same Pandora code as the desktop (`../pandora-core.js`).
- **Spotify Premium (test):** your own Client ID, as on the desktop. Add `https://127.0.0.1/` to your Spotify app's Redirect URIs. Sign in with e-mail and password (Google's sign-in refuses apps).
- **Phone layout:** the player, equalizer, Up Next and the playlist stacked and scaled to the screen's width; the library, lyrics and MilkDrop open under the player. One tap plays a song or a station; long-press opens the menu; Back closes what's on top.
- **Equalizer, visualizers and MilkDrop** hear the music (double-tap MilkDrop for full screen).
- **Background playback:** keeps playing with the screen off; the song with its art on the lock screen and in the notifications; headphone, Bluetooth and car buttons.

Not yet: YouTube Music, SoundCloud, Navidrome, Plex, the Local player, Spotify Free.

## Build

Needs Node.js, the Android SDK (Android Studio, or its command-line tools) and Java 17 or newer.

```
cd mobile
npm install
npm run apk          # copies the page into www/, syncs and builds android/app/build/outputs/apk/debug/app-debug.apk
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`npm run sync` only copies the page and syncs (to build from Android Studio: open `mobile/android`).

## How it fits together

| File | What it does |
|---|---|
| `sync-web.js` | Copies the desktop page's files into `www/` and adds the Android scripts below |
| `web/android.js` | The phone layout, touch (tap, long-press, Back), the lock-screen player's connection |
| `web/android.css` | The phone layout's styles |
| `web/android-audio.js` | The equalizer and visualizers listen to the player itself (Android can't capture the app's sound) |
| `web/android-pandora.js` | Pandora through `pandora-core.js`: Android makes the requests, the Blowfish runs in Java, your login is locked in Android's keystore |
| `android/.../SoranixNative.java` | Blowfish, the keystore, the audio relay's address, the lock-screen player |
| `android/.../AudioRelay.java` | Streams Pandora's songs on 127.0.0.1 with the header Web Audio needs (Pandora's servers leave it out) |
| `android/.../PlaybackService.java` | Keeps playing in the background; the lock-screen / notification player and media buttons |
| `android/.../MainActivity.java` | Lets Spotify's player use Widevine; finishes Spotify's sign-in when its redirect fails |
| `make-icons.py` | The app icon, notification icon and start screen from `../icons/icon-512.png` (needs Pillow) |
