# VidComp

Make videos and audio fit under a size limit you choose, such as Discord's. Small apps, no account, nothing uploaded.

| | Download | Use |
|---|---|---|
| **Windows** 10 and 11 | [Compress.exe](https://github.com/MEtooHARD/VidComp/releases/latest/download/Compress.exe) | Right-click a file or folder > **Compress** |
| **Android** 10 and newer | [VidComp.apk](https://github.com/MEtooHARD/VidComp/releases/latest/download/VidComp.apk) | **Share** a video or audio file > **VidComp** |

> **About the names:** the Windows app is called **Compress**. That is the name you will see on the file, the window and the right-click menu. The Android app is called **VidComp** and has [its own page](android/README.md).

# Compress for Windows

Right-click a video, audio file or folder in Explorer, choose **Compress**, and get a copy that fits under a size limit.

It is one small `.exe` with no installer and nothing running in the background. The compressing is done by [ffmpeg](https://ffmpeg.org), which you install separately.

- **Custom size...** opens a small window. Type any size in MB and press Enter. The last size is remembered.
- **Trim...** first lets you choose the part of the file to keep, then works like **Custom size...**.
- **Discord (20 MB)** and **Discord Nitro Basic (50 MB)** start right away. Click **Edit presets...** in the window to set your own.

You can add more files at any time. Until a file starts, click its **Target** to change the size, press **Trim...** (or double-click it) to choose a part, or select it and press **Remove** (or Delete).

## Trimming

Drag the blue handles to the start and end of the part you want. The picture shows the frame under the red line, and the result begins and ends on exactly those frames.

- **Space** plays the part you keep, with sound. Click the picture to pause.
- **I** and **O** set the start and end at the red line, also while it plays: press I when the good part begins and O when it ends.
- **←** and **→** move one frame (one second with Shift).

The size limit goes to the part you keep, so a shorter part looks better. A short part is never made bigger than 1.5 times what it took in the original, so the result can be well under the limit.

When it finishes, press **Copy** and paste straight into Discord with Ctrl+V.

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

1. Download `Compress.exe` from [Releases](https://github.com/MEtooHARD/VidComp/releases/latest) and put it somewhere permanent, such as `C:\Tools\Compress`.
2. Open it and click **Add to right-click menu**. The same link removes it.
3. If ffmpeg is not found, the window says so. If you already have it somewhere, click **Choose ffmpeg.exe...** and pick it; nothing needs to be copied. If not, install it:

       winget install --id Gyan.FFmpeg -e

   Or download it from [ffmpeg.org](https://ffmpeg.org/download.html#build-windows), unzip it, and choose its `ffmpeg.exe`.

Windows may warn about an unknown app, because it is not signed: **More info**, then **Run anyway**.
On Windows 11 the menu entry is under **Show more options**.

The menu points to wherever `Compress.exe` is. If you move it, open it once from the new place and the menu is fixed. Until then, Windows asks which app to open the file with.

To update, replace `Compress.exe` with the new one. The first time it runs, by opening it or from the menu, the menu gets any new items, such as **Trim...**.

## Build

Run `build.cmd` to create `Compress.exe`. It uses the compiler included in Windows, so there is nothing to install.

## Changing the presets

Open Compress and click **Edit presets...**. Names are optional, and the right-click menu changes as soon as you save.

## Command line

    Compress.exe --size 8.5 file...            open the window and start
    Compress.exe --quiet --size 8.5 file...    no window, for scripts
    Compress.exe --install | --uninstall       add or remove the menu

## License

[MIT](LICENSE). ffmpeg is a separate project with its own license and is not included. The Android app contains [AndroidX Media3](https://github.com/androidx/media) (Apache 2.0).
