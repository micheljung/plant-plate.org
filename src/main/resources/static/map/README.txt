The hero map's basemap style and glyphs (static/js/map.js loads them). Every file here is pinned by
SHA-384 in StaticAssetsTest; regenerate, review, then update the pins.

style.json
  Generated on 2027-01-01 with Node 22 from npm @protomaps/basemaps 5.7.2 (Protomaps basemap schema,
  flavor "light", labels lang "de"; style.en.json: lang "en"), minified, one line, by this script (gen-style.mjs, run in a
  scratch directory after `npm install @protomaps/basemaps@5.7.2`, `node gen-style.mjs de > style.json`):

    import { layers, namedFlavor } from "@protomaps/basemaps";
    const DROP = new Set(["roads_oneway", "roads_shields", "pois"]);
    const FONT = { "Noto Sans Italic": "Noto Sans Regular", "Noto Sans Devanagari Regular v1": "Noto Sans Regular" };
    const swap = (v) => Array.isArray(v) ? v.map(swap)
      : v && typeof v === "object" ? Object.fromEntries(Object.entries(v).map(([k, x]) => [k, swap(x)]))
      : typeof v === "string" && FONT[v] ? FONT[v] : v;
    const build = (source) => layers(source, namedFlavor("light"), { lang: process.argv[2] })
      .filter((l) => !DROP.has(l.id))
      .map((l) => {
        const layer = swap(l);
        if (layer.layout) for (const k of Object.keys(layer.layout)) if (k.startsWith("icon-")) delete layer.layout[k];
        return layer;
      });
    const OV_LABELS = new Set(["places_country", "places_locality"]);
    const overview = build("overview")
      .filter((l) => l.type === "fill" || l.type === "line" || OV_LABELS.has(l.id))
      .map((l) => ({ ...l, id: "ov_" + l.id }));
    const [background, ...detail] = build("protomaps");
    // The background takes the land colour: overzoomed overview polygons leave hairline gaps, which
    // must not show the grey default. Inside CH/DE the detail earth covers it, so nothing changes there.
    const earth = detail.find((l) => l.id === "earth");
    background.paint = { ...background.paint, "background-color": earth.paint["fill-color"] };
    const style = {
      version: 8,
      glyphs: "PP_ORIGIN/static/map/fonts/{fontstack}/{range}.pbf",
      sources: {
        overview: { type: "vector", url: "pmtiles://PP_TILES/overview.pmtiles" },
        protomaps: { type: "vector", url: "pmtiles://PP_TILES/basemap.pmtiles" },
        places: { type: "vector", url: "pmtiles://PP_TILES/places.pmtiles" },
      },
      layers: [background, ...overview, ...detail],
    };
    process.stdout.write(JSON.stringify(style) + "\n");

  style.en.json is the same script with lang "en" (`node gen-style.mjs en > style.en.json`, the
  language is a command-line argument; style.json is "de", pass it: without an argument the labels
  differ). The server serves the style of the UI language (data-vg-style), so each page shows place
  names in its own language. Running the script twice gives byte-identical files.

  Overview block: the same layers() call on source "overview" (overview.pmtiles, the low-zoom file
  over the whole MAX_BOUNDS of map.js, see scripts/build-basemap-pmtiles.sh, OVERVIEW=1), reduced to
  its fill and line layers plus the labels places_country and places_locality, ids prefixed "ov_" and
  placed right after background, below every detail layer. The detail earth and water fills cover
  every present detail tile, so inside CH and DE the overview is hidden (the picture is unchanged) and
  outside it fills what would otherwise be the grey background; MapLibre overzooms it beyond its
  maxzoom (6 by default). The background layer takes the colour of the detail earth fill (#e2dfda
  instead of the upstream #cccccc): an overview overzoomed from z6 leaves hairline gaps between its land
  and water polygons at high zoom, which then show land colour, not grey. The detail layers are exactly
  the ones of the previous two-source style.

  Changes against the upstream layers: no sprite, so the icon layers (one-way arrows, road shields,
  POIs) are dropped and the icon properties of the remaining layers removed; the italic and Devanagari
  fonts are mapped to Noto Sans Regular, so the style uses only Noto Sans Regular and Noto Sans Medium.
  The validator of npm @maplibre/maplibre-gl-style-spec (validateStyleMin) reports no error.

  Placeholders, replaced by map.js at runtime: PP_ORIGIN (this site's origin, location.origin) and
  PP_TILES (TILES_BASE_URL from the page's data-vg-tiles attribute; map.js replaces it in every
  source). The overview source reads <TILES_BASE_URL>/overview.pmtiles, the basemap source
  <TILES_BASE_URL>/basemap.pmtiles, the points source <TILES_BASE_URL>/places.pmtiles (source layer
  "places", properties osm_ref, name, street, city, website).

fonts/<fontstack>/<range>.pbf
  Glyph ranges 0-255 and 256-511 of Noto Sans Regular and Noto Sans Medium, copied unchanged from
  github.com/protomaps/basemaps-assets (commit 028c18f713baecad011301ff7a69acc39bcc2ae7, fonts/).
  MapLibre draws a character outside these ranges with the browser's own font (a console warning).
  fonts/OFL.txt is the licence from the same commit (SIL Open Font License 1.1, Noto fonts).
