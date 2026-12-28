#!/usr/bin/env bash
# flyZoom test template: fast forward flight, then spyglass 5s each forward/left/right/back,
# record the main render target at ~30fps and encode an mp4 with ffmpeg.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

JAVA_HOME="${JAVA_HOME:?Set JAVA_HOME to a JDK 25 installation}"
GRADLE_USER_HOME="${GRADLE_USER_HOME:-/tmp/dh-gradle-home}"
SLANGC="${SLANGC:?Set SLANGC to the slangc binary}"
OUT="${RAWVK_VIDEO_OUT:-$ROOT/run/client/rawvk-video}"
FRAMES="$OUT/frames"
LOG="$OUT/run.log"
VIDEO="$OUT/fly_zoom_tour.mp4"
FPS="${RAWVK_VIDEO_FPS:-30}"
SPEED="${RAWVK_TOUR_SPEED:-6.0}"
SETTLE="${RAWVK_TOUR_SETTLE:-15}"
FLIGHT="${RAWVK_TOUR_FLIGHT:-10}"
ZOOM="${RAWVK_TOUR_ZOOM:-5}"
TURN="${RAWVK_TOUR_TURN:-1}"
YAW="${RAWVK_TOUR_YAW:-0}"
PITCH="${RAWVK_TOUR_PITCH:-7}"
POS="${RAWVK_TOUR_POS:-3608.5834744806984,194.34434181485008,-1331.0425047294098}"
export JAVA_HOME GRADLE_USER_HOME
mkdir -p "$OUT"
rm -rf "$FRAMES"
mkdir -p "$FRAMES"

OPTIONS="run/client/options.txt"
orig_pause="$(grep -m1 '^pauseOnLostFocus:' "$OPTIONS" || true)"
restore() {
  if [ -n "$orig_pause" ]; then
    sed -i "s/^pauseOnLostFocus:.*/$orig_pause/" "$OPTIONS"
  fi
}
trap restore EXIT
if [ -n "$orig_pause" ]; then
  sed -i 's/^pauseOnLostFocus:.*/pauseOnLostFocus:false/' "$OPTIONS"
fi

echo "rawvk flyZoom tour: pos=$POS yaw=$YAW pitch=$PITCH speed=$SPEED settle=${SETTLE}s flight=${FLIGHT}s turn=${TURN}s zoom=${ZOOM}s fps=$FPS"
./gradlew :fabric:runClient \
  -PdhSlangc="$SLANGC" \
  -Drawvk.testTemplate=flyZoom \
  -Drawvk.lockPos="$POS" -Drawvk.lockYaw="$YAW" -Drawvk.lockPitch="$PITCH" \
  -Drawvk.lockTime=6000 -Drawvk.lockWeather=clear \
  -Drawvk.lockFlySpeed="$SPEED" \
  -Drawvk.templateSettleSeconds="$SETTLE" \
  -Drawvk.templateFlightSeconds="$FLIGHT" \
  -Drawvk.templateZoomSeconds="$ZOOM" \
  -Drawvk.templateTurnSeconds="$TURN" \
  -Drawvk.recordVideoDir="$FRAMES" -Drawvk.recordVideoFps="$FPS" \
  -Drawvk.autoExit=true \
  --args='--quickPlaySingleplayer testworld' --console=plain > "$LOG" 2>&1

echo "run log: $LOG"
failed=0
if ! grep -q '\[rawvk\] template complete' "$LOG"; then echo 'template did not complete' >&2; failed=1; fi
for dir in forward left right back; do
  if ! grep -q "\[rawvk\] template zoom dir=$dir " "$LOG"; then echo "missing zoom phase: $dir" >&2; failed=1; fi
done
if grep -Eq 'descriptor heap region exhausted|GPU-driven terrain renderer failed|too many GPU mesh slots' "$LOG"; then
  echo 'rawvk fatal failure marker found' >&2; failed=1
fi
echo '--- template phases ---'
grep -E '\[rawvk\] (template |video capture |lock view pos=)' "$LOG" | tail -20 || true
echo '--- rawvk warnings ---'
grep -E 'WARN|ERROR' "$LOG" | grep -E '\[rawvk\]|record cap exceeded|slabs exhausted|input arena full' | tail -10 || true
if [ "$failed" != "0" ]; then
  echo "RAWVK FLY-ZOOM TEST FAILED (frames kept: $FRAMES)" >&2
  exit 1
fi

if [ -f "$FRAMES/frames.txt" ]; then
  (cd "$FRAMES" && ffmpeg -y -hide_banner -loglevel warning -f concat -safe 0 -i frames.txt -vf "fps=$FPS,scale=trunc(iw/2)*2:trunc(ih/2)*2,format=yuv420p" -c:v libx264 -preset veryfast -crf 23 -movflags +faststart "$VIDEO")
else
  (cd "$FRAMES" && ffmpeg -y -hide_banner -loglevel warning -framerate "$FPS" -i frame-%05d.png -vf "scale=trunc(iw/2)*2:trunc(ih/2)*2,format=yuv420p" -c:v libx264 -preset veryfast -crf 23 -movflags +faststart "$VIDEO")
fi
echo "video: $VIDEO"
ffprobe -v error -select_streams v:0 -show_entries stream=width,height,r_frame_rate,nb_frames -show_entries format=duration,size -of default=nw=1 "$VIDEO" || true
if [ "${RAWVK_VIDEO_KEEP_FRAMES:-0}" != "1" ]; then
  rm -rf "$FRAMES"
fi
echo "RAWVK FLY-ZOOM VIDEO OK (log: $LOG, video: $VIDEO)"
