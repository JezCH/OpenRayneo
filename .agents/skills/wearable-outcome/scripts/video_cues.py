#!/usr/bin/env python3
"""Extract bounded cue evidence from an explicitly supplied local video only."""
import argparse
import json
import math
import re
import subprocess
from pathlib import Path


def run(argv):
    return subprocess.run(argv, stdin=subprocess.DEVNULL, capture_output=True,
                          text=True, timeout=60, check=True)


def finite(value):
    result = float(value)
    if not math.isfinite(result):
        raise ValueError("non-finite timestamp")
    return result


def extract(video, output, times):
    video = Path(video).resolve(strict=True)
    if not video.is_file() or video.suffix.lower() not in {".mp4", ".mov", ".mkv", ".webm"}:
        raise ValueError("an explicit local MP4/MOV/MKV/WebM file is required")
    if not 1 <= len(times) <= 12 or len(set(times)) != len(times):
        raise ValueError("request 1–12 distinct cue times")
    times = [finite(t) for t in times]
    meta = json.loads(run(["ffprobe", "-v", "error", "-protocol_whitelist", "file",
                           "-select_streams", "V:0", "-show_entries",
                           "format=start_time,duration:stream=index", "-of", "json", str(video)]).stdout)
    if not meta.get("streams"):
        raise ValueError("no playable video stream")
    start = finite(meta["format"]["start_time"])
    duration = finite(meta["format"]["duration"])
    if any(t < 0 or t >= duration for t in times):
        raise ValueError("cue outside video duration")
    output = Path(output).resolve()
    output.mkdir(exist_ok=False)
    rows = []
    for i, cue in enumerate(times, 1):
        frame = output / f"cue-{i:02d}.png"
        proc = run(["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "info", "-copyts",
                    "-ss", str(cue), "-protocol_whitelist", "file", "-i", str(video),
                    "-map", "0:V:0", "-frames:v", "1", "-vf",
                    "scale=w='min(1024,iw)':h='min(1024,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2,showinfo",
                    "-n", str(frame)])
        # showinfo can log a frame even when output fails; require both artifacts.
        match = re.search(r"\bpts_time:([^\s]+).*?\bs:(\d+)x(\d+)\b", proc.stderr)
        if not match or not frame.is_file() or frame.stat().st_size == 0:
            raise ValueError(f"no encoded frame at requested cue {cue}")
        pts = finite(match[1])
        rows.append({"file": frame.name, "requested_seconds": cue,
                     "source_pts_seconds": pts, "relative_pts_seconds": round(pts-start, 6),
                     "width": int(match[2]), "height": int(match[3])})
    manifest = {"source": video.name, "container_start_seconds": start,
                "duration_seconds": duration, "frames": rows,
                "scope": "local decoded frames only; not physical device acceptance"}
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("video")
    parser.add_argument("output", help="new directory under the existing ignored analysis location")
    parser.add_argument("times", type=float, nargs="+")
    args = parser.parse_args()
    try:
        print(json.dumps(extract(args.video, args.output, args.times), indent=2))
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"Cue extraction incomplete: {exc}\n")


if __name__ == "__main__":
    main()
