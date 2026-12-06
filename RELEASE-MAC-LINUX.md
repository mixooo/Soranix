Unofficial Mac and Linux builds of Soranix (the classic-style desktop player for Spotify Premium). Built automatically by GitHub Actions. **Test builds:** they're tested automatically, but haven't been tried on a real Mac or Linux PC yet.

## Downloads

| System | File |
|---|---|
| Mac with Apple Silicon (M1 and later) | `Soranix-<version>-arm64.dmg` |
| Mac with Intel | `Soranix-<version>-x64.dmg` |
| Ubuntu / Debian / Mint | `soranix_<version>_amd64.deb` |
| Other Linux (x64) | `Soranix-<version>-x86_64.AppImage` |

## Mac

1. Open the `.dmg` and drag Soranix to Applications.
2. The app isn't signed by Apple, so macOS calls it "damaged". Run this once in Terminal:
   `xattr -cr /Applications/Soranix.app`

**Spotify playback on Mac needs the castLabs VMP signature.** If the build log said "VMP signing SKIPPED", this Mac build opens but won't play music.

## Linux

- `.deb`: `sudo apt install ./soranix_<version>_amd64.deb`, then open Soranix from your app menu.
- AppImage: `chmod +x Soranix-*.AppImage` and run it. On Ubuntu 24.04+ it may only start with `--no-sandbox`.
- On Wayland desktops it runs through XWayland, because the see-through windows need X11.

## What differs on Mac and Linux

Both have the Windows version's features. A few things work a little differently:

- **Updates:** Soranix tells you about a new version and installs it when you agree. The `.deb` asks for your password.
- **Not confirmed on a real Mac yet:** lowering the music while someone talks.
- **Lower music while someone talks:** on Mac it needs macOS 14.4 or newer, which asks for permission the first time. On Linux it needs `pulseaudio-utils`.
- **Copied music links:** on Mac this is off until you turn it on in Settings > Links.
- **Player buttons:** right-click the Soranix icon in the Dock (Mac) or the taskbar (Linux), instead of the buttons under the Windows taskbar preview.
- **Global hotkeys:** on Linux with Wayland, the desktop may keep them from working in other apps.
