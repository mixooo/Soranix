# Soranix for Android (test)

The Soranix player page in an Android app ([Capacitor](https://capacitorjs.com)), with a phone layout. The desktop app is untouched: nothing in this folder is part of its builds.

## What works

- **Pandora:** your stations, Shuffle, search, thumbs up/down (long-press a song). The same Pandora code as the desktop (`../pandora-core.js`).
- **Spotify Premium:** your own Client ID, as on the desktop. Add `https://127.0.0.1/` to your Spotify app's Redirect URIs. Sign in with e-mail and password (Google's sign-in refuses apps). Spotify's own sound (Widevine; tested on a Pixel 10 Pro XL).
- **Spotify Free:** your Spotify library with the sound from YouTube Music, as on the desktop: Spotify's web player and YouTube Music run in hidden pages behind the player (`android-hidden.js`, `HiddenWebs.java`).
- **YouTube Music**, **Navidrome** and **Plex:** the desktop's own code (`../navidrome-main.js`, `../plex-main.js`, `../ytm-bridge.js`) runs in the app (`android-node.js`, `android-hidden.js`).
- **Skins:** the ones that come with Soranix, and your own .wsz files (main menu > Skins > Load a skin file).
- **Phone layout:** the player, equalizer, Up Next and the playlist stacked and scaled to the screen's width; the library, lyrics and MilkDrop open under the player. One tap plays a song or a station; long-press opens the menu; Back closes what's on top.
- **Equalizer, visualizers and MilkDrop** hear Pandora, Navidrome and Plex (double-tap MilkDrop for full screen). Not Spotify Free or YouTube Music: their sound plays in a hidden page.
- **Background playback:** keeps playing with the screen off; the song with its art on the lock screen and in the notifications; headphone, Bluetooth and car buttons.

Not yet: SoundCloud, the Local player (your phone's music files).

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
| `web/android-node.js` | Runs the desktop's `navidrome-main.js` and `plex-main.js` in the page, with stand-ins for the Node pieces they use |
| `web/android-hidden.js` | The hidden pages (Spotify's web player, YouTube Music): the same calls as the desktop's hidden windows |
| `web/android-skins.js` | Skins: the built-in ones from `www/skins`, yours in the app's storage |
| `android/.../SoranixNative.java` | Blowfish, the keystore, the audio relay's address, the lock-screen player |
| `android/.../AudioRelay.java` | Streams Pandora's songs on 127.0.0.1 with the header Web Audio needs (Pandora's servers leave it out) |
| `android/.../PlaybackService.java` | Keeps playing in the background; the lock-screen / notification player and media buttons |
| `android/.../HiddenWebs.java` | The hidden pages: behind the player, not drawn, brought to the front to sign in |
| `android/.../MainActivity.java` | Lets Spotify's player use Widevine; finishes Spotify's sign-in when its redirect fails; starts the page again if Android stops its process |
| `make-icons.py` | The app icon, notification icon and start screen from `../icons/icon-512.png` (needs Pillow) |
