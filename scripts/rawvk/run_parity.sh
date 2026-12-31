#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

JAVA_HOME="${JAVA_HOME:?Set JAVA_HOME to a JDK 25 installation}"
GRADLE_USER_HOME="${GRADLE_USER_HOME:-/tmp/dh-gradle-home}"
SLANGC="${SLANGC:?Set SLANGC to the slangc binary}"
OUT="${RAWVK_PARITY_OUT:-$(mktemp -d "${TMPDIR:-/tmp}/rawvk-parity.XXXXXX")}"
FRAMES="${RAWVK_PARITY_FRAMES:-800}"
VVL="${RAWVK_PARITY_VVL:-0}"
export JAVA_HOME GRADLE_USER_HOME

# view_name|lockPos|yaw|pitch
DEFAULT_VIEWS=(
  "golden|3608.5834744806984,194.34434181485008,-1331.0425047294098|0|15"
  "east|3608.5834744806984,194.34434181485008,-1331.0425047294098|90|15"
)
if [[ -n "${RAWVK_PARITY_VIEWS:-}" ]]; then
  IFS=';' read -r -a VIEWS <<< "$RAWVK_PARITY_VIEWS"
else
  VIEWS=("${DEFAULT_VIEWS[@]}")
fi

if ! python3 -c "import sys; sys.exit(0)" >/dev/null 2>&1; then
  echo "python3 is required" >&2
  exit 2
fi
chmod +x "$ROOT/scripts/rawvk/parity.py" "$ROOT/scripts/rawvk/check_vvl_log.py" 2>/dev/null || true

run_client() {
  local log="$1" lockpos="$2" yaw="$3" pitch="$4"; shift 4
  # -Drawvk.* arguments must be Gradle system properties (build.gradle forwards them to the
  # runClient JVM); putting them inside --args makes Minecraft ignore them silently.
  local gradle_flags=()
  local app_args=()
  local arg
  for arg in "$@"; do
    if [[ "$arg" == -Drawvk.* ]]; then gradle_flags+=("$arg"); else app_args+=("$arg"); fi
  done
  ./gradlew :fabric:runClient \
    -PdhSlangc="$SLANGC" \
    "${gradle_flags[@]}" \
    -Drawvk.lockView=true -Drawvk.lockTime=6000 -Drawvk.lockWeather=clear \
    -Drawvk.lockPos="$lockpos" -Drawvk.lockYaw="$yaw" -Drawvk.lockPitch="$pitch" \
    -Drawvk.dumpAt="$FRAMES" -Drawvk.autoExit=true \
    --args="${app_args[*]}" --console=plain > "$log" 2>&1
}

capture_dump() {
  local dst="$1"
  mkdir -p "$dst"
  cp run/client/rawvk-dump/dh-color.rgba "$dst/dh-color.rgba"
  cp run/client/rawvk-dump/dh-depth.f32 "$dst/dh-depth.f32"
}

echo "rawvk parity output: $OUT (frames=$FRAMES)"
failed=0
for spec in "${VIEWS[@]}"; do
  IFS='|' read -r name lockpos yaw pitch <<< "$spec"
  echo "=== view $name (yaw=$yaw pitch=$pitch) ==="
  gpu_dir="$OUT/$name/gpu"
  cpu_dir="$OUT/$name/cpu"
  gpu_log="$OUT/$name/gpu.log"
  cpu_log="$OUT/$name/cpu.log"
  mkdir -p "$OUT/$name"

  run_client "$gpu_log" "$lockpos" "$yaw" "$pitch" "--quickPlaySingleplayer testworld"
  capture_dump "$gpu_dir"
  python3 scripts/rawvk/check_vvl_log.py "$gpu_log" --allowlist scripts/rawvk/vvl-allowlist.txt || failed=1

  run_client "$cpu_log" "$lockpos" "$yaw" "$pitch" "--quickPlaySingleplayer testworld" -Drawvk.gpuMesh=false
  capture_dump "$cpu_dir"
  python3 scripts/rawvk/check_vvl_log.py "$cpu_log" --allowlist scripts/rawvk/vvl-allowlist.txt || failed=1

  if ! python3 scripts/rawvk/parity.py --gpu-dir "$gpu_dir" --cpu-dir "$cpu_dir"; then
    failed=1
  fi
done

if [[ "$VVL" == "1" ]]; then
  echo "=== VVL GPU validation pass ==="
  vvl_dir="$OUT/vvl"
  mkdir -p "$vvl_dir"
  golden="${VIEWS[0]}"
  IFS='|' read -r _ lockpos yaw pitch <<< "$golden"
  run_client "$OUT/vvl/gpu-vvl.log" "$lockpos" "$yaw" "$pitch" "--vulkanValidation --quickPlaySingleplayer testworld"
  python3 scripts/rawvk/check_vvl_log.py "$OUT/vvl/gpu-vvl.log" \
    --allowlist scripts/rawvk/vvl-allowlist.txt --require-vvl || failed=1
fi

if [[ "$failed" != "0" ]]; then
  echo "RAWVK PARITY SUITE FAILED (artifacts: $OUT)" >&2
  exit 1
fi
echo "RAWVK PARITY SUITE OK (artifacts: $OUT)"
