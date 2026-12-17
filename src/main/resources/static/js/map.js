/* The hero map (only with TILES_BASE_URL): a MapLibre map of the PMTiles basemap and the places
   layer, every pin coloured by its state from /map/counts.json (none, asked, listed). A pin opens the
   panel: name, street and city, the website host, the request count and the ask button, which hands
   the pick to suggest.js (event vg:pick on the landing form), so the existing flow posts it to
   /lookup. Builds every node with textContent; all visible text and every URL come from data-*
   attributes rendered by the server (the tile base too); the style and the glyphs come from /static.
   Never an HTML string, never an absolute URL in this file. */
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

  var root = document.getElementById("vg-map");
  if (!root) return;
  var box = root.querySelector("#vg-map-canvas");
  var panel = root.querySelector("#vg-map-panel");
  var status = root.querySelector("#vg-map-status");
  var form = document.querySelector("form[data-vg-suggest]");
  if (!box || !panel || !status) return;

  var text = function (key) { return root.getAttribute("data-vg-msg-" + key) || ""; };
  var reduced = !!(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  var counts = {};
  var map = null;
  var maplibregl = null;
  var loaded = false;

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

  /* Hands the pick to suggest.js, which posts it to /lookup like a picked suggestion. */
  function ask(name, ref) {
    var match = REF.exec(ref);
    if (!form || !match) return;
    form.dispatchEvent(new CustomEvent("vg:pick", {
      detail: { name: name.slice(0, MAX_NAME), ref: TYPE_LETTER[match[1]] + match[2] }
    }));
  }

  function openPanel(properties) {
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
      button.addEventListener("click", function () { ask(name, ref); });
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
    if (best) openPanel(best.properties || {});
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
    map.on("click", LAYER, function (event) {
      var feature = event.features && event.features[0];
      if (feature) openPanel(feature.properties || {});
    });
    map.on("mouseenter", LAYER, function () { box.classList.add("vg-map-hover"); });
    map.on("mouseleave", LAYER, function () { box.classList.remove("vg-map-hover"); });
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
      countsReady.then(addPins);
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
