<img src="assets/icon.svg" width="64" height="64" alt="">

# Facelapse

Created in [T3 Code](https://t3.codes).

Facelapse is an Android app for making a face timelapse with one photo per calendar day.
Capture a batch in the app or import existing photos. Face detection, selection, alignment,
playback, and MP4 export run on the device.

## Build and run

Use JDK 17 and Android SDK Platform 35. Set `ANDROID_HOME` to the SDK directory or
open the project in Android Studio.

```sh
./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.facelapse.app/.MainActivity
```

On an Android emulator, configure a front camera or pass `-camera-front imagefile:/path/to/photo.jpg`
when launching the emulator. Use a physical phone to check real capture framing and responsiveness.

## Import and capture

- **Import photos** accepts images and ZIP archives. Facelapse groups timed photos by project
  day, which starts at 4 a.m. by default, and picks the best candidate for each day.
  Photos with only a date keep that date. Imports ask before replacing a saved frame.
- **Shoot batch** opens the front camera with an eye guide and a baseplate overlay.
  **Finish batch** picks and aligns one shot. Tap the batch thumbnail to review candidates
  before saving. When the selected photo is saved, Facelapse deletes the temporary batch.
  The chosen full-resolution photo is automatically copied to `Pictures/Facelapse`.
- **Settings** lets you change the project day start and choose a timeline or standalone
  baseplate. Preview a few frames before applying it to the original photos.
- **Edit timeline** supports drag-and-drop playback order and moving or swapping photos by date.
  The most recent timeline edit can be undone while the app is open.
- **Compare** shows any two frames side by side or overlaid with adjustable opacity.
  Scrub each photo independently, step through adjacent frames, or jump to a date.
- Open the main menu and choose **Customize timeline** to change zoom, playback speed, or
  aspect ratio live. **Export** uses those settings and lets you choose a date range.

An archive named with sequential entries such as `undated-000001.jpg` preserves the
order of preselected photos without assigning capture dates. Entries named
`capture-20260804T012000-001.jpg` supply an explicit local capture timestamp, useful
when preparing an archive from an export.

The timeline and its original photos are stored in the app's private storage. Keep any
source archive separately because uninstalling the app removes its local project.
