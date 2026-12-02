# FaceTime face matching and alignment research

The Android instrumentation runner calls the app’s ML Kit detector, shot scorer, alignment transform, and renderer. It installs a separate `com.facelapse.app.research` package and runs headlessly. Its cache is independent of the existing FaceTime timeline. Each run stages inputs in a temporary package-private directory and removes it on exit.

## Run the alignment baseline

Use JDK 17, Android SDK Platform 35, a booted Android device or emulator, and Python 3.11 or newer. Set `ANDROID_HOME` and select a device by its ADB serial. Create an output parent outside Git, then use a new directory for each run.

```sh
research/face-research SERIAL /private/archive.zip /private/baseplate.jpg /private/runs/eyes
FACETIME_ALIGNMENT=fill research/face-research \
  SERIAL /private/archive.zip /private/baseplate.jpg /private/runs/fill
python3 research/report.py compare /private/runs/eyes /private/runs/fill \
  /private/runs/eyes-vs-fill.mp4
```

`compare` requires FFmpeg with libx264. Playback follows ZIP entry order and synchronizes the same rendered frames from both runs, baseline on the left and experiment on the right. The command prints both sets of stats and the number of frames shown. Both runs must use the same archive and baseplate. Keep the originals, rendered frames, labels, and reports outside Git.

- **Coverage** estimates the fraction of the output that maps inside the source image, using a 64 × 64 grid. The summary counts low-coverage crops among aligned frames.
- **Landmark drift proxies** measure the projected nose base and lower lip against the baseplate and between consecutive aligned frames in playback order. Distances use the baseplate’s interocular distance as the unit. Adjacent pairs with a centered frame or missing landmark are omitted. Pose, expression, and detector jitter all affect these measurements.
- **Fallbacks** count separately from crop coverage. The two-eye baseline centers images with no face, multiple faces, missing eye landmarks, or eyes too close to align. Decode and detector errors are tracked separately.
- **Crop fill** is opt-in. It scales the two-eye crop around the aligned eye midpoint, up to 1.25×. The additional zoom changes apparent face size. Shot scoring uses the existing two-eye crop in both modes.
- **Manual face comparison** uses `FACETIME_FACES=/private/faces.json`. Provide an object mapping exact ZIP entry names to one-based selectable face numbers in left-to-right order. The detailed report in `results.zip` gives the normalized bounding boxes in that order. Compare runs with and without the labels to measure the change. `FACETIME_CHECK_SELECTION=true` additionally checks crop replacement, baseplate application, and store reload on a selectable multi-face frame in temporary project storage.

In the app, **Choose face** is available from timeline frame options and from capture or import review for centered shots. It previews the aligned crop as you switch faces. The saved frame keeps the chosen source eye coordinates, so changing the baseplate reuses that face. The baseplate import can also ask which face to use when automatic alignment is unavailable.

## Measure shot ranking on marked batches

The historical preselected archive measures alignment. It has one previously chosen frame per day, so it yields zero pick-agreement observations. For ranking, create a new ZIP with all competing shots from each batch. Record the preferred pick independently of the ranker and pass a private JSON file as the fifth argument to `face-research`. Each batch contains at least two entries. Use the exact ZIP paths and include any entry in at most one batch.

```json
[
  {
    "entries": ["batch-a/shot-1.jpg", "batch-a/shot-2.jpg"],
    "preferred": "batch-a/shot-2.jpg"
  }
]
```

The runner reports agreement among unique top scores, exact ties, and batches eligible for close-winner confirmation. The ranker keeps archive order for exact ties. A batch with a decode or detector failure is excluded from agreement. Manual face labels affect alignment evaluation only.

The app currently requests winner confirmation when the two best distinct import shots or the two best capture shots both pass the quality cues and their scores differ by at most three points. This cutoff is provisional. With marked batches, compare how often confirmations catch a disagreement and how many extra reviews they require.
