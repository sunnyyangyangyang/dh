#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

JAVA_HOME="${JAVA_HOME:?Set JAVA_HOME to a JDK 25 installation}"
GRADLE_USER_HOME="${GRADLE_USER_HOME:-/tmp/dh-gradle-home}"
SLANGC="${SLANGC:?Set SLANGC to the slangc binary}"
OUT="${RAWVK_FLIGHT_OUT:-$(mktemp -d "${TMPDIR:-/tmp}/rawvk-flight.XXXXXX")}"
FRAMES="${RAWVK_FLIGHT_FRAMES:-600}"
SPEED="${RAWVK_FLIGHT_SPEED:-6.0}"
export JAVA_HOME GRADLE_USER_HOME
mkdir -p "$OUT"

LOG="$OUT/flight.log"
echo "rawvk flight test: speed=$SPEED blocks/tick frames=$FRAMES out=$OUT"
./gradlew :fabric:runClient \
  -PdhSlangc="$SLANGC" \
  -Drawvk.lockView=true -Drawvk.lockTime=6000 -Drawvk.lockWeather=clear \
  -Drawvk.lockPos=3608.5834744806984,194.34434181485008,-1331.0425047294098 \
  -Drawvk.lockYaw=0 -Drawvk.lockPitch=15 \
  -Drawvk.lockFlySpeed="$SPEED" \
  -Drawvk.dumpAt="$FRAMES" -Drawvk.autoExit=true \
  -Drawvk.validateScene=true \
  --args='--quickPlaySingleplayer testworld' --console=plain > "$LOG" 2>&1

mkdir -p "$OUT/dump"
cp run/client/rawvk-dump/dh-color.rgba run/client/rawvk-dump/dh-depth.f32 run/client/rawvk-dump/dh-color.png "$OUT/dump/" 2>/dev/null || true
cp run/client/screenshots/rawvk-mc.png "$OUT/dump/mc-screenshot.png" 2>/dev/null || true
failed=0
if ! python3 scripts/rawvk/check_vvl_log.py "$LOG" --allowlist scripts/rawvk/vvl-allowlist.txt --allow-fallback; then failed=1; fi
if ! grep -q 'lock flight tick=' "$LOG"; then echo 'flight did not advance' >&2; failed=1; fi
if grep -Eq 'scene validate:.*(missing=[1-9]|extra=[1-9]|wordMismatches=[1-9]|countMismatches=[1-9]|wrapperMismatches=[1-9]|rootMismatches=[1-9])' "$LOG"; then echo 'scene validation mismatch during flight' >&2; failed=1; fi
if grep -Eq 'gpuNodeMismatches=[1-9]|gpuWrapperMismatches=[1-9]' "$LOG"; then echo 'GPU scene validation mismatch during flight' >&2; failed=1; fi
if grep -Eq 'overflow arena capacity exceeded|lost=[1-9]|capHits=[1-9]' "$LOG"; then echo 'mesh record loss/cap-hit during flight' >&2; failed=1; fi
echo '--- flight summary ---'
grep -E 'lock flight tick=|scene validate: collector|mesh record stats|GPU timings' "$LOG" | tail -12 || true
if [[ "$failed" != "0" ]]; then echo "RAWVK FLIGHT TEST FAILED (artifacts: $OUT)" >&2; exit 1; fi
echo "RAWVK FLIGHT TEST OK (artifacts: $OUT)"
