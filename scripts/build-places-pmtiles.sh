#!/usr/bin/env bash
# Builds places.pmtiles, the map's points layer (restaurants, cafes, fast food in CH and DE).
#
# Usage:   scripts/build-places-pmtiles.sh [workdir]        (default workdir: ./build/places)
# Env:     MAXZOOM      optional integer 0..16, default 12; tippecanoe -z maximum zoom.
#          KEEP_INPUTS  1 keeps downloaded extracts however old; otherwise a file older than 7 days is downloaded again.
#          PLACES_GEOJSON_CMD  optional command that reads osmium geojsonseq on stdin and writes the allowlisted
#          point features on stdout (a shell string, run with bash -c); default `./gradlew -q placesGeoJson` in the
#          repository, so a host without a checkout can run the same class from the app image.
#          --drop-densest-as-needed thins the densest tiles at EVERY zoom, also at MAXZOOM, when a tile would exceed
#          tippecanoe's size or feature limit, so a dense city can lose pins even at the maximum zoom. Nothing
#          selects "no dropping at the maximum zoom only"; check the pin counts of dense cities in the result.
# Output:  <workdir>/places.pmtiles  (layer "places"; properties osm_ref, name, street, city, website)
# Inputs:  switzerland-latest.osm.pbf and germany-latest.osm.pbf in <workdir>; downloaded with curl
#          when absent from https://download.geofabrik.de/europe/switzerland-latest.osm.pbf and
#          https://download.geofabrik.de/europe/germany-latest.osm.pbf
# Tools:   curl, osmium (osmium-tool >= 1.16), tippecanoe >= 2.17 (PMTiles output), a JDK for ./gradlew.
#
# E-mail safety: tools/PlacesGeoJson.kt copies only an allowlist of tags (osm_ref, name, street, city,
# website) and never email, contact:email, phone or any other tag; tippecanoe's -y options repeat that
# allowlist as a second line of defence. Data: OpenStreetMap contributors, ODbL.
set -euo pipefail

for tool in curl osmium tippecanoe; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing tool: $tool (see docs/RUNBOOK.md, Map datasets)" >&2; exit 1; }
done

root="$(cd "$(dirname "$0")/.." && pwd)"
work="${1:-$root/build/places}"
mkdir -p "$work"
cd "$work"

maxzoom="${MAXZOOM:-12}"
[[ "$maxzoom" =~ ^[0-9]+$ ]] && [ "$maxzoom" -le 16 ] || { echo "MAXZOOM must be an integer 0..16" >&2; exit 2; }

base=https://download.geofabrik.de/europe
for country in switzerland germany; do
  file="$country-latest.osm.pbf"
  if [ ! -f "$file" ] || { [ "${KEEP_INPUTS:-}" != 1 ] && [ -n "$(find "$file" -mtime +7)" ]; }; then
    curl -fL --retry 3 -o "$file.part" "$base/$file"
    mv "$file.part" "$file"
  fi
  osmium tags-filter --overwrite -o "$country-places.osm.pbf" "$country-latest.osm.pbf" nwr/amenity=restaurant,cafe,fast_food
done

osmium merge --overwrite -o places.osm.pbf switzerland-places.osm.pbf germany-places.osm.pbf
osmium export --overwrite --add-unique-id=type_id -f geojsonseq -o places.geojsonseq places.osm.pbf

if [ -n "${PLACES_GEOJSON_CMD:-}" ]; then
  bash -c "$PLACES_GEOJSON_CMD" < places.geojsonseq > places.geojsonl
else
  (cd "$root" && ./gradlew -q placesGeoJson) < places.geojsonseq > places.geojsonl
fi

tippecanoe -o places.pmtiles -l places -z "$maxzoom" --drop-densest-as-needed \
  -y osm_ref -y name -y street -y city -y website --force places.geojsonl

ls -l places.pmtiles
