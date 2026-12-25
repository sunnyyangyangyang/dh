#!/usr/bin/env python3
"""Compare two rawvk color/depth dumps (same-camera GPU vs CPU baseline)."""
import argparse
import array
import json
import sys

DEFAULT_DEPTH_EPS = 2e-4
DEFAULT_COLOR_DELTA = 10

def read_file(path):
    with open(path, "rb") as f:
        return f.read()


def compare(gpu_rgba, gpu_depth, cpu_rgba, cpu_depth, depth_eps, color_delta):
    if len(gpu_rgba) != len(cpu_rgba) or len(gpu_depth) != len(cpu_depth):
        raise ValueError(
            f"dump sizes differ: gpu color={len(gpu_rgba)} depth={len(gpu_depth)} "
            f"cpu color={len(cpu_rgba)} depth={len(cpu_depth)}"
        )
    if len(gpu_rgba) % 4 != 0 or len(gpu_depth) % 4 != 0:
        raise ValueError("dump sizes must be multiples of 4")
    n = len(gpu_depth) // 4
    if len(gpu_rgba) // 4 != n:
        raise ValueError("color and depth pixel counts differ")
    colors_g = array.array("I")
    colors_g.frombytes(gpu_rgba)
    colors_c = array.array("I")
    colors_c.frombytes(cpu_rgba)
    depth_g = array.array("f")
    depth_g.frombytes(gpu_depth)
    depth_c = array.array("f")
    depth_c.frombytes(cpu_depth)

    gpu_nz = 0
    cpu_nz = 0
    both = 0
    close = 0
    same = 0
    for i in range(n):
        dg = depth_g[i]
        dc = depth_c[i]
        gnz = dg != 0.0
        cnz = dc != 0.0
        if gnz:
            gpu_nz += 1
        if cnz:
            cpu_nz += 1
        if not (gnz and cnz):
            continue
        both += 1
        if abs(dg - dc) >= depth_eps:
            continue
        close += 1
        ag = colors_g[i]
        ac = colors_c[i]
        if (
            abs((ag & 0xFF) - (ac & 0xFF)) <= color_delta
            and abs(((ag >> 8) & 0xFF) - ((ac >> 8) & 0xFF)) <= color_delta
            and abs(((ag >> 16) & 0xFF) - ((ac >> 16) & 0xFF)) <= color_delta
            and abs(((ag >> 24) & 0xFF) - ((ac >> 24) & 0xFF)) <= color_delta
        ):
            same += 1

    denom = max(gpu_nz, cpu_nz, 1)
    return {
        "pixels": n,
        "gpuNonZero": gpu_nz,
        "cpuNonZero": cpu_nz,
        "bothNonZero": both,
        "closeDepth": close,
        "sameColor": same,
        "depthMismatchRatio": (both - close) / max(both, 1),
        "colorMismatchRatio": (close - same) / max(close, 1),
        "silhouetteRatio": abs(gpu_nz - cpu_nz) / denom,
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--gpu-dir", required=True)
    ap.add_argument("--cpu-dir", required=True)
    ap.add_argument("--depth-eps", type=float, default=DEFAULT_DEPTH_EPS)
    ap.add_argument("--color-delta", type=int, default=DEFAULT_COLOR_DELTA)
    ap.add_argument("--max-depth-mismatch", type=float, default=0.05)
    ap.add_argument("--max-color-mismatch", type=float, default=0.04)
    ap.add_argument("--max-silhouette", type=float, default=0.10)
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()
    gpu_rgba = read_file(f"{args.gpu_dir}/dh-color.rgba")
    gpu_depth = read_file(f"{args.gpu_dir}/dh-depth.f32")
    cpu_rgba = read_file(f"{args.cpu_dir}/dh-color.rgba")
    cpu_depth = read_file(f"{args.cpu_dir}/dh-depth.f32")
    m = compare(gpu_rgba, gpu_depth, cpu_rgba, cpu_depth, args.depth_eps, args.color_delta)
    if args.json:
        print(json.dumps(m, indent=2, sort_keys=True))
    else:
        print(
            "pixels={pixels} nonzero gpu={gpuNonZero} cpu={cpuNonZero} "
            "both={bothNonZero} closeDepth={closeDepth} sameColor={sameColor} "
            "depthMismatch={depthMismatchRatio:.4f} colorMismatch={colorMismatchRatio:.4f} "
            "silhouette={silhouetteRatio:.4f}".format(**m)
        )
    failures = []
    if m["depthMismatchRatio"] > args.max_depth_mismatch:
        failures.append(f"depthMismatch {m['depthMismatchRatio']:.4f} > {args.max_depth_mismatch}")
    if m["colorMismatchRatio"] > args.max_color_mismatch:
        failures.append(f"colorMismatch {m['colorMismatchRatio']:.4f} > {args.max_color_mismatch}")
    if m["silhouetteRatio"] > args.max_silhouette:
        failures.append(f"silhouette {m['silhouetteRatio']:.4f} > {args.max_silhouette}")
    if failures:
        print("PARITY FAIL: " + "; ".join(failures), file=sys.stderr)
        return 1
    print("PARITY OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
