#!/usr/bin/env python3
"""Check a rawvk+minecraft log for VVL VUIDs outside the known allowlist and failure markers."""
import argparse
import collections
import re
import sys

KNOWN_ALLOWLIST = {
    "VUID-VkBufferCopy-size-01988",       # pre-existing DH size-0 copy
    "VUID-vkDestroyDevice-device-05137",  # pre-existing Blaze/DH leaked buffers
}
VUID_RE = re.compile(r"VUID-[A-Za-z0-9_-]+")
FAIL_RE = re.compile(
    r"rawvk\] .*(failed|falling back|overflow arena capacity exceeded)|"
    r"GPU LOD scene rebuild failed|falling back to Blaze",
    re.IGNORECASE,
)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("log")
    ap.add_argument("--allowlist", default=None, help="extra VUIDs, one per line")
    ap.add_argument("--require-vvl", action="store_true")
    ap.add_argument("--allow-fallback", action="store_true")
    args = ap.parse_args()
    allow = set(KNOWN_ALLOWLIST)
    if args.allowlist:
        with open(args.allowlist, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line and not line.startswith("#"):
                    allow.add(line)
    with open(args.log, "r", encoding="utf-8", errors="replace") as f:
        text = f.read()
    counts = collections.Counter(VUID_RE.findall(text))
    unknown = {k: v for k, v in counts.items() if k not in allow}
    failures = [] if args.allow_fallback else [m.group(0) for m in FAIL_RE.finditer(text)]
    if args.require_vvl and "Enabling Vulkan validation layers" not in text:
        failures.append("VVL was requested but was not enabled")
    print("VUIDs:", dict(sorted(counts.items())))
    if unknown:
        print("UNKNOWN VUIDs:", unknown, file=sys.stderr)
    if failures:
        print("FALLBACK/FAILURE markers:", len(failures), file=sys.stderr)
        for marker in failures[:10]:
            print("  " + marker.strip()[:200], file=sys.stderr)
    if unknown or failures:
        return 1
    print("LOG CHECK OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
