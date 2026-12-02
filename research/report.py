#!/usr/bin/env python3
"""Summarize or compare private Facelapse research runs."""
import argparse
from collections import Counter
import hashlib
import json
import math
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
from zipfile import ZipFile


def describe(values):
    if not values:
        return {"n": 0}
    ordered = sorted(values)
    return {
        "n": len(values),
        "mean": statistics.mean(values),
        "median": statistics.median(values),
        "p95": ordered[math.ceil(0.95 * len(values)) - 1],
        "min": ordered[0],
    }


def load(run):
    with ZipFile(run / "results.zip") as bundle:
        return json.loads(bundle.read("alignment.json")), json.loads(bundle.read("ranking.json"))


def summarize(rows, ranking):
    rendered = [row for row in rows if "crop_coverage" in row]
    aligned = [row for row in rendered if row["fallback"] is None]
    coverage = [row["crop_coverage"] for row in aligned]
    measurable = [row for row in ranking if row["measurable"]]
    unique = [row for row in measurable if not row["top_tied"]]
    drift = {}
    for landmark in ("nose", "mouth"):
        offset = landmark + "_offset"
        adjacent = [
            math.hypot(current[landmark + "_x"] - previous[landmark + "_x"],
                       current[landmark + "_y"] - previous[landmark + "_y"])
            for previous, current in zip(rows, rows[1:])
            if offset in previous and offset in current
        ]
        drift[landmark] = {
            "offset_from_baseplate": describe([row[offset] for row in rows if offset in row]),
            "adjacent_frame_displacement": describe(adjacent),
        }
    return {
        "alignment": {
            "input": len(rows),
            "aligned": len(aligned),
            "centered": len(rendered) - len(aligned),
            "unrendered": len(rows) - len(rendered),
            "fallback_causes": dict(Counter(row["fallback"] for row in rows if row["fallback"])),
            "manual_faces": sum("manual_face" in row for row in aligned),
            "extra_zoom_factor": describe([row.get("extra_zoom_factor", 1) for row in aligned]),
            "zoomed_frames": sum(row.get("extra_zoom_factor", 1) > 1.00001 for row in aligned),
            "aligned_crop_coverage_estimate": describe(coverage),
            "aligned_coverage_below_93_percent": sum(value < 0.93 for value in coverage),
            "aligned_coverage_below_100_percent": sum(value < 1 for value in coverage),
            "landmark_drift_proxy_in_baseplate_eye_spans": drift,
        },
        "ranking": {
            "marked_batches": len(ranking),
            "measurable_batches": len(measurable),
            "unique_winners": len(unique),
            "tied_winners": len(measurable) - len(unique),
            "close_winner_confirmations": sum(row.get("close_winner_confirmation", False) for row in measurable),
            "winners_with_quality_cues": sum(row.get("winner_has_quality_cue", False) for row in measurable),
            "agreed_unique_winners": sum(row["agrees"] for row in unique),
            "disagreements_flagged_for_close_review": sum(
                not row["agrees"] and row.get("close_winner_confirmation", False) for row in unique
            ),
            "agreement_among_unique_winners": statistics.mean(row["agrees"] for row in unique) if unique else None,
        },
    }


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def playback(before, after, output, fps):
    if output.exists():
        raise ValueError("Choose a new playback file")
    # Require the same pixels and ordering on both sides, using the private run metadata.
    expected = ("archive_sha256", "baseplate_sha256")
    left_meta = json.loads((before / "inputs.json").read_text())
    right_meta = json.loads((after / "inputs.json").read_text())
    if any(left_meta[key] != right_meta[key] for key in expected):
        raise ValueError("Playback requires the same archive and baseplate")
    left, left_ranking = load(before)
    right, right_ranking = load(after)
    if [row["entry"] for row in left] != [row["entry"] for row in right]:
        raise ValueError("Playback requires matching frame order")
    with tempfile.TemporaryDirectory(dir=output.parent) as temp:
        folders = [Path(temp) / side for side in ("before", "after")]
        common = {row["sequence"] for row in left if "crop_coverage" in row} & {
            row["sequence"] for row in right if "crop_coverage" in row
        }
        if not common:
            raise ValueError("No shared rendered frames")
        for run, folder in zip((before, after), folders):
            folder.mkdir()
            with ZipFile(run / "results.zip") as bundle:
                for index, sequence in enumerate(sorted(common), 1):
                    photo = bundle.read(f"frames/{sequence:06d}.jpg")
                    (folder / f"{index:06d}.jpg").write_bytes(photo)
        video = Path(temp) / "comparison.mp4"
        command = ["ffmpeg", "-hide_banner", "-loglevel", "error"]
        for folder in folders:
            command += ["-framerate", str(fps), "-i", str(folder / "%06d.jpg")]
        command += ["-filter_complex", "[0:v][1:v]hstack", "-c:v", "libx264",
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart", str(video)]
        subprocess.run(command, check=True)
        video.rename(output)
    print(json.dumps({"before": summarize(left, left_ranking), "after": summarize(right, right_ranking),
                      "compared_frames": len(common)}, indent=2))


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    summary = actions.add_parser("summarize")
    summary.add_argument("run", type=Path)
    summary.add_argument("--archive", required=True, type=Path)
    summary.add_argument("--baseplate", required=True, type=Path)
    summary.add_argument("--alignment", default="eyes", choices=("eyes", "fill"))
    summary.add_argument("--method", default="mlkit", choices=("mlkit", "hermes"))
    compare = actions.add_parser("compare")
    compare.add_argument("before", type=Path)
    compare.add_argument("after", type=Path)
    compare.add_argument("output", type=Path)
    compare.add_argument("--fps", type=int, default=6)
    args = parser.parse_args()
    if args.action == "summarize":
        result = json.dumps(summarize(*load(args.run)), indent=2)
        (args.run / "summary.json").write_text(result + "\n")
        (args.run / "inputs.json").write_text(json.dumps({
            "archive_sha256": sha256(args.archive), "baseplate_sha256": sha256(args.baseplate),
            "alignment": args.alignment, "method": args.method
        }, indent=2) + "\n")
        print(result)
    else:
        parent = args.output.resolve().parent
        if subprocess.run(["git", "-C", str(parent), "rev-parse", "--is-inside-work-tree"],
                          capture_output=True).returncode == 0:
            parser.error("Choose an output path outside Git worktrees")
        if args.fps < 1:
            parser.error("--fps must be positive")
        playback(args.before, args.after, args.output, args.fps)


if __name__ == "__main__":
    main()
