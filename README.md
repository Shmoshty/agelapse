<img src="assets/icon.svg" width="64" height="64" alt="">

# Facelapse

Created in [T3 Code](https://t3.codes).

Facelapse is a local-first Android app for making a face timelapse with one photo per project day (or an ordered undated sequence).
Capture a batch in the app or import existing photos. Face detection, selection, alignment,
playback, backup/restore, and MP4 export all run strictly on the device with zero network permissions.

## Build and test

Use JDK 17, Android SDK Platform 35, and an ARM64-compatible Android target.
The build downloads and SHA-256-verifies the pinned Hermes face-landmarker model. It can
also use an existing copy passed as `-PhermesModel=/path/to/face_landmarker.task`.
Photo processing stays on the device.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.facelapse.app/.MainActivity
```

Shipping `debug` and `release` builds bundle only the Hermes face landmarker (ML Kit is
compiled exclusively into the `research` variant for baseline comparisons). `release` enables
R8 shrinking and resource shrinking.

On an Android emulator, configure a front camera or pass `-camera-front imagefile:/path/to/photo.jpg`
when launching the emulator. Use a physical phone to check real capture framing and responsiveness.

## Import and capture

- **Import** accepts images and ZIP archives (bounded to 64 MiB per image, 1 GiB total staging,
  and 5,000 entries, with live cancellation). Facelapse groups timed photos by project
  day (4:00 a.m. start by default), checks sharpness, eye openness, and crop coverage, and picks
  the best candidate per day. Close winners and quality issues prompt for confirmation, and you
  can override any automatically chosen batch winner during alignment review. Duplicate dates
  default to keeping the existing saved photo.
- **Shoot batch** opens the front camera inside a 3:4 guide matching the captured crop, with eye
  targets and a toggleable baseplate overlay. **Finish batch** ranks candidates by facial anchors
  and image quality (sharpness, eye aspect ratio, crop coverage). On a brand-new timeline, your
  first saved photo establishes your framing guide. Saving onto a day that already has a photo
  opens a side-by-side confirmation defaulting to keeping the saved photo, with options to save
  to another date or replace (undoable). Temporary batch drafts are deleted after saving. Saved
  photos stay private inside Facelapse by default; copying the chosen full-resolution original to
  `Pictures/Facelapse` is opt-in per save or configurable in **Settings**.
- **Settings** lets you change the project day start, toggle automatic gallery copies, choose a
  timeline or standalone baseplate (re-analyzing legacy frames or multi-face frames as needed),
  and create or restore full local **ZIP backups** containing all originals, dates, order, saved
  face choices, baseplate, and playback framing settings. Restore validates all manifest IDs,
  dates, playback order, and SHA-256 digests before committing, remaps restored photos to fresh
  local IDs on the same storage volume, and checks free disk space rather than capping archives
  at 1 GiB. If the local timeline index is ever damaged, the startup recovery screen also lets
  you restore directly from a backup ZIP.
- Active background jobs (import, export, baseplate alignment, backup/restore) and in-progress
  camera batches, import reviews, and editor drafts survive screen rotation. Unsaved camera
  drafts left behind by process death can be resumed or discarded from the timeline.
- **Edit** shows a recyclable filmstrip you can swipe through. The frame in the highlighted
  center slot is active. Up to 10 faces can be detected per photo; tap any face directly or use
  the face chips to switch alignment (kept in sync if the frame is the active baseplate). Touch
  and hold to reorder frames, or use **Options** to move, swap, or **delete** a photo. Unsaved
  order edits warn before leaving, and recent edits, replacements, and deletions can be undone.
- **Compare** shows any two frames side by side or overlaid with adjustable opacity.
  Scrub each photo independently, step through adjacent frames, or jump to a date or undated index.
- Open the main menu and choose **Customize timeline** to adjust zoom (50%–400%), horizontal
  and vertical position, playback speed (1–30 photos/s), and aspect ratio live. Playback decodes
  and prefetches aligned previews and blurred backdrops off the UI thread, with a clear framing
  mask for non-3:4 aspect ratios.
- **Export** renders MP4s on-device using mod-16 H.264 presets (`816×1088`, `720×1280`,
  `1088×1088`, `1280×720`) verified against device encoder capabilities, bounded decode memory,
  range selection by calendar date or undated frame number, cancellation, and destination-copy
  retry without re-encoding.

An archive named with sequential entries such as `undated-000001.jpg` preserves the
order of preselected photos without assigning capture dates. Entries named
`capture-20260804T012000-001.jpg` supply an explicit local capture timestamp, useful
when preparing an archive from an export.

The timeline and its original photos are stored in the app's private storage with automatic OS
backup disabled for privacy. Use **Settings → Back up project (ZIP)** to keep a local archive
before uninstalling or switching phones.

## Face matching research

See [the research harness](research/README.md) for headless archive evaluation and
side-by-side alignment comparisons.
