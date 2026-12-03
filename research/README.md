# Facelapse face matching and alignment research

The Android instrumentation runner calls the app’s ML Kit detector, shot scorer, alignment transform, and renderer. It installs a separate `com.facelapse.app.research` package and runs headlessly. Its cache is independent of the existing Facelapse timeline. Each run stages inputs in a temporary package-private directory and removes it on exit.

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

In the ML Kit baseline, the app requests winner confirmation when the two best distinct import shots or the two best capture shots both pass the quality cues and their scores differ by at most three points. This cutoff is provisional. With marked batches, compare how often confirmations catch a disagreement and how many extra reviews they require.

## Run the Hermes method

The normal app build uses the verified Hermes model on ARM64-compatible targets.
The research command defaults to the ML Kit baseline for comparison. Set
`FACELAPSE_METHOD=hermes` to use the same pinned model as the app, or supply a local
copy with `FACELAPSE_HERMES_MODEL`. Research uses the separate package
`com.facelapse.app.research`.

```sh
FACELAPSE_METHOD=hermes \
  research/face-research SERIAL /private/archive.zip /private/baseplate.jpg /private/runs/hermes
```

In the Hermes build, import or select a newly analyzed baseplate so the app has
its mesh anchors. Existing saves keep their eye anchors and remain readable.
Competing shots require a manual pick until a mesh baseplate is available.

Hermes aligns the midpoints of the inner and outer eye corners by translation,
rotation, and uniform scale, and supports detecting up to 10 faces per photo for
group-photo face selection. It scores facial regions after alignment, using
each region's mean distance from the reference and normalizing by reference
eye distance. The weights are **central face 40%, mouth 20%, eyelids 18%,
brows 12%, and jaw 10%**. Scoring also enforces sharpness, eye-aspect-ratio blink,
and crop-coverage quality gates so blurry, blinked, or heavily clipped shots do
not silently win a batch. Clean shots within `0.015` interocular residual units
go to the confirmation screen. The headless report includes the scores for
aligned frames, adjacent-frame landmark drift, and ranking agreement for
explicitly marked batches.

The Android path uses the pinned Hermes model with the app's preview canvas and
image decoder. Images are capped at 2,000 pixels on the long side for inference.
The Android and desktop crops can differ at the pixel level. When comparing with
the ML Kit baseline, the nose and mouth drift estimates use different detectors'
landmarks. Treat the resulting differences as detector-dependent proxies.

## Inspect a ranking decision

Use a fresh Hermes run with one marked demonstration batch of two to eight
scored shots. The headless runner records the five actual region deductions in
`alignment.json`. With Pillow available, generate an offline interactive report
outside Git.

```sh
python3 -B research/demo.py /private/runs/hermes-batch /private/batch.zip \
  /private/baseplate.jpg /private/batches.json /private/ranking-demo.html
```

The report embeds the original and aligned photos. Open it locally and select a
shot to compare it with the baseplate, inspect the weights and deductions, and
see the margin to the top score.

Use the shot buttons to choose the top photo and the **Bottom photo** menu to
choose another aligned shot or the baseplate. The opacity slider blends the two
in the same crop coordinates. The feature weights and deductions always describe
the selected top shot against the baseplate.
