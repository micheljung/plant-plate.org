/* The hero map (only with TILES_BASE_URL): a MapLibre map of the PMTiles basemap and the places
   layer, every pin coloured by its state from /map/counts.json (none, asked, listed). A pin opens the
   panel: name, street and city, the website host, the request count and the ask button, which hands
   the pick to suggest.js (event vg:pick on the landing form), so the existing flow posts it to
   /lookup. Builds every node with textContent; all visible text and every URL come from data-*
   attributes rendered by the server (the tile base too); the style and the glyphs come from /static.
   Never an HTML string, never an absolute URL in this file.
   Selection (only from 1200px up, checked when it is applied): suggest.js sends vg:focus (detail
   {ref, lon, lat}) on a pick and vg:clear when the name is edited, on "New search" and on a bfcache
   restore. A focus flies to the place beside the floating card, draws the picked pin larger and
   ringed on the layer vg-places-selected, dims every other pin (fill and stroke) and, when no such
   pin is rendered once the map is idle, shows a ring at the given point (source vg-pick-point). A
   focus that arrives before the pins exist waits in one slot. A clear removes all of it and moves
   back to the overview with zero padding in the same camera move. The ask button adds the pin's
   coordinates to vg:pick, and from 1200px up it closes the panel first. */
(function () {
  "use strict";

  /* The initial view (Switzerland and Germany), how far it pans and zooms; adjust with the dataset. */
  var BOUNDS = [[5.5, 45.6], [15.5, 55.1]];
  var MAX_BOUNDS = [[1.5, 43.0], [19.5, 57.5]];
  var MIN_ZOOM = 4;
  var MAX_ZOOM = 17;
  var LAYER = "vg-places";
  var REF = /^(node|way|relation)\/([1-9][0-9]{0,11})$/;
  var TYPE_LETTER = { node: "N", way: "W", relation: "R" };
  var MAX_URL = 500;
  var MAX_NAME = 100;
  var ENTER_RADIUS = 24;
  /* The selection: zoom on a pick, the gap beside the card, the opacity of the other pins. */
  var FOCUS_ZOOM = Math.min(16, MAX_ZOOM);
  var CARD_GAP = 24;
  var DIM = 0.45;
  var ZERO = { top: 0, right: 0, bottom: 0, left: 0 };
  var SELECTED = "vg-places-selected";
  var POINT = "vg-pick-point";
  var NO_REF = ["==", ["get", "osm_ref"], ""];
  var CODE = /^([NWR])([1-9][0-9]{0,11})$/;
  var LETTER_TYPE = {};
  for (var type in TYPE_LETTER) LETTER_TYPE[TYPE_LETTER[type]] = type;

  var root = document.getElementById("vg-map");
  if (!root) return;
  var box = root.querySelector("#vg-map-canvas");
  var panel = root.querySelector("#vg-map-panel");
  var status = root.querySelector("#vg-map-status");
  var form = document.querySelector("form[data-vg-suggest]");
  if (!box || !panel || !status) return;

  var text = function (key) { return root.getAttribute("data-vg-msg-" + key) || ""; };
  var reduced = !!(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  var WIDE = window.matchMedia ? window.matchMedia("(min-width: 1200px)") : null;
  var counts = {};
  var map = null;
  var maplibregl = null;
  var loaded = false;
  var pinsReady = false;
  var selectedRef = null;
  var pending = null;
  var overview = null;

  root.hidden = false;
  status.textContent = text("loading");

  function unavailable() {
    status.textContent = text("unavailable");
    root.classList.add("vg-map-off");
  }

  if (!window.pmtiles || !window.fetch || !window.Promise || !window.URL ||
    !window.CustomEvent || !panel.replaceChildren) {
    unavailable();
    return;
  }

  function getJson(url) {
    return fetch(url, {
      credentials: "same-origin",
      redirect: "error",
      headers: { "Accept": "application/json" }
    }).then(function (response) {
      if (!response.ok) throw new Error("status");
      return response.json();
    });
  }

  function own(object, key) {
    return Object.prototype.hasOwnProperty.call(object, key);
  }

  /* none, asked (at least one request) or listed (in the directory). */
  function stateOf(ref) {
    var entry = own(counts, ref) ? counts[ref] : null;
    if (!entry || typeof entry !== "object") return "none";
    if (entry.listed === true) return "listed";
    return typeof entry.n === "number" && entry.n > 0 ? "asked" : "none";
  }

  function countOf(ref) {
    var entry = own(counts, ref) ? counts[ref] : null;
    var n = entry && typeof entry.n === "number" && entry.n >= 0 ? Math.floor(entry.n) : 0;
    return n;
  }

  function countText(n) {
    if (n === 0) return text("count-0");
    if (n === 1) return text("count-1");
    return text("count-n").replace("{n}", String(n));
  }

  function token(name) {
    return getComputedStyle(root).getPropertyValue(name).trim() || "gray";
  }

  /* A match on osm_ref: listed refs, then asked refs, else the fallback (match needs a non-empty list). */
  function byState(listed, asked, none) {
    var lists = { listed: [], asked: [] };
    for (var ref in counts) {
      if (!own(counts, ref) || !REF.test(ref)) continue;
      var state = stateOf(ref);
      if (state !== "none") lists[state].push(ref);
    }
    var expression = ["match", ["get", "osm_ref"]];
    if (lists.listed.length) expression.push(lists.listed, listed);
    if (lists.asked.length) expression.push(lists.asked, asked);
    if (expression.length === 2) return none;
    expression.push(none);
    return expression;
  }

  function clean(value) {
    return typeof value === "string" ? value.replace(/[\u0000-\u001f\u007f]/g, " ").trim() : "";
  }

  /* Rule W: a trimmed http(s) URL of at most 500 characters, else nothing; only its host is shown. */
  function website(raw) {
    var value = clean(raw);
    if (value === "" || value.length > MAX_URL) return null;
    var url;
    try {
      url = new URL(value);
    } catch (e) {
      return null;
    }
    if ((url.protocol !== "https:" && url.protocol !== "http:") || !url.hostname) return null;
    return { href: url.href, host: url.hostname };
  }

  function node(tag, className, content) {
    var element = document.createElement(tag);
    if (className) element.className = className;
    if (content) element.textContent = content;
    return element;
  }

  function closePanel(refocus) {
    panel.hidden = true;
    panel.replaceChildren();
    if (refocus && map) map.getCanvas().focus();
  }

  /* Hands the pick to suggest.js, which posts it to /lookup like a picked suggestion; the pin's
     coordinates travel along, so suggest.js can send the focus back. */
  function ask(name, ref, point) {
    var match = REF.exec(ref);
    if (!form || !match) return;
    var detail = { name: name.slice(0, MAX_NAME), ref: TYPE_LETTER[match[1]] + match[2] };
    if (point) {
      detail.lon = point[0];
      detail.lat = point[1];
    }
    form.dispatchEvent(new CustomEvent("vg:pick", { detail: detail }));
  }

  function openPanel(feature) {
    var properties = feature.properties || {};
    var geometry = feature.geometry;
    var point = geometry && geometry.type === "Point" && geometry.coordinates &&
      typeof geometry.coordinates[0] === "number" && typeof geometry.coordinates[1] === "number"
      ? [geometry.coordinates[0], geometry.coordinates[1]] : null;
    var ref = clean(properties.osm_ref);
    var name = clean(properties.name);
    if (!REF.test(ref) || name === "") return;
    var state = stateOf(ref);
    panel.replaceChildren();

    var close = node("button", "btn-close vg-map-close");
    close.type = "button";
    close.setAttribute("aria-label", text("close"));
    close.addEventListener("click", function () { closePanel(true); });
    panel.appendChild(close);

    if (state === "listed") panel.appendChild(node("p", "vg-map-badge", text("listed")));
    var heading = node("h2", "vg-map-name", name);
    heading.id = "vg-map-panel-name";
    heading.setAttribute("tabindex", "-1");
    panel.appendChild(heading);

    var place = [clean(properties.street), clean(properties.city)].filter(Boolean).join(", ");
    if (place) panel.appendChild(node("p", "vg-map-place", place));

    var site = website(properties.website);
    if (site) {
      var line = node("p", "vg-map-site");
      line.appendChild(node("span", "vg-map-label", text("website")));
      var link = node("a", null, site.host);
      link.href = site.href;
      link.rel = "noopener noreferrer";
      line.appendChild(link);
      panel.appendChild(line);
    }

    panel.appendChild(node("p", "vg-map-count", countText(countOf(ref))));

    if (state === "listed") {
      var directory = node("a", "btn btn-outline-primary", text("directory"));
      directory.href = root.getAttribute("data-vg-catalogue") || "";
      panel.appendChild(directory);
    } else if (form) {
      var button = node("button", "btn btn-primary w-100", text("ask"));
      button.type = "button";
      button.addEventListener("click", function () {
        if (WIDE && WIDE.matches) closePanel(false);
        ask(name, ref, point);
      });
      panel.appendChild(button);
    }

    panel.hidden = false;
    heading.focus();
  }

  /* Enter on the focused map opens the pin nearest to its centre, within ENTER_RADIUS pixels. */
  function openCentre() {
    var canvas = map.getCanvas();
    var cx = canvas.clientWidth / 2;
    var cy = canvas.clientHeight / 2;
    var found = map.queryRenderedFeatures([[cx - ENTER_RADIUS, cy - ENTER_RADIUS], [cx + ENTER_RADIUS, cy + ENTER_RADIUS]], { layers: [LAYER] });
    var best = null;
    var bestDistance = Infinity;
    for (var i = 0; i < found.length; i++) {
      var geometry = found[i].geometry;
      if (!geometry || geometry.type !== "Point") continue;
      var point = map.project(geometry.coordinates);
      var distance = Math.pow(point.x - cx, 2) + Math.pow(point.y - cy, 2);
      if (distance < bestDistance) {
        best = found[i];
        bestDistance = distance;
      }
    }
    if (best) openPanel(best);
  }

  function emptyPoint() {
    return { type: "FeatureCollection", features: [] };
  }

  /* N, W or R plus the id, as suggest.js sends it, to the osm_ref form of the pins (node/123). */
  function refForm(code) {
    var match = typeof code === "string" ? CODE.exec(code) : null;
    if (!match) return null;
    var ref = LETTER_TYPE[match[1]] + "/" + match[2];
    return REF.test(ref) ? ref : null;
  }

  /* A vg:focus detail: a valid ref and a finite point inside MAX_BOUNDS, else null. */
  function focusOf(detail) {
    if (!detail || typeof detail !== "object") return null;
    var ref = refForm(detail.ref);
    var lon = detail.lon;
    var lat = detail.lat;
    if (!ref || typeof lon !== "number" || typeof lat !== "number" || !isFinite(lon) || !isFinite(lat)) return null;
    if (lon < MAX_BOUNDS[0][0] || lon > MAX_BOUNDS[1][0] || lat < MAX_BOUNDS[0][1] || lat > MAX_BOUNDS[1][1]) return null;
    return { ref: ref, lon: lon, lat: lat };
  }

  /* The initial view, refit to the current size while nothing is selected (padding is zero then). */
  function captureOverview() {
    if (selectedRef !== null) return;
    var camera = map.cameraForBounds(BOUNDS);
    if (camera && camera.center && typeof camera.zoom === "number") {
      overview = { center: camera.center, zoom: camera.zoom };
    }
  }

  /* Flies to the picked place beside the card and emphasizes its pin; below 1200px it does nothing. */
  function select(focus) {
    if (!WIDE || !WIDE.matches) return;
    var ref = focus.ref;
    var center = [focus.lon, focus.lat];
    closePanel(false);
    selectedRef = ref;
    map.setFilter(SELECTED, ["==", ["get", "osm_ref"], ref]);
    var dim = ["case", ["==", ["get", "osm_ref"], ref], 0, DIM];
    map.setPaintProperty(LAYER, "circle-opacity", dim);
    map.setPaintProperty(LAYER, "circle-stroke-opacity", dim);
    map.getSource(POINT).setData(emptyPoint());
    var card = document.querySelector(".vg-hero-card");
    var left = card ? card.offsetLeft + card.offsetWidth + CARD_GAP : CARD_GAP;
    left = Math.max(CARD_GAP, Math.min(left, Math.floor(map.getCanvas().clientWidth / 2)));
    var camera = {
      center: center,
      zoom: FOCUS_ZOOM,
      padding: { top: CARD_GAP, right: CARD_GAP, bottom: CARD_GAP, left: left }
    };
    if (reduced) {
      map.jumpTo(camera);
    } else {
      camera.essential = false;
      map.flyTo(camera);
    }
    map.once("idle", function () {
      if (selectedRef !== ref) return;
      if (map.queryRenderedFeatures({ layers: [SELECTED] }).length > 0) return;
      map.getSource(POINT).setData({
        type: "FeatureCollection",
        features: [{ type: "Feature", properties: {}, geometry: { type: "Point", coordinates: center } }]
      });
    });
  }

  /* Drops the emphasis and the ring, then returns to the overview with zero padding in one move. */
  function clearSelection() {
    if (selectedRef === null) return;
    selectedRef = null;
    map.setFilter(SELECTED, NO_REF);
    map.setPaintProperty(LAYER, "circle-opacity", 1);
    map.setPaintProperty(LAYER, "circle-stroke-opacity", 1);
    map.getSource(POINT).setData(emptyPoint());
    if (!overview) return;
    var camera = { center: overview.center, zoom: overview.zoom, padding: ZERO };
    if (reduced) map.jumpTo(camera);
    else map.easeTo(camera);
  }

  function addPins() {
    map.addLayer({
      id: LAYER,
      type: "circle",
      source: "places",
      "source-layer": "places",
      layout: { "circle-sort-key": byState(2, 1, 0) },
      paint: {
        "circle-color": byState(token("--vg-pin-listed"), token("--vg-pin-asked"), token("--vg-pin-none")),
        "circle-radius": ["interpolate", ["linear"], ["zoom"], 5, 2.5, 10, 5, 15, 8],
        "circle-stroke-color": token("--vg-pin-stroke"),
        "circle-stroke-width": ["interpolate", ["linear"], ["zoom"], 5, 0.5, 10, 1.5]
      }
    });
    /* The picked pin on top: larger, ringed, in the same state colours. */
    map.addLayer({
      id: SELECTED,
      type: "circle",
      source: "places",
      "source-layer": "places",
      filter: NO_REF,
      paint: {
        "circle-color": byState(token("--vg-pin-listed"), token("--vg-pin-asked"), token("--vg-pin-none")),
        "circle-radius": ["interpolate", ["linear"], ["zoom"], 5, 4.5, 10, 9, 15, 14.5],
        "circle-stroke-color": token("--vg-green-dark"),
        "circle-stroke-width": 3
      }
    });
    /* A ring at the picked point for a place without a rendered pin; inline data, never fetched. */
    map.addSource(POINT, { type: "geojson", data: emptyPoint() });
    map.addLayer({
      id: "vg-pick-ring",
      type: "circle",
      source: POINT,
      paint: {
        "circle-color": token("--vg-green-dark"),
        "circle-opacity": 0.2,
        "circle-radius": 12,
        "circle-stroke-color": token("--vg-green-dark"),
        "circle-stroke-width": 3
      }
    });
    map.on("click", LAYER, function (event) {
      var feature = event.features && event.features[0];
      if (feature) openPanel(feature);
    });
    map.on("mouseenter", LAYER, function () { box.classList.add("vg-map-hover"); });
    map.on("mouseleave", LAYER, function () { box.classList.remove("vg-map-hover"); });
    pinsReady = true;
    if (pending) {
      var focus = pending;
      pending = null;
      select(focus);
    }
  }

  function start(style, countsReady) {
    try {
      map = new maplibregl.Map({
        container: box,
        style: style,
        bounds: BOUNDS,
        maxBounds: MAX_BOUNDS,
        minZoom: MIN_ZOOM,
        maxZoom: MAX_ZOOM,
        attributionControl: false,
        cooperativeGestures: true,
        dragRotate: false,
        pitchWithRotate: false,
        touchPitch: false,
        fadeDuration: reduced ? 0 : 300,
        locale: {
          "Map.Title": text("title"),
          "NavigationControl.ZoomIn": text("zoom-in"),
          "NavigationControl.ZoomOut": text("zoom-out"),
          "CooperativeGesturesHandler.WindowsHelpText": text("gesture-windows"),
          "CooperativeGesturesHandler.MacHelpText": text("gesture-mac"),
          "CooperativeGesturesHandler.MobileHelpText": text("gesture-mobile")
        }
      });
    } catch (e) {
      unavailable();
      return;
    }
    map.keyboard.disableRotation();
    map.touchZoomRotate.disableRotation();
    map.addControl(new maplibregl.NavigationControl({ showCompass: false }), "top-right");

    var keys = node("p", "visually-hidden", text("keys"));
    keys.id = "vg-map-keys";
    root.appendChild(keys);
    var canvas = map.getCanvas();
    canvas.setAttribute("aria-describedby", "vg-map-keys");
    canvas.addEventListener("keydown", function (event) {
      if (event.key === "Enter" && loaded) {
        event.preventDefault();
        openCentre();
      }
    });

    map.on("error", function () {
      if (!loaded) unavailable();
    });
    map.on("load", function () {
      loaded = true;
      status.textContent = "";
      root.classList.remove("vg-map-off");
      overview = { center: map.getCenter(), zoom: map.getZoom() };
      map.on("resize", captureOverview);
      countsReady.then(addPins);
    });
  }

  if (form) {
    form.addEventListener("vg:focus", function (event) {
      var focus = focusOf(event.detail);
      if (!focus) return;
      if (!loaded || !pinsReady) {
        pending = focus;
        return;
      }
      select(focus);
    });
    form.addEventListener("vg:clear", function () {
      pending = null;
      if (pinsReady) clearSelection();
    });
  }

  panel.addEventListener("keydown", function (event) {
    if (event.key === "Escape") {
      event.preventDefault();
      closePanel(true);
    }
  });

  /* MapLibre 6 is an ES module (no CSP build any more): loaded by dynamic import from the same origin. */
  import(root.getAttribute("data-vg-lib")).then(function (lib) {
    maplibregl = lib;
    maplibregl.setWorkerUrl(root.getAttribute("data-vg-worker"));
    maplibregl.addProtocol("pmtiles", new pmtiles.Protocol().tile);
    return getJson(root.getAttribute("data-vg-style"));
  }).then(function (style) {
    var base = root.getAttribute("data-vg-tiles") || "";
    style.glyphs = String(style.glyphs).replace("PP_ORIGIN", location.origin);
    for (var key in style.sources) {
      if (own(style.sources, key) && typeof style.sources[key].url === "string") {
        style.sources[key].url = style.sources[key].url.replace("PP_TILES", base);
      }
    }
    start(style, countsReady);
  }).catch(unavailable);

  /* Fetched once; without it every pin shows "no requests". */
  var countsReady = getJson(root.getAttribute("data-vg-counts")).then(function (data) {
    if (data && typeof data === "object" && !Array.isArray(data)) counts = data;
  }).catch(function () {
    counts = {};
  });

  window.addEventListener("pageshow", function (event) {
    if (event.persisted) closePanel(false);
  });
})();
