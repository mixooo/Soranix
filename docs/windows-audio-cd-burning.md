# Burn a playlist to an audio CD on Windows

Soranix’s CD-burning feature prepares a playlist, lets you review the recordings, and writes a standard audio CD in playlist order. It requires Windows, a CD writer, and a blank CD-R or CD-RW.

> This feature is proposed in [draft PR #59](https://github.com/mixooo/Soranix/pull/59). The draft still needs the integration edits described there. A physical burn on Windows has yet to be verified.

## Burn a playlist

1. Right-click a playlist and choose **Burn Audio CD…**. You can also use **My lists → Burn Audio CD…** or **List Opts → Burn Audio CD…** for the current playlist.
2. Soranix checks its configured download folder and its playlist subfolders. It labels reusable files **Saved download** and fetches missing tracks in the background. For Spotify songs it needs to fetch, Soranix looks for matching recordings on YouTube Music.
3. Review the recordings and uncheck any tracks you want to leave out. If a track fails to match or download, use **Retry** beside that song. The other prepared tracks stay ready. One disc can hold up to 99 tracks, subject to the disc capacity shown in the burn window.
4. Choose the CD writer, insert a blank disc, and click **Refresh** if you inserted it after the window opened. Click **Burn CD** to start. Soranix writes the selected tracks in order and finalizes the disc.

Soranix prepares disc-ready audio in a temporary folder and cleans it up after a successful burn or when you cancel preparation. If a burn fails, the window shows the failed step and any Windows error code returned by the writer.
