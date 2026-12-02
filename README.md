<img src="assets/icon.svg" width="64" height="64" alt="">

# Facelapse

Created in [T3 Code](https://t3.codes).

Facelapse is an Android app for making a face timelapse with one photo per calendar day.
Capture a batch in the app or import existing photos. Face detection, selection, alignment,
playback, and MP4 export run on the device.

## Build and run

Use JDK 17, Android SDK Platform 35, and an ARM64-compatible Android target.
The build downloads and verifies the pinned Hermes face-landmarker model. It can
also use an existing copy passed as `-PhermesModel=/path/to/face_landmarker.task`.
Photo processing stays on the device.

```sh
./gradlew :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.facelapse.app/.MainActivity
```

On an Android emulator, configure a front camera or pass `-camera-front imagefile:/path/to/photo.jpg`
when launching the emulator. Use a physical phone to check real capture framing and responsiveness.

## Import and capture

- **Import** accepts images and ZIP archives. Facelapse groups timed photos by project
  day, which starts at 4 a.m. by default, and picks the best candidate for each day.
  Photos with only a date keep that date. Imports ask before replacing a saved frame.
- **Shoot batch** opens the front camera with an eye guide and a baseplate overlay.
  **Finish batch** picks and aligns one shot. Tap the batch thumbnail to review candidates.
  The suggested batch size starts at four and adapts after three saved, aligned
  picks. It aims to cover the shot number of 80% of your last 20 saved picks.
  The suggestion ranges from two to 24. You can finish earlier or take more photos.
  Before saving a capture or import, use **Review alignment** to compare the crop
  with the baseplate at adjustable opacity. After saving a capture, Facelapse deletes the temporary batch.
  The chosen full-resolution photo is automatically copied to `Pictures/Facelapse`.
- **Settings** lets you change the project day start and choose a timeline or standalone
  baseplate. Preview a few frames before applying it to the original photos. If
  upgrading an older project, reselect its baseplate to enable mesh ranking.
- **Edit** shows a filmstrip you can swipe through. The frame in the highlighted
  center slot is active. When it has multiple usable faces, tap the face you want to align.
  Touch and hold a frame to reorder it, or use **Options** to move or swap photos by date.
  The most recent order or date edit can be undone while the app is open.
- **Compare** shows any two frames side by side or overlaid with adjustable opacity.
  Scrub each photo independently, step through adjacent frames, or jump to a date.
- Open the main menu and choose **Customize timeline** to adjust zoom, horizontal
  and vertical position, playback speed, and aspect ratio live. Zoom from 50% to
  400% and drag the photo to pan while the controls are open. Reset either offset
  separately, reset the whole crop, or turn on the grid. **Export** uses those
  settings with the chosen date range.

An archive named with sequential entries such as `undated-000001.jpg` preserves the
order of preselected photos without assigning capture dates. Entries named
`capture-20260804T012000-001.jpg` supply an explicit local capture timestamp, useful
when preparing an archive from an export.

The timeline and its original photos are stored in the app's private storage. Keep any
source archive separately because uninstalling the app removes its local project.

## Face matching research

See [the research harness](research/README.md) for headless archive evaluation and
side-by-side alignment comparisons.
