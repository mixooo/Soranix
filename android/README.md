# Soranix for Android: the floating player (preview)

A small Soranix player that floats over your other apps, in the desktop app's classic look: 7-segment time, a scrolling title, the transport buttons and a playlist.

<p align="center"><img src="../docs/screenshots/android-floating.png" alt="The floating player over the home screen: 7-segment time, scrolling title, transport buttons and the playlist with two songs" width="380"></p>

- **Drag it anywhere** by its title bar. Let go near a screen edge and it snaps flush against it, like the desktop windows.
- **Minimize** (the `_` button) shrinks it to a round bubble with the song's progress around the logo. The bubble sticks to the left or right edge: drag it, or fling it to the side you want. Tap it to open the player again, right where the bubble was.
- **Close** it with the `✕` button, or drag it (player or bubble) onto the `✕` that appears at the bottom of the screen while dragging. The music keeps playing; the notification still controls it.
- **Plays the music on the phone** (the Local player mode): no sign-in, and the music needs no internet. It lists every song Android knows about on the phone and SD card, sorted by artist, album and track, and leaves out apps' own folders (`Android/media/…`, where WhatsApp keeps voice notes). The playlist (`☰`) lists them; tap one to play it.
- **The playlist updates by itself** when songs are added or deleted. `⟳` has Android look through the Music, Download, Podcasts and Audiobooks folders right away (for songs just copied in), then says what it found ("23 songs · 2 new").
- **Lyrics** (the `LYRICS` tab under the player): the first time a song plays with the tab open, it looks the song up on [LRCLIB](https://lrclib.net) (the free lyrics database the desktop app uses) and lists what it finds, closest in length first, each with its album, length and whether it's time-synced. Tap the right one and it's saved on the phone: it shows up straight away from then on, also offline. Synced lyrics light the line being sung and scroll along; tap a line to jump there. `🔍` searches again to pick other lyrics. Only the song's title, artist and length are sent.
- **Music videos** (optional permission on the first screen): videos tagged with an artist, like a song saved as a video from WhatsApp or YouTube, or kept in a Music folder, join the song list (marked 🎬) and play as sound; the picture isn't decoded. Camera videos stay out. ✨ sends Gemini only a video's soundtrack (copied out without re-encoding).
- **Fix, time or make lyrics** (`✎` in the LYRICS tab): Google's Gemini listens to the song and writes the lyrics with the time each line is sung, using your own free Gemini API key (from [Google AI Studio](https://aistudio.google.com/apikey); kept only in the app). Then play the song on the same screen and fix it: the line being sung is lit, `−0.5` / `+0.5` move a line half a second (or every line at once), tap a time to jump there, hold it to set it to now, and fix misheard words in the line (or edit everything as LRC text). They're kept on the phone and show in the player. `⏮ Start`, `−10 s` and `+10 s` move through the song while you listen. Lyrics picked from LRCLIB open here too, to fix words or realign their timing. Under Save, a link opens the song's entry on lrclib.net when it has one. **Upload to LRCLIB** says first whether it adds your version to an existing entry (same name, artist, album and length ±2 s: yours becomes the one shown, earlier versions stay) or makes a new entry (change the album or length for a separate one); it shares them with everyone (song, artist, album and length are needed; it asks first, since uploads are public and permanent). Only this song's file goes to Gemini, and only when you press Generate.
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
| `floating/LyricsController` | The `LYRICS` tab: the saved pick, or a search to pick from; lights the line being sung. |
| `lyrics/Lrclib` | The LRCLIB search (title + artist, then free text; an untagged "Artist - Title" file is split), one retry when it's busy. |
| `lyrics/Lyrics` | The LRC parser, the line being sung, and ranking the results; plain Kotlin with unit tests. |
| `lyrics/LyricsStore` | Your picks, one small file per song in the app's own storage. |
| `lyrics/LyricsStudioActivity` | The ✨ screen: Gemini key, generate, the per-line timing editor with its own player, save, upload. |
| `lyrics/GeminiLyrics` | Sends the song to Gemini (inline, or through the Files API for big files) and reads back timed lines. |
| `lyrics/LrcWriter` | Gemini's answer → LRC (empty lines for pauses), the editor's lines, what LRCLIB takes; unit-tested. |
| `lyrics/LrclibPublisher`, `lyrics/ProofOfWork` | The LRCLIB upload and its anti-spam puzzle (SHA-256, split over the phone's cores), as on desktop. |

Notes for developers:

- Overlay windows use full-screen coordinates (`fitInsetsTypes = 0`, cutout mode `ALWAYS`, `FLAG_LAYOUT_NO_LIMITS`), and the code keeps them clear of the system bars and camera cutout itself, so dragging behaves the same on every device. On Android 8 to 10 a service can't read the bar sizes, so standard sizes are used there.
- From Android 11 the overlay lives in a window context (`createWindowContext`), which reports the right metrics and configuration for the window.
- The drag uses screen (raw) coordinates for both the position and the fling velocity: the window moves under the finger, so view coordinates would barely change.
- The close target's window is added before the player's (windows of one type stack in the order they're added) and is never more than 0.8 opaque, so Android 12+ always lets touches through it.
- The floating service isn't sticky: if Android kills the app, the player doesn't pop up again on its own.
