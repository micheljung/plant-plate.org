#!/usr/bin/env bash
# Builds basemap.pmtiles, the map's basemap (Protomaps basemap schema, CH and DE), by extracting from
# a Protomaps planet build; downloads only the needed byte ranges. With OVERVIEW=1 it builds
# overview.pmtiles instead: the same schema at low zoom over the map's whole MAX_BOUNDS, drawn beneath
# the basemap so no grey shows outside CH and DE.
#
# Usage:   scripts/build-basemap-pmtiles.sh <YYYYMMDD|latest> [output]
#          default output: ./basemap.pmtiles, with OVERVIEW=1 ./overview.pmtiles
# Env:     MAXZOOM   optional integer 0..16, default 12 (with OVERVIEW=1: 6).
#          OVERVIEW  optional, 1 builds the overview (bbox MAX_BOUNDS, default MAXZOOM 6).
# Build date: pick a recent daily build listed at https://maps.protomaps.com/builds/ (the file is
#          https://build.protomaps.com/<YYYYMMDD>.pmtiles); builds are not kept forever, so use a recent date.
#          `latest` takes the newest build of the last 10 days that answers a HEAD request (needs curl).
#          The script prints the build date it uses on stderr. Basemap and overview must come from the
#          same build: resolve `latest` once and pass that YYYYMMDD to both runs.
# Tools:   pmtiles CLI (go-pmtiles).
#
# BBOX: 5.85,45.8,15.05,55.1 is the smallest box covering Switzerland (lon 5.96-10.49, lat 45.82-47.81)
# and Germany (lon 5.87-15.04, lat 47.27-55.06); it includes slices of the neighbouring countries.
# Overview BBOX: 1.5,43,19.5,57.5 is MAX_BOUNDS of static/js/map.js, the box the viewport never leaves.
# Data: OpenStreetMap contributors, ODbL; Protomaps.
set -euo pipefail

command -v pmtiles >/dev/null 2>&1 || { echo "missing tool: pmtiles (go-pmtiles, see docs/RUNBOOK.md, Map datasets)" >&2; exit 1; }
[[ "${1:-}" =~ ^([0-9]{8}|latest)$ ]] || { echo "usage: $0 <YYYYMMDD|latest> [output]" >&2; exit 2; }
build="$1"
if [ "$build" = latest ]; then
  build=
  for days in 1 2 3 4 5 6 7 8 9 10; do
    d="$(date -u -d "-$days day" +%Y%m%d)"
    if curl -fsI -o /dev/null "https://build.protomaps.com/$d.pmtiles"; then build="$d"; break; fi
  done
  [ -n "$build" ] || { echo "no Protomaps build found in the last 10 days" >&2; exit 1; }
fi
echo "using build $build" >&2

if [ "${OVERVIEW:-}" = 1 ]; then
  bbox=1.5,43,19.5,57.5 maxzoom="${MAXZOOM:-6}" output="${2:-overview.pmtiles}"
else
  bbox=5.85,45.8,15.05,55.1 maxzoom="${MAXZOOM:-12}" output="${2:-basemap.pmtiles}"
fi
[[ "$maxzoom" =~ ^[0-9]+$ ]] && [ "$maxzoom" -le 16 ] || { echo "MAXZOOM must be an integer 0..16" >&2; exit 2; }

pmtiles extract "https://build.protomaps.com/$build.pmtiles" "$output" \
  --bbox="$bbox" --maxzoom="$maxzoom"
