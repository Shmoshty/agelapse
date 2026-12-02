#!/usr/bin/env python3
"""Build an offline ranking demo from one marked batch in a Hermes research run."""
import argparse
import base64
import io
import json
import math
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile

from PIL import Image, ImageOps

from report import sha256


def preview(source, crop=False):
    with Image.open(source) as image:
        image = ImageOps.exif_transpose(image).convert("RGB")
        if crop:
            image = ImageOps.fit(image, (300, 400))
        else:
            image.thumbnail((320, 400))
        output = io.BytesIO()
        image.save(output, "JPEG", quality=82)
        return "data:image/jpeg;base64," + base64.b64encode(output.getvalue()).decode("ascii")


def main():
    os.umask(0o077)
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("run", "archive", "baseplate", "labels", "output"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    if subprocess.run(["git", "-C", str(args.output.resolve().parent), "rev-parse",
                       "--is-inside-work-tree"], capture_output=True).returncode == 0:
        cli.error("Write the private demo outside Git")
    inputs = json.loads((args.run / "inputs.json").read_text())
    if (inputs["archive_sha256"] != sha256(args.archive)
            or inputs["baseplate_sha256"] != sha256(args.baseplate)):
        cli.error("Use the archive and baseplate from this run")
    batches = json.loads(args.labels.read_text())
    if len(batches) != 1 or not 2 <= len(batches[0]["entries"]) <= 8:
        cli.error("Supply one demonstration batch of two to eight shots")

    with ZipFile(args.run / "results.zip") as results, ZipFile(args.archive) as photos:
        rows = json.loads(results.read("alignment.json"))
        entries = set(batches[0]["entries"])
        shots = []
        for row in rows:
            if row["entry"] not in entries:
                continue
            regions = row.get("hermes_regions")
            if not regions:
                cli.error("Every demo shot needs a Hermes region breakdown")
            if not math.isclose(sum(region["contribution"] for region in regions), row["hermes_error"]):
                cli.error("Region contributions do not match the reported total")
            shots.append({
                "label": f"Shot {len(shots) + 1}", "score": row["hermes_score"],
                "error": row["hermes_error"], "coverage": row["crop_coverage"], "regions": regions,
                "aligned": preview(io.BytesIO(results.read(f"frames/{row['sequence']:06d}.jpg"))),
                "original": preview(io.BytesIO(photos.read(row["entry"]))),
            })
    if len(shots) != len(entries):
        cli.error("A marked demo shot is missing from the results")
    shots.sort(key=lambda shot: shot["score"], reverse=True)
    data = json.dumps({"shots": shots, "reference": preview(args.baseplate, crop=True)})
    template = Path(__file__).with_name("demo.html").read_text()
    fragment = template.replace("__DEMO_DATA__", data)
    document = """<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Facelapse ranking demo</title>
<body style="background:#151920;margin:24px auto;padding:0 14px;max-width:760px">"""
    with args.output.open("x") as stream:
        stream.write(document + fragment + "</body></html>")
    if args.output.stat().st_size > 1_000_000:
        print("Standalone demo created. Reduce the batch size for an inline preview.")
    print(args.output)


if __name__ == "__main__":
    main()
