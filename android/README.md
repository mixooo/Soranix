# Soranix for Android: the floating player (preview)

A small Soranix player that floats over your other apps, in the desktop app's classic look: 7-segment time, a scrolling title, the transport buttons and a playlist.

<p align="center"><img src="../docs/screenshots/android-floating.png" alt="The floating player over the home screen: 7-segment time, scrolling title, transport buttons and the playlist with two songs" width="380"></p>

- **Drag it anywhere** by its title bar. Let go near a screen edge and it snaps flush against it, like the desktop windows.
- **Minimize** (the `_` button) shrinks it to a round bubble with the song's progress around the logo. The bubble sticks to the left or right edge: drag it, or fling it to the side you want. Tap it to open the player again, right where the bubble was.
- **Close** it with the `✕` button, or drag it (player or bubble) onto the `✕` that appears at the bottom of the screen while dragging. The music keeps playing; the notification still controls it.
- **Plays the music on the phone** (the Local player mode): no sign-in, no internet. It lists every song Android knows about on the phone and SD card, sorted by artist, album and track, and leaves out apps' own folders (`Android/media/…`, where WhatsApp keeps voice notes). The playlist (`☰`) lists them; tap one to play it.
- **The playlist updates by itself** when songs are added or deleted. `⟳` has Android look through the Music, Download, Podcasts and Audiobooks folders right away (for songs just copied in), then says what it found ("23 songs · 2 new").
- Shuffle, repeat (all / one), tap the time to switch between elapsed and remaining.
- The usual Android media controls work too: the notification, the lock screen, headphones and Bluetooth buttons. After a restart, Play picks the last song up where it stopped.
- Its place on screen is remembered, also across rotation.

Spotify, YouTube Music, SoundCloud and Navidrome aren't in the Android version yet.

## Install

There's no release yet. Build it (below), or download the `Soranix-Android-debug` artifact from a run of the **Build Android** workflow in the Actions tab, then install the APK on the phone (allow installing from your browser or file manager when Android asks).

Open **Soranix**, allow what it asks for, and press **Show floating player**:

| Permission | Why |
|---|---|
| Music and audio | to list and play the songs on the phone |
| Display over other apps | to float above the app you're using (Android opens its settings page for this one) |
| Notifications (optional) | the player controls in the notification shade and on the lock screen |

## Build

Needs JDK 17 and the Android SDK (platform 36). From this folder:

```
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug   # unit tests and Android lint
./gradlew assembleRelease               # minified; signed only when the variables below are set
```

Release signing comes from the environment, so no key is ever in the repo: `SORANIX_KEYSTORE` (path), `SORANIX_KEYSTORE_PASSWORD`, `SORANIX_KEY_ALIAS`, `SORANIX_KEY_PASSWORD`.

Minimum Android 8.0 (API 26), target Android 16 (API 36). Kotlin, Android Views, Media3 (ExoPlayer + MediaSession). The library versions are pinned in `gradle/libs.versions.toml`.

## How it works

| Part | What it does |
|---|---|
| `playback/PlaybackService` | A Media3 `MediaSessionService` that owns the ExoPlayer: audio focus, pausing when headphones are unplugged, the media notification, skipping songs that can't play, and resuming the last song. |
| `playback/LocalLibrary` | Reads the songs from MediaStore, outside apps' own folders. Nothing is copied. `PlaybackService` watches MediaStore and reloads by itself. |
| `playback/MusicFolders` | The rescan: has Android's media scanner index the music folders on every storage before reloading. |
| `floating/FloatingPlayerService` | A foreground service that keeps the floating window on screen, with its own quiet notification and a Close button. It's a `MediaController` client of `PlaybackService`, so the window is only a remote control and closing it doesn't stop the music. It reconnects if the player service goes away. |
| `floating/FloatingWindow` | The overlay window: switching between the player and the bubble, dragging, edge snapping, the close target, and keeping the window on screen across rotation, folds and size changes. |
| `floating/OverlayGeometry` | The maths behind it (clamping, snapping, flings, saved positions), plain Kotlin with unit tests. |
| `floating/PanelController` | Connects the player's views to the `MediaController`. |

Notes for developers:

- Overlay windows use full-screen coordinates (`fitInsetsTypes = 0`, cutout mode `ALWAYS`, `FLAG_LAYOUT_NO_LIMITS`), and the code keeps them clear of the system bars and camera cutout itself, so dragging behaves the same on every device. On Android 8 to 10 a service can't read the bar sizes, so standard sizes are used there.
- From Android 11 the overlay lives in a window context (`createWindowContext`), which reports the right metrics and configuration for the window.
- The drag uses screen (raw) coordinates for both the position and the fling velocity: the window moves under the finger, so view coordinates would barely change.
- The close target's window is added before the player's (windows of one type stack in the order they're added) and is never more than 0.8 opaque, so Android 12+ always lets touches through it.
- The floating service isn't sticky: if Android kills the app, the player doesn't pop up again on its own.
