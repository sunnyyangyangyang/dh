#!/usr/bin/env python3
"""Summarize [rawvk] GPU timing lines from one or more client logs."""
import argparse
import re

TIMING_RE = re.compile(
    r"GPU timings avg over (\d+) frames: mesh=([0-9.]+) ms select=([0-9.]+) ms "
    r"cull=([0-9.]+) ms draw=([0-9.]+) ms total=([0-9.]+) ms"
)
DEVICE_RE = re.compile(r"Graphics Device: (.*)")
VENDOR_RE = re.compile(r"Graphics Vendor: (.*)")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("logs", nargs="+")
    args = ap.parse_args()
    for path in args.logs:
        text = open(path, "r", encoding="utf-8", errors="replace").read()
        device = DEVICE_RE.search(text)
        vendor = VENDOR_RE.search(text)
        sums = [0.0, 0.0, 0.0, 0.0, 0.0]
        frames = 0
        rows = 0
        for m in TIMING_RE.finditer(text):
            n = int(m.group(1))
            vals = [float(m.group(i)) for i in range(2, 7)]
            for i in range(5):
                sums[i] += vals[i] * n
            frames += n
            rows += 1
        if frames == 0:
            print(path + ": no GPU timing lines found")
            continue
        avg = [s / frames for s in sums]
        print(
            "%s | %s | %s | samples=%d frames=%d | mesh=%.3f select=%.3f cull=%.3f draw=%.3f total=%.3f ms"
            % (
                path,
                vendor.group(1).strip() if vendor else "?",
                device.group(1).strip() if device else "?",
                rows,
                frames,
                avg[0], avg[1], avg[2], avg[3], avg[4],
            )
        )


if __name__ == "__main__":
    main()
