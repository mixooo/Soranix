### Mac (test build)

| Your Mac | Download |
|---|---|
| Apple Silicon (M1 or newer) | `Soranix-<version>-arm64.dmg` |
| Intel | `Soranix-<version>-x64.dmg` |

1. Open the `.dmg` and drag **Soranix** to **Applications**.
2. The app isn't signed by Apple yet, so run this once in Terminal:
   ```
   xattr -cr /Applications/Soranix.app
   ```
<!--unsigned-->

> [!WARNING]
> Spotify doesn't play in the Mac build yet. It still needs the castLabs VMP signature.
<!--/unsigned-->

### Linux (test build)

| Distribution | Download |
|---|---|
| Ubuntu / Debian / Mint | `soranix_<version>_amd64.deb` |
| Other Linux (x64) | `Soranix-<version>-x86_64.AppImage` |

- **.deb:** install it with
  ```
  sudo apt install ./soranix_<version>_amd64.deb
  ```
- **AppImage:** make it executable and run it. On Ubuntu 24.04 or newer it may need `--no-sandbox`:
  ```
  chmod +x Soranix-<version>-x86_64.AppImage
  ./Soranix-<version>-x86_64.AppImage --no-sandbox
  ```

### What differs on Mac and Linux

Both have the Windows version's features. A few things work a little differently:

- **Updates:** Soranix tells you about a new version and installs it when you agree. The `.deb` asks for your password.
- **Not confirmed on a real Mac yet:** lowering the music while someone talks.
- **Lower music while someone talks:** on Mac it needs macOS 14.4 or newer, which asks for permission the first time. On Linux it needs `pulseaudio-utils`.
- **Copied music links:** on Mac this is off until you turn it on in Settings > Links.
- **Player buttons:** right-click the Soranix icon in the Dock (Mac) or the taskbar (Linux), instead of the buttons under the Windows taskbar preview.
- **Global hotkeys:** on Linux with Wayland, the desktop may keep them from working in other apps.
