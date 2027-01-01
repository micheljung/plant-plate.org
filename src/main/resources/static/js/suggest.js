/* Name suggestions for the landing form: the only way to search (without a pick the server answers
   "please pick a suggestion"). Asks our own server (POST, form field q), never a third party.
   Builds the list with textContent only. All visible text comes from data-* attributes rendered by
   the server. A failed suggestion request announces that suggestions are unavailable; a submit
   without a pick announces that a suggestion must be picked.
   A pick is posted at once (X-VG-Fragment: 1) and shown in place in #vg-pick-stage: a progress
   bar, then the server's fragment, adopted through DOMParser only when the same-origin response
   carries X-VG-Fragment: 1 and is text/html. Without the stage (an older page) a pick only fills
   the form. The hero map (map.js) hands a pin's pick over as the
   event vg:pick on the form (detail {name, ref}, optionally lon and lat).
   Back to the map, also on the form: vg:focus (detail {ref, lon, lat}) on a pick with valid
   coordinates, after the busy check; vg:clear on every edit of the name, on "Back" and on a
   bfcache restore. A failed pick sends nothing, so the map keeps its zoom.
   A pick first shows the place's details (data-vg-details, no address lookup); its button
   [data-vg-lookup] runs the contact-address lookup. A pick is kept in the URL hash
   (#node/123, #way/123, #relation/123), restored on load, hashchange and popstate; an empty or
   invalid hash means the idle search.
   The address lookup behind [data-vg-lookup] is a further step with its own history entry (same
   hash): "Back", the button or the browser's, returns from it to the details, kept from the first
   load, and only from the details to the search.
   Below 1200px, while the map runs (#vg-map shown, not .vg-map-off, its canvas built), a pick, from a
   pin or from the suggestions, opens the stage as a bottom sheet (.vg-sheet) inside the map frame
   (openSheet), so the card above the map keeps its height and the map does not move; a suggestion
   pick also drops the name's focus (the on-screen keyboard closes) and scrolls the frame into view.
   Otherwise a pick opens in the card. The map counts as running once its canvas exists, before it
   has loaded: a map that fails after that leaves an open sheet in place until "Back" or an edit.
   "Back", an edit of the name, an empty hash and a bfcache restore put the stage back after the
   form, as does crossing 1200px.
   The request basket (#vg-basket): "Add to list" on the request step keeps {ref, name, lookup,
   hint, added} per place in localStorage under vg-basket, never an address. Its one form posts
   every lookup id to /request. Positions reported dead (data-vg-expired) are looked up again, those
   places only, and the list is sent once more. The accepted view (data-vg-sent) empties the list.
   Without storage the basket stays hidden. */
(function () {
  "use strict";

  var MIN_CHARS = 3;
  var DEBOUNCE_MS = 250;
  var REF = /^[NWR][1-9][0-9]{0,11}$/;
  var HASH = /^#(node|way|relation)\/([1-9][0-9]{0,11})$/;
  var TYPES = { N: "node", W: "way", R: "relation" };

  var form = document.querySelector("form[data-vg-suggest]");
  if (!form) return;
  var name = form.querySelector("#name");
  var osm = form.querySelector("input[name='osm']");
  var list = form.querySelector("#vg-suggest-list");
  var status = form.querySelector("#vg-suggest-status");
  if (!name || !osm || !list || !status) return;

  var endpoint = form.getAttribute("data-vg-suggest");
  var text = function (key) { return form.getAttribute("data-vg-msg-" + key) || ""; };

  /* A pick never survives a page load, whatever the browser restored. */
  osm.value = "";

  var items = [];
  var active = -1;
  var timer = 0;
  var controller = null;

  /* The in-place pick flow; off when the page has no complete stage. */
  var RAMP_MS = 1200;
  var MIN_WAIT_MS = 1000;
  var stage = document.getElementById("vg-pick-stage");
  var progressBox = stage && stage.querySelector("#vg-pick-progress");
  var bar = stage && stage.querySelector("progress");
  var pickStatus = stage && stage.querySelector("#vg-pick-status");
  var barLabel = stage && stage.querySelector("#vg-pick-progress label");
  var lookupLabel = barLabel ? barLabel.textContent : "";
  var detailsLabel = stage ? stage.getAttribute("data-vg-label-details") || lookupLabel : "";
  var result = stage && stage.querySelector("#vg-pick-result");
  var back = stage && stage.querySelector("[data-vg-retry]");
  var searchLabel = back ? back.lastChild.textContent : "";
  var placeLabel = back ? back.getAttribute("data-vg-label-place") || searchLabel : "";
  var detailsHtml = "";
  var requestStep = false;
  var timeoutMs = stage ? parseInt(stage.getAttribute("data-vg-pick-timeout-ms"), 10) : 0;
  var inPlace = !!(progressBox && bar && barLabel && pickStatus && result && timeoutMs > 0 &&
    window.DOMParser && window.URLSearchParams && window.FormData && window.Promise && result.replaceChildren);
  var hero = document.getElementById("vg-hero");
  var mapFrame = document.querySelector("#vg-map .vg-map-frame");
  var home = stage ? stage.parentNode : null;
  var homeNext = stage ? stage.nextSibling : null;
  var WIDE = window.matchMedia ? window.matchMedia("(min-width: 1200px)") : null;
  var sheet = false;
  var detailsUrl = form.getAttribute("data-vg-details");
  var current = "";
  var busy = null;
  var pickController = null;
  var pickTimer = 0;
  var frame = 0;

  function announce(message) {
    status.textContent = message;
  }

  function setActive(index) {
    var rows = list.children;
    for (var i = 0; i < rows.length; i++) {
      var on = i === index;
      rows[i].classList.toggle("vg-suggest-active", on);
      rows[i].setAttribute("aria-selected", on ? "true" : "false");
    }
    active = index;
    if (index >= 0 && rows[index]) {
      name.setAttribute("aria-activedescendant", rows[index].id);
      rows[index].scrollIntoView({ block: "nearest" });
    } else {
      name.removeAttribute("aria-activedescendant");
    }
  }

  function close() {
    list.hidden = true;
    list.textContent = "";
    items = [];
    active = -1;
    name.setAttribute("aria-expanded", "false");
    name.removeAttribute("aria-activedescendant");
  }

  function cancelPending() {
    if (timer) {
      clearTimeout(timer);
      timer = 0;
    }
    if (controller) {
      controller.abort();
      controller = null;
    }
  }

  function countryName(code) {
    return form.getAttribute("data-vg-country-" + code.toLowerCase()) || code;
  }

  /* A row's lon and lat when both are finite numbers inside the map's bounds, else null; a row
     without them is still a valid pick, it only does not move the map. */
  function coords(item) {
    if (!item || typeof item.lon !== "number" || typeof item.lat !== "number") return null;
    if (!isFinite(item.lon) || !isFinite(item.lat)) return null;
    if (item.lon < 1.5 || item.lon > 19.5 || item.lat < 43 || item.lat > 57.5) return null;
    return { lon: item.lon, lat: item.lat };
  }

  /* Asks the hero map (map.js) to fly to the picked place; nothing without coordinates. */
  function focusMap(ref, point) {
    if (!point || !window.CustomEvent) return;
    form.dispatchEvent(new CustomEvent("vg:focus", { detail: { ref: ref, lon: point.lon, lat: point.lat } }));
  }

  /* Asks the hero map to drop its selection and return to the overview. */
  function clearMap() {
    if (!window.CustomEvent) return;
    form.dispatchEvent(new CustomEvent("vg:clear"));
  }

  function hashOf(ref) {
    return "#" + TYPES[ref.charAt(0)] + "/" + ref.substring(1);
  }

  function refOf(hash) {
    var match = HASH.exec(hash);
    return match ? match[1].charAt(0).toUpperCase() + match[2] : "";
  }

  function clearHash() {
    if (window.location.hash !== "" && window.history && history.replaceState) {
      history.replaceState(null, "", window.location.pathname + window.location.search);
    }
  }

  /* Marks the pick as the current one: hero state and, unless it came from the hash, a history entry. */
  function markPicked(ref, fromHash) {
    current = ref;
    if (hero && !sheet) hero.classList.add("vg-picked");
    if (!fromHash && window.history && history.pushState && window.location.hash !== hashOf(ref)) {
      history.pushState(null, "", window.location.pathname + window.location.search + hashOf(ref));
    }
  }

  function pick(index) {
    cancelPending();
    if (busy) return;
    var item = items[index];
    if (!item) return;
    name.value = item.name;
    osm.value = item.ref;
    close();
    if (sheetMode()) {
      name.blur();
      openSheet(item.ref, coords(item));
      /* On the next frame, once the keyboard has started to close; "nearest" keeps a taller frame's
         bottom, the sheet, in view. */
      window.requestAnimationFrame(function () {
        mapFrame.scrollIntoView({ block: "nearest", behavior: reducedMotion() ? "auto" : "smooth" });
      });
      return;
    }
    focusMap(item.ref, coords(item));
    if (!inPlace) {
      announce(text("picked"));
      return;
    }
    markPicked(item.ref, false);
    runDetails();
  }

  function delay(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  /* Ends the request in flight, if any: timer, fetch, progress loop and guard. */
  function stopPick() {
    if (pickTimer) {
      clearTimeout(pickTimer);
      pickTimer = 0;
    }
    if (pickController) {
      pickController.abort();
      pickController = null;
    }
    if (frame) {
      cancelAnimationFrame(frame);
      frame = 0;
    }
    busy = null;
  }

  /* Raises the bar toward 90 over RAMP_MS; with reduced motion it jumps there. */
  function animate() {
    bar.value = 0;
    if (window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      bar.value = 90;
      return;
    }
    var start = 0;
    function step(now) {
      if (!start) start = now;
      var share = Math.min((now - start) / RAMP_MS, 1);
      bar.value = 90 * share;
      frame = share < 1 ? requestAnimationFrame(step) : 0;
    }
    frame = requestAnimationFrame(step);
  }

  /* POSTs body to target and resolves with a fragment's HTML; any other answer rejects. The status
     does not matter: a 400, 403, 429 or 503 fragment is content too. */
  function send(target, body) {
    pickController = new AbortController();
    var mine = pickController;
    pickTimer = setTimeout(function () { mine.abort(); }, timeoutMs);
    return post(target, body, mine.signal);
  }

  function post(target, body, signal) {
    return fetch(target, {
      method: "POST",
      body: body,
      credentials: "same-origin",
      redirect: "error",
      headers: { "X-VG-Fragment": "1" },
      signal: signal
    }).then(function (response) {
      var type = (response.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
      if (type !== "text/html" || response.headers.get("X-VG-Fragment") !== "1") throw new Error("shape");
      return response.text();
    });
  }

  /* Whether the view is the step after the details; the back button says where it leads. */
  function setStep(on) {
    requestStep = on;
    if (back) back.lastChild.textContent = on ? placeLabel : searchLabel;
  }

  /* One step back, from the request step to the details as first loaded, without asking again. */
  function showDetails() {
    stopPick();
    setStep(false);
    swap(detailsHtml, true);
  }

  /* Hides the stage and empties it; the form is shown again as it was. */
  function resetStage() {
    stopPick();
    result.replaceChildren();
    result.hidden = true;
    bar.value = 0;
    progressBox.hidden = false;
    pickStatus.textContent = "";
    stage.hidden = true;
    form.hidden = false;
    current = "";
    detailsHtml = "";
    setStep(false);
    if (hero) hero.classList.remove("vg-picked");
    dock(false);
    clearHash();
  }

  function reducedMotion() {
    return !!(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  }

  /* The hero map is shown and has built its canvas (it may still be loading). */
  function mapRunning() {
    var root = document.getElementById("vg-map");
    return !!(root && !root.hidden && !root.classList.contains("vg-map-off") && mapFrame &&
      mapFrame.querySelector("canvas"));
  }

  /* Below 1200px with the map running a pick opens as a sheet over the map, else in the card. */
  function sheetMode() {
    return inPlace && !!mapFrame && !(WIDE && WIDE.matches) && mapRunning();
  }

  /* Opens a pick as the sheet; both pick paths (pin and suggestion) end here. */
  function openSheet(ref, point) {
    /* A pick shown in the card first: the card returns to the search once, then the sheet takes over. */
    if (!sheet && hero) hero.classList.remove("vg-picked");
    dock(true);
    markPicked(ref, false);
    runDetails();
    /* After the stage is open, so the map can leave room for the sheet. */
    focusMap(ref, point);
  }

  /* Moves the stage into the map frame as a bottom sheet (on) or back after the form (off). */
  function dock(on) {
    if (on === sheet || !home) return;
    sheet = on;
    stage.classList.toggle("vg-sheet", on);
    if (on) mapFrame.appendChild(stage);
    else home.insertBefore(stage, homeNext);
  }

  /* Focus without scrolling the page while the sheet is shown; the card keeps the old behaviour. */
  function focusQuietly(element) {
    if (sheet) element.focus({ preventScroll: true });
    else element.focus();
  }

  /* Back to the search: the form is shown and takes the focus, the pick is dropped; the name stays
     unless the visitor went back on purpose (clearName). */
  function restore(clearName) {
    var wasSheet = sheet;
    resetStage();
    osm.value = "";
    if (clearName) {
      name.value = "";
      close();
      announce("");
    }
    /* From the sheet the focus goes back to the map (no on-screen keyboard), else to the name. */
    var canvas = wasSheet ? mapFrame.querySelector("canvas") : null;
    if (canvas) canvas.focus({ preventScroll: true });
    else name.focus();
  }

  function failPick() {
    restore();
    announce(text("error"));
  }

  function swap(html, centre) {
    var doc = new DOMParser().parseFromString(html, "text/html");
    var nodes = Array.prototype.slice.call(doc.body.childNodes);
    result.replaceChildren.apply(result, nodes);
    progressBox.hidden = true;
    result.hidden = false;
    var heading = result.querySelector("h1, h2, h3");
    if (heading) {
      heading.setAttribute("tabindex", "-1");
      focusQuietly(heading);
      pickStatus.textContent = heading.textContent;
    }
    if (centre && current) {
      var details = result.querySelector(".vg-details");
      var point = details ? coords({
        lon: parseFloat(details.getAttribute("data-vg-lon")),
        lat: parseFloat(details.getAttribute("data-vg-lat"))
      }) : null;
      focusMap(current, point);
    }
    offerAdd();
    if (sheet && centre) reveal();
  }

  /* Scrolls the sheet fully into view once its content is in, only when part of it is off screen. */
  function reveal() {
    var box = stage.getBoundingClientRect();
    if (box.top >= 0 && box.bottom <= window.innerHeight) return;
    stage.scrollIntoView({ block: "nearest", behavior: reducedMotion() ? "auto" : "smooth" });
  }

  /* Only the request still waited for may swap: a late answer never replaces a newer view. */
  function finished(token) {
    if (busy !== token) return false;
    pickController = null;
    stopPick();
    return true;
  }

  function runPick() {
    run(form.getAttribute("action"), false);
  }

  function runDetails() {
    detailsHtml = "";
    setStep(false);
    run(detailsUrl || form.getAttribute("action"), !!detailsUrl);
  }

  function run(target, centre) {
    var token = {};
    var body = new URLSearchParams(new FormData(form));
    busy = token;
    form.hidden = !sheet;
    result.replaceChildren();
    result.hidden = true;
    progressBox.hidden = false;
    stage.hidden = false;
    focusQuietly(stage);
    /* The details step only reads our own data: it is named for what it does and never held back,
       while the address lookup keeps its label and a minimum wait so the bar does not flash. */
    barLabel.textContent = centre ? detailsLabel : lookupLabel;
    pickStatus.textContent = barLabel.textContent;
    animate();
    Promise.all([send(target, body), centre ? 0 : delay(MIN_WAIT_MS)]).then(function (done) {
      if (!finished(token)) return;
      bar.value = 100;
      if (centre) detailsHtml = done[0];
      swap(done[0], centre);
    }).catch(function () {
      if (!finished(token)) return;
      failPick();
    });
  }

  /* The result's own form (a language button): no progress bar, no minimum wait, the buttons off
     while busy. The pressed button's name and value travel along, as in a plain form post. */
  function runSubmit(target, submitter) {
    var token = {};
    var body = new URLSearchParams(new FormData(target));
    if (submitter && submitter.name) body.append(submitter.name, submitter.value);
    busy = token;
    var buttons = target.querySelectorAll("button");
    for (var i = 0; i < buttons.length; i++) buttons[i].disabled = true;
    var ref = current;
    send(target.getAttribute("action"), body).then(function (html) {
      if (!finished(token)) return;
      swap(html);
      /* Asked directly: the place needs no second request from the list. */
      if (basketOn && result.querySelector("[data-vg-sent]")) removeItems([ref]);
    }).catch(function () {
      if (!finished(token)) return;
      failPick();
    });
  }

  /* The request basket. */
  var BASKET_KEY = "vg-basket";
  var LOOKUP_ID = /^[A-Za-z0-9_-]{1,64}$/;
  var box = document.getElementById("vg-basket");
  var card = box && box.querySelector("[data-vg-basket-card]");
  var sent = box && box.querySelector("[data-vg-basket-result]");
  var rows = card && card.querySelector("ul");
  var sender = card && card.querySelector("form");
  var note = card && card.querySelector("[data-vg-basket-status]");
  var sendBlock = card && card.querySelector("[data-vg-basket-send]");
  var languageBlock = card && card.querySelector("[data-vg-basket-languages]");
  var max = box ? parseInt(box.getAttribute("data-vg-max"), 10) : 0;
  var sending = false;
  var basketOn = !!(inPlace && box && card && sent && rows && sender && note && sendBlock && languageBlock &&
    max > 0 && window.SubmitEvent && "submitter" in window.SubmitEvent.prototype && storageWorks());

  function label(key) {
    return box.getAttribute("data-vg-msg-" + key) || "";
  }

  function storageWorks() {
    try {
      window.localStorage.setItem(BASKET_KEY + "-test", "1");
      window.localStorage.removeItem(BASKET_KEY + "-test");
      return true;
    } catch (error) {
      return false;
    }
  }

  function validEntry(entry) {
    return entry && typeof entry.ref === "string" && REF.test(entry.ref) &&
      typeof entry.name === "string" && entry.name !== "" &&
      typeof entry.lookup === "string" && LOOKUP_ID.test(entry.lookup) &&
      (entry.hint === "" || entry.hint === "de" || entry.hint === "en");
  }

  function readItems() {
    try {
      var stored = JSON.parse(window.localStorage.getItem(BASKET_KEY) || "[]");
      return Array.isArray(stored) ? stored.filter(validEntry).slice(0, max) : [];
    } catch (error) {
      return [];
    }
  }

  function writeItems(entries) {
    try {
      if (entries.length) window.localStorage.setItem(BASKET_KEY, JSON.stringify(entries));
      else window.localStorage.removeItem(BASKET_KEY);
    } catch (error) {
      note.textContent = label("failed");
    }
    showItems();
  }

  function position(entries, ref) {
    for (var i = 0; i < entries.length; i++) {
      if (entries[i].ref === ref) return i;
    }
    return -1;
  }

  function removeItems(refs) {
    writeItems(readItems().filter(function (entry) { return refs.indexOf(entry.ref) < 0; }));
  }

  function lockBasket(on) {
    sending = on;
    var buttons = card.querySelectorAll("button");
    for (var i = 0; i < buttons.length; i++) buttons[i].disabled = on;
    var add = result.querySelector("[data-vg-add-button]");
    if (add) add.disabled = on;
  }

  function needsLanguage(entries) {
    return entries.some(function (entry) { return entry.hint === ""; });
  }

  function showItems() {
    var entries = readItems();
    rows.textContent = "";
    entries.forEach(function (entry) {
      var row = document.createElement("li");
      var title = document.createElement("span");
      title.textContent = entry.name;
      row.appendChild(title);
      var remove = document.createElement("button");
      remove.type = "button";
      remove.className = "btn btn-link";
      remove.textContent = label("remove");
      remove.setAttribute("aria-label", label("remove") + ": " + entry.name);
      remove.disabled = sending;
      remove.addEventListener("click", function () {
        note.textContent = "";
        removeItems([entry.ref]);
        if (!card.hidden) card.querySelector("h2").focus();
      });
      row.appendChild(remove);
      rows.appendChild(row);
    });
    var ask = needsLanguage(entries);
    sendBlock.hidden = ask;
    languageBlock.hidden = !ask;
    card.hidden = entries.length === 0;
    box.hidden = entries.length === 0 && sent.hidden;
  }

  /* Reveals "Add to list" on a request step; a place already listed gets the fresh lookup id. */
  function offerAdd() {
    if (!basketOn) return;
    var add = result.querySelector("[data-vg-add]");
    if (!add) return;
    add.hidden = false;
    add.querySelector("[data-vg-add-button]").disabled = sending;
    if (position(readItems(), add.getAttribute("data-vg-ref")) >= 0) addPlace(add);
  }

  function addPlace(add) {
    if (sending) return;
    var title = result.querySelector("h1");
    var entry = {
      ref: add.getAttribute("data-vg-ref"),
      name: title ? title.textContent : "",
      lookup: add.getAttribute("data-vg-lookup-id"),
      hint: add.getAttribute("data-vg-language") || "",
      added: Date.now()
    };
    if (!validEntry(entry)) return;
    var entries = readItems();
    var at = position(entries, entry.ref);
    var message = add.querySelector("[data-vg-add-status]");
    if (at < 0 && entries.length >= max) {
      message.textContent = label("full");
      add.querySelector("[data-vg-add-next]").hidden = false;
      return;
    }
    if (at < 0) entries.push(entry);
    else entries[at] = entry;
    note.textContent = "";
    sent.hidden = true;
    sent.replaceChildren();
    writeItems(entries);
    message.textContent = label("added").replace("{n}", String(entries.length));
    add.querySelector("[data-vg-add-button]").hidden = true;
    add.querySelector("[data-vg-add-next]").hidden = false;
  }

  function showList() {
    var target = card.hidden ? sent : card.querySelector("h2");
    box.scrollIntoView({ block: "start" });
    target.focus({ preventScroll: true });
  }

  /* One basket request with its own timeout, apart from the stage's. */
  function basketPost(target, body) {
    var aborter = new AbortController();
    var limit = setTimeout(function () { aborter.abort(); }, timeoutMs);
    return post(target, body, aborter.signal).then(function (html) {
      clearTimeout(limit);
      return new DOMParser().parseFromString(html, "text/html");
    }, function (error) {
      clearTimeout(limit);
      throw error;
    });
  }

  /* Looks the dead places up again, one after the other. Rejects with the name of the first one
     that gives no request step; it stays on the list for the visitor to remove or retry. */
  function refresh(entries) {
    return entries.reduce(function (chain, entry) {
      return chain.then(function () {
        var body = new URLSearchParams();
        body.set("osm", entry.ref);
        return basketPost(form.getAttribute("action"), body).then(function (doc) {
          var add = doc.querySelector("[data-vg-add]");
          var stored = readItems();
          var at = position(stored, entry.ref);
          if (!add || add.getAttribute("data-vg-ref") !== entry.ref) throw { stale: entry.name };
          if (at < 0) return;
          stored[at].lookup = add.getAttribute("data-vg-lookup-id");
          stored[at].hint = add.getAttribute("data-vg-language") || "";
          writeItems(stored);
        });
      });
    }, Promise.resolve());
  }

  function accept(doc, refs) {
    var nodes = Array.prototype.slice.call(doc.body.childNodes);
    sent.replaceChildren.apply(sent, nodes);
    sent.hidden = false;
    sender.reset();
    note.textContent = "";
    removeItems(refs);
    var heading = sent.querySelector("h1, h2, h3");
    if (heading && card.hidden) {
      heading.setAttribute("tabindex", "-1");
      heading.focus();
    }
  }

  function refusal(doc) {
    var message = doc.querySelector("#vg-request-error") || doc.querySelector("h1 + p");
    return message ? message.textContent : label("failed");
  }

  function sendBasket(fields, language, retry) {
    var entries = readItems();
    if (!entries.length) return Promise.resolve();
    if (needsLanguage(entries) && !language) {
      note.textContent = label("language");
      return Promise.resolve();
    }
    var body = new URLSearchParams(fields);
    entries.forEach(function (entry) { body.append("lookup", entry.lookup); });
    /* One place takes the single-request path, which always wants a language. */
    if (language) body.set("language", language);
    else if (entries.length === 1) body.set("language", entries[0].hint);
    return basketPost(sender.getAttribute("action"), body).then(function (doc) {
      if (doc.querySelector("[data-vg-sent]")) {
        accept(doc, entries.map(function (entry) { return entry.ref; }));
        return null;
      }
      var expired = doc.querySelector("[data-vg-expired]");
      if (expired && retry) {
        var dead = expired.getAttribute("data-vg-expired").split(",").map(function (index) {
          return entries[parseInt(index, 10)];
        }).filter(Boolean);
        return refresh(dead).then(function () { return sendBasket(fields, language, false); });
      }
      note.textContent = refusal(doc);
      return null;
    });
  }

  if (basketOn) {
    var address = card.querySelector("#vg-basket-email");
    address.type = "email";
    address.name = "email";
    Array.prototype.forEach.call(languageBlock.querySelectorAll("button"), function (button) {
      button.name = "language";
    });
    sender.addEventListener("submit", function (event) {
      event.preventDefault();
      if (sending) return;
      var pressed = event.submitter;
      var language = pressed && pressed.name === "language" ? pressed.value : "";
      var fields = new URLSearchParams(new FormData(sender));
      lockBasket(true);
      note.textContent = label("sending");
      sendBasket(fields, language, true).catch(function (error) {
        note.textContent = error && error.stale ? label("stale").replace("{name}", error.stale) : label("failed");
      }).then(function () {
        lockBasket(false);
        if (note.textContent === label("sending")) note.textContent = "";
      });
    });

    card.querySelector("[data-vg-basket-empty]").addEventListener("click", function () {
      note.textContent = "";
      writeItems([]);
      name.focus();
    });

    stage.addEventListener("click", function (event) {
      var target = event.target && event.target.closest ? event.target : null;
      var add = target ? target.closest("[data-vg-add]") : null;
      if (!add) return;
      if (target.closest("[data-vg-add-button]")) {
        addPlace(add);
        var next = add.querySelector("[data-vg-add-next]");
        if (!next.hidden) focusQuietly(next.querySelector("[data-vg-more]"));
      } else if (target.closest("[data-vg-more]") && !busy) {
        clearMap();
        restore(true);
      } else if (target.closest("[data-vg-show]")) {
        showList();
      }
    });

    /* Another tab changed the list. */
    window.addEventListener("storage", function (event) {
      if (event.key === BASKET_KEY) showItems();
    });
    showItems();
  }

  function render(found) {
    list.textContent = "";
    items = found;
    for (var i = 0; i < found.length; i++) {
      var item = found[i];
      var row = document.createElement("li");
      row.id = "vg-suggest-opt-" + i;
      row.className = "vg-suggest-item";
      row.setAttribute("role", "option");
      row.setAttribute("aria-selected", "false");
      var title = document.createElement("span");
      title.className = "vg-suggest-name";
      title.textContent = item.name;
      row.appendChild(title);
      var details = [item.street, item.city, countryName(item.country)].filter(Boolean).join(", ");
      var meta = document.createElement("span");
      meta.className = "vg-suggest-meta";
      meta.textContent = details;
      row.appendChild(meta);
      row.addEventListener("mousedown", function (event) {
        /* Keep the focus in the name field, so blur does not close the list first. */
        event.preventDefault();
      });
      row.addEventListener("click", pick.bind(null, i));
      list.appendChild(row);
    }
    active = -1;
    list.hidden = false;
    name.setAttribute("aria-expanded", "true");
    name.removeAttribute("aria-activedescendant");
    announce(text("results").replace("{n}", String(found.length)));
  }

  /* No suggestions: a visible, non-selectable line in the list, also announced. */
  function showNone() {
    close();
    var row = document.createElement("li");
    row.className = "vg-suggest-none";
    row.setAttribute("role", "presentation");
    row.textContent = text("none");
    list.appendChild(row);
    list.hidden = false;
    announce(text("none"));
  }

  function valid(item) {
    return item && typeof item.ref === "string" && REF.test(item.ref) &&
      typeof item.name === "string" && item.name !== "" &&
      (item.country === "CH" || item.country === "DE") &&
      (item.street == null || typeof item.street === "string") &&
      (item.city == null || typeof item.city === "string");
  }

  function fail() {
    close();
    announce(text("unavailable"));
  }

  function request(query) {
    controller = new AbortController();
    var mine = controller;
    var body = new URLSearchParams();
    body.set("q", query);
    fetch(endpoint, {
      method: "POST",
      body: body,
      credentials: "same-origin",
      headers: { "Accept": "application/json" },
      signal: mine.signal
    }).then(function (response) {
      if (!response.ok) throw new Error("status");
      return response.json();
    }).then(function (data) {
      if (mine !== controller) return;
      controller = null;
      if (!data || data.fallback || !Array.isArray(data.items)) {
        fail();
        return;
      }
      var found = data.items.filter(valid);
      if (found.length === 0) {
        showNone();
        return;
      }
      render(found);
    }).catch(function () {
      if (mine !== controller) return;
      controller = null;
      fail();
    });
  }

  name.addEventListener("input", function () {
    /* Any edit drops an earlier pick: a stale ref must never travel with a different name. */
    osm.value = "";
    clearMap();
    cancelPending();
    if (sheet) resetStage();
    var query = name.value.trim();
    if (query.length < MIN_CHARS) {
      close();
      announce("");
      return;
    }
    timer = setTimeout(function () {
      timer = 0;
      request(query);
    }, DEBOUNCE_MS);
  });

  name.addEventListener("keydown", function (event) {
    var open = !list.hidden && items.length > 0;
    if (event.key === "ArrowDown") {
      if (!open) return;
      event.preventDefault();
      setActive(active < items.length - 1 ? active + 1 : 0);
    } else if (event.key === "ArrowUp") {
      if (!open) return;
      event.preventDefault();
      setActive(active > 0 ? active - 1 : items.length - 1);
    } else if (event.key === "Enter") {
      if (event.isComposing) return;
      if (open && active >= 0) {
        event.preventDefault();
        pick(active);
      }
    } else if (event.key === "Escape") {
      if (open) {
        event.preventDefault();
        close();
      }
    }
  });

  /* A late response must not reopen the list once the field is left. */
  name.addEventListener("blur", function () {
    cancelPending();
    close();
  });

  form.addEventListener("submit", function (event) {
    cancelPending();
    close();
    /* With the sheet open the pick lives there: the form stays on screen but never posts. */
    if (sheet) {
      event.preventDefault();
      focusQuietly(stage);
      return;
    }
    if (osm.value === "") {
      event.preventDefault();
      announce(text("pick"));
      name.focus();
    }
  });

  if (inPlace) {
    stage.addEventListener("submit", function (event) {
      var target = event.target;
      if (!target || target.tagName !== "FORM") return;
      /* Without SubmitEvent.submitter (older browsers) the pressed button would be lost: let the
         browser post the form itself, which sends it. */
      if (!("submitter" in event)) return;
      event.preventDefault();
      if (busy) return;
      runSubmit(target, event.submitter);
    });

    stage.addEventListener("click", function (event) {
      var closest = event.target && event.target.closest ? event.target : null;
      var lookup = closest ? closest.closest("[data-vg-lookup]") : null;
      if (lookup && stage.contains(lookup)) {
        event.preventDefault();
        if (busy || osm.value === "") return;
        if (detailsHtml && window.history && history.pushState) {
          history.pushState(null, "", window.location.href);
          setStep(true);
        }
        runPick();
        return;
      }
      var control = closest ? closest.closest("[data-vg-retry]") : null;
      if (!control || !stage.contains(control)) return;
      event.preventDefault();
      if (busy) return;
      /* Through the history, so this button and the browser's stay in step. */
      if (requestStep) {
        history.back();
        return;
      }
      clearMap();
      restore(true);
    });
  }

  /* A pick handed over by the hero map (map.js, detail {name, ref}, optionally lon and lat): the
     same flow as a picked suggestion. Below 1200px the stage opens as a sheet over the map (openSheet;
     the card above it is left as it is, so the map stays put); without the stage the filled form is
     scrolled into view. From 1200px up the card over the map is already in view. */
  form.addEventListener("vg:pick", function (event) {
    var detail = event.detail;
    if (!detail || typeof detail.name !== "string" || detail.name === "" ||
      typeof detail.ref !== "string" || !REF.test(detail.ref)) return;
    cancelPending();
    if (busy) {
      announce(text("busy"));
      return;
    }
    close();
    name.value = detail.name;
    osm.value = detail.ref;
    if (!inPlace) {
      focusMap(detail.ref, coords(detail));
      announce(text("picked"));
      if (!(WIDE && WIDE.matches)) {
        form.scrollIntoView({ block: "start", behavior: reducedMotion() ? "auto" : "smooth" });
      }
      return;
    }
    if (sheetMode()) {
      openSheet(detail.ref, coords(detail));
      return;
    }
    markPicked(detail.ref, false);
    runDetails();
    focusMap(detail.ref, coords(detail));
  });

  /* Crossing 1200px with the sheet open: the pick moves into the card, as from 1200px up. */
  if (WIDE && WIDE.addEventListener) {
    WIDE.addEventListener("change", function () {
      if (!WIDE.matches || !sheet) return;
      dock(false);
      if (stage.hidden) return;
      form.hidden = true;
      if (hero) hero.classList.add("vg-picked");
      /* Moving the stage dropped the focus; it goes back to the heading, else the stage. */
      var heading = result.hidden ? null : result.querySelector("h1, h2, h3");
      (heading || stage).focus();
    });
  }

  /* Shows the pick the hash names, or the idle search for an empty or invalid hash. */
  function applyHash() {
    if (!inPlace) return;
    var ref = refOf(window.location.hash);
    if (ref === current) {
      if (requestStep) showDetails();
      return;
    }
    cancelPending();
    close();
    if (ref === "") {
      stopPick();
      clearMap();
      restore(true);
      return;
    }
    stopPick();
    name.value = "";
    osm.value = ref;
    markPicked(ref, true);
    runDetails();
  }

  window.addEventListener("hashchange", applyHash);
  window.addEventListener("popstate", applyHash);
  applyHash();

  window.addEventListener("pageshow", function (event) {
    if (event.persisted) {
      clearMap();
      if (inPlace) resetStage();
      cancelPending();
      osm.value = "";
      close();
      announce("");
      if (basketOn) showItems();
    }
  });
})();
