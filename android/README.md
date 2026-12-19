# VidComp for Android

Share a video or audio file to **VidComp**, pick a size, and get a copy that fits under it. Then share the result, save it, or both.

## Install

1. On your phone, download [VidComp.apk](https://github.com/MEtooHARD/VidComp/releases/latest/download/VidComp.apk) and open it.
2. Android asks whether this app may install other apps. Allow it. It may also warn that it does not know the developer.

Works on Android 10 and newer.

## What it does

- Tap **Share** on a video in your gallery and pick **VidComp**, or open VidComp and choose files.
- Pick one of your preset sizes or **Custom size...**. **Edit presets** changes the list.
- Nothing goes to your gallery unless you tap **Save** (Movies/VidComp or Music/VidComp). Unsaved results stay in the app for a day.
- It keeps going when you leave the app or turn the screen off.
- The original is never changed. Files that already fit are passed on as they are.
- Video becomes H.264 MP4 and audio becomes AAC (`.m4a`). Resolution and frame rate are lowered only when the size needs it.
- Metadata is removed from compressed videos (phone clips can contain location).
- Only the first audio track is kept, and sound does not go below 8 kbps.
- It uses the encoders built into Android, so the app is about 1 MB. It has no internet access and needs no storage permission.

## Build

You need Java 17 or newer and the Android SDK (`ANDROID_HOME` pointing to it). Then, in this folder:

    ./gradlew :app:assembleDebug

For a signed release, set `VIDCOMP_KEYS` to the folder with the signing key and run `./gradlew :app:assembleRelease`. Phones only accept an update that is signed with the same key.
