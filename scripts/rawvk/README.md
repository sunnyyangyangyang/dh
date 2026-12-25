# rawvk test tooling

- `parity.py` — compare a GPU dump directory with a same-session CPU baseline dump
  (`dh-color.rgba`, `dh-depth.f32`); prints depth/color/silhouette mismatch ratios and
  enforces thresholds.
- `check_vvl_log.py` — fail on VUIDs outside `vvl-allowlist.txt` (plus the built-in
  known allowlist) and on rawvk fallback/failure markers.
- `run_parity.sh` — runs locked-camera GPU/CPU pairs on testworld for several viewpoints,
  runs the Python comparator, and optionally runs one extra VVL-validated GPU pass.
- `flight_test.sh` — fast-forward-flight stress test: holds yaw/pitch, flies the locked
  camera forward at `RAWVK_FLIGHT_SPEED` blocks/tick (default 6) for `RAWVK_FLIGHT_FRAMES`
  frames, checks scene/GPU-scene validation, mesh loss/cap hits, and saves the final dump
  plus log. Run only while testworld is not open in another game instance.

Example (needs display access, e.g. `danger-full-access` in DSH):

```bash
RAWVK_PARITY_VVL=1 scripts/rawvk/run_parity.sh
```

Environment overrides: `JAVA_HOME`, `GRADLE_USER_HOME`, `SLANGC`,
`RAWVK_PARITY_OUT`, `RAWVK_PARITY_FRAMES`, `RAWVK_PARITY_VIEWS`.
