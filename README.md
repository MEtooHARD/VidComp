# VidComp

Make videos and audio fit under a size limit you choose, such as Discord's, cut out a part, or take only the sound. Small apps, no account, nothing uploaded.

| | Download | Use |
|---|---|---|
| **Windows** 10 and 11 | [VidComp.exe](https://github.com/MEtooHARD/VidComp/releases/latest/download/VidComp.exe) | Right-click a file or folder > **VidComp** |
| **Android** 10 and newer | [VidComp.apk](https://github.com/MEtooHARD/VidComp/releases/latest/download/VidComp.apk) | **Share** a video or audio file > **VidComp** |

The Android app has [its own page](android/README.md). The Windows app was called **Compress** before version 1.2.

# VidComp for Windows

Right-click a video, audio file or folder in Explorer, choose **VidComp**, and get a copy that fits under a size limit.

It is one small `.exe` with no installer and nothing running in the background. The compressing is done by [ffmpeg](https://ffmpeg.org), which you install separately.

- **Open...** opens the window. Type any size in MB and press Enter. The last size is remembered.
- **Trim...** first lets you choose the part of the file to keep, then works like **Open...**.
- **Extract audio** saves only the sound, right away. See [Extracting audio](#extracting-audio).
- **Discord (20 MB)** and **Discord Nitro Basic (50 MB)** start right away. Click **Edit presets...** in the window to set your own.

The window works from left to right:

1. **Files**: the files selected in the list. New files are selected for you; click, Ctrl+click or Ctrl+A to choose others.
2. **Extract audio**: keep only the sound. For audio files this is **Convert audio**, which changes the file type.
3. **Target size**: the size to fit under.

What you change applies to every selected file, and each file keeps its own settings. An option without a tick means that part stays as it is. Press **Trim...** (or double-click a file) to choose a part, and **Remove** (or Delete) to take files off the list. Add more files at any time with **Import...**, by dropping them in the window, or from the right-click menu.

**Start all** runs every file in the list that has something to do. **Start selected** runs only the selected ones. Files you cancel stay in the list, so you can change them and start again. Drag the dotted line above the list to see more of the selected files.

## Trimming

Drag the blue handles to the start and end of the part you want. The picture shows the frame under the red line, and the result begins and ends on exactly those frames.

- **Space** plays the part you keep, with sound. Click the picture to pause.
- **I** and **O** set the start and end at the red line, also while it plays: press I when the good part begins and O when it ends.
- **←** and **→** move one frame (one second with Shift).

The size limit goes to the part you keep, so a shorter part looks better. A short part is never made bigger than 1.5 times what it took in the original, so the result can be well under the limit. To only trim, untick **Target size**: the result is saved as `clip (trimmed).mp4`, at about the quality of the original.

When it finishes, press **Copy** and paste straight into Discord with Ctrl+V.

## Extracting audio

**VidComp** > **Extract audio** in the right-click menu starts right away and saves the sound as it is, without losing quality, as `clip (audio).m4a`. The file type follows the sound inside: usually `.m4a` for MP4 videos and `.ogg` for WebM. Sound that has no common file type of its own becomes MP3.

To also choose a file type, a size or a part, open the video with **Open...** or **Trim...** and tick **Extract audio**. Untick **Target size** to leave the size alone. **Save as** offers:

- **Automatic** keeps the original sound, unless it does not fit the target size. Then it makes an MP3, or Opus for low bitrates.
- **MP3**, **M4A**, **Opus** and **WAV** always give that type. The sound is only converted when it has to be. WAV cannot be made smaller, so it can end up over the limit.

For audio files the same box is called **Convert audio**: choose a type and `song.wav` becomes `song.mp3`. Files that already have that type are left alone.

Only the first audio track is saved. A trimmed part that is not converted can start or end a few hundredths of a second off.

## What it does

- The original is never changed. The result is saved next to it as `clip (20MB).mp4`.
- Files that already fit are skipped, unless you trimmed them.
- Video becomes H.264 MP4. Resolution and frame rate are lowered only when the size needs it.
- Audio becomes MP3, or Opus (`.ogg`) when the bitrate would drop below 96 kbps.
- For a folder, every video and audio file directly inside it is compressed to fit the size on its own. Subfolders are not touched.
- Very small sizes are allowed. The window says "potato quality" when the result will look or sound bad.
- At the very smallest sizes, the sound in videos switches to Opus, which can get much smaller (and much worse). Browsers play it, but Windows' own player shows those videos without sound.
- If a size is impossible, the window says from the start roughly how small it can get. You still get that smallest version, named after its real size, like `clip (3.2MB).mp4`.
- Videos keep all audio tracks and their names. They share the size budget, and Discord only plays the first one. Audio files keep the first track.
- Metadata is removed from videos (phone clips can contain location).
- 1 MB is counted as 1,000,000 bytes, so results show as slightly smaller in Explorer.

## Install

Works on 64-bit Windows 10 and 11. No admin rights needed.

1. Download `VidComp.exe` from [Releases](https://github.com/MEtooHARD/VidComp/releases/latest) and put it somewhere permanent, such as `C:\Tools\VidComp`.
2. Open it and click **Add to right-click menu**. The same link removes it.
3. If ffmpeg is not found, the window says so. If you already have it somewhere, click **Choose ffmpeg.exe...** and pick it; nothing needs to be copied. If not, install it:

       winget install --id Gyan.FFmpeg -e

   Or download it from [ffmpeg.org](https://ffmpeg.org/download.html#build-windows), unzip it, and choose its `ffmpeg.exe`.

Windows may warn about an unknown app, because it is not signed: **More info**, then **Run anyway**.
On Windows 11 the menu entry is under **Show more options**.

The menu points to wherever `VidComp.exe` is. If you move it, open it once from the new place and the menu is fixed. Until then, Windows asks which app to open the file with.

To update, replace `VidComp.exe` with the new one. The first time it runs, by opening it or from the menu, the menu gets any new items. Coming from `Compress.exe`: open `VidComp.exe`, click **Update right-click menu**, and delete the old file. Your presets are kept.

## Build

Run `build.cmd` to create `VidComp.exe`. It uses the compiler included in Windows, so there is nothing to install.

## Changing the presets

Open VidComp and click **Edit presets...**. Names are optional, and the right-click menu changes as soon as you save.

## Command line

    VidComp.exe --size 8.5 file...              open the window and start
    VidComp.exe --quiet --size 8.5 file...      no window, for scripts
    VidComp.exe --extract file...               only the sound, as it is
    VidComp.exe --format mp3 --size 8 file...   only the sound, as mp3, m4a, opus or wav (--size is optional)
    VidComp.exe --install | --uninstall         add or remove the menu

## License

[MIT](LICENSE). ffmpeg is a separate project with its own license and is not included. The Android app contains [AndroidX Media3](https://github.com/androidx/media) (Apache 2.0).
