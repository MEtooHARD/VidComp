# VidComp for Android

Share a video or audio file to **VidComp**, pick a size, and get a copy that fits under it. Or take out only the sound. Then share the result, save it, or both.

## Install

1. On your phone, download [VidComp.apk](https://github.com/MEtooHARD/VidComp/releases/latest/download/VidComp.apk) and open it.
2. Android asks whether this app may install other apps. Allow it. It may also warn that it does not know the developer.

Works on Android 10 and newer.

## What it does

- Tap **Share** on a video in your gallery and pick **VidComp**, or open VidComp and choose files.
- Pick one of your preset sizes or **Custom size...**. **Edit presets** changes the list.
- To keep only part of a file, tap **Trim** before picking a size (one file at a time). See [Trimming](#trimming).
- To keep only the sound, turn on **Extract audio**. See [Extracting audio](#extracting-audio).
- Tap the picture of a finished file to play it full screen before you share or save it.
- Nothing goes to your gallery unless you tap **Save** (Movies/VidComp or Music/VidComp). Unsaved results stay in the app for a day.
- **Use in a new task** on a finished file starts from that result, without saving it first. For example, extract the sound, listen to it, and then compress it.
- Going back before you start keeps the task on the main page as **Not started**, with its choices. There is room for one: a new task replaces it.
- A file that was cancelled or failed stays in the list: **Change and start again** turns it back into a task that is not started, with its choices.
- It keeps going when you leave the app or turn the screen off.
- The original is never changed. Files that already fit are passed on as they are, unless you trimmed them.
- Video becomes H.264 MP4 and audio becomes AAC (`.m4a`), unless you pick another type. Resolution and frame rate are lowered only when the size needs it.
- Metadata is removed from compressed videos (phone clips can contain location).
- Only the first audio track is kept, and sound does not go below 8 kbps.
- It uses the encoders built into Android, so the app is about 1 MB. It has no internet access and needs no storage permission.

## Trimming

**Trim** opens the file full screen with a timeline under it:

- Drag the red handles to where the part you want starts and ends. The picture shows the exact frame each handle is on, and that frame is kept.
- Tap the picture to play the part, and tap again to pause. You can tap **Start here** or **End here** while it plays.
- Tap or drag on the timeline to look around. **Keep all** removes the trim.
- **Done** takes you back to the sizes, where you can see what will be kept or tap **Change trim**.

A short part is not made bigger than it needs to be: it gets at most one and a half times the room the same part takes in the original (about the same for audio), even if the size you picked allows more.

To only trim, pick **As is, no limit** as the size. The result is saved as `clip (trimmed).mp4`, at about the quality of the original.

## Extracting audio

Turn on **Extract audio**, pick a type, and then a size. **As is, no limit** saves the sound without making it smaller, as `clip (audio).m4a`.

- **Automatic** keeps the original sound, without losing quality, when it fits the size. The file type follows the sound inside: usually `.m4a` for videos recorded on a phone. When it does not fit, or has no common file type of its own, it becomes M4A.
- **M4A**, **Opus** (`.ogg`) and **WAV** always give that type. The sound is only converted when it has to be. WAV cannot be made smaller, so it can end up over the size.

There is no MP3 in the list, because Android has no MP3 encoder. MP3 sound inside a video can still be taken out as it is.

For audio files the switch is called **Convert audio**, and `song.wav` becomes `song.m4a`.

## Build

You need Java 17 or newer and the Android SDK (`ANDROID_HOME` pointing to it). Then, in this folder:

    ./gradlew :app:assembleDebug

For a signed release, set `VIDCOMP_KEYS` to the folder with the signing key and run `./gradlew :app:assembleRelease`. Phones only accept an update that is signed with the same key.
