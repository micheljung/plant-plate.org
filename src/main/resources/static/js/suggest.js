/* Name suggestions for the landing form (progressive enhancement; the form works without it).
   Asks our own server (POST, form field q), never a third party. Builds the list with
   textContent only. All visible text comes from data-* attributes rendered by the server.
   Any failure reveals the town and country fields, so the old name + town lookup stays usable. */
(function () {
  "use strict";

  var MIN_CHARS = 3;
  var DEBOUNCE_MS = 250;
  var REF = /^[NWR][1-9][0-9]{0,11}$/;

  var form = document.querySelector("form[data-vg-suggest]");
  if (!form) return;
  var name = form.querySelector("#name");
  var osm = form.querySelector("input[name='osm']");
  var place = form.querySelector("#vg-place-fields");
  var city = form.querySelector("#city");
  var list = form.querySelector("#vg-suggest-list");
  var status = form.querySelector("#vg-suggest-status");
  if (!name || !osm || !place || !city || !list || !status) return;

  var endpoint = form.getAttribute("data-vg-suggest");
  var text = function (key) { return form.getAttribute("data-vg-msg-" + key) || ""; };

  /* A pick never survives a page load, whatever the browser restored. */
  osm.value = "";

  var revealed = place.hasAttribute("data-vg-reveal");
  if (!revealed) {
    place.hidden = true;
    city.required = false;
  }

  var items = [];
  var active = -1;
  var timer = 0;
  var controller = null;

  function announce(message) {
    status.textContent = message;
  }

  function reveal(focusCity) {
    osm.value = "";
    if (!revealed) {
      revealed = true;
      place.hidden = false;
    }
    city.required = true;
    if (focusCity) city.focus();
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

  function pick(index) {
    cancelPending();
    var item = items[index];
    if (!item) return;
    name.value = item.name;
    osm.value = item.ref;
    /* The server ignores town and country when a pick is posted. */
    city.required = false;
    close();
    announce(text("picked"));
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

  function valid(item) {
    return item && typeof item.ref === "string" && REF.test(item.ref) &&
      typeof item.name === "string" && item.name !== "" &&
      (item.country === "CH" || item.country === "DE") &&
      (item.street == null || typeof item.street === "string") &&
      (item.city == null || typeof item.city === "string");
  }

  function fail() {
    close();
    reveal(false);
    announce(text("fallback"));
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
        close();
        announce(text("none"));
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
    if (revealed) city.required = true;
    cancelPending();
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
    if (osm.value === "" && !revealed) {
      event.preventDefault();
      reveal(true);
      announce(text("fallback"));
    }
  });

  window.addEventListener("pageshow", function (event) {
    if (event.persisted) {
      cancelPending();
      osm.value = "";
      if (revealed) city.required = true;
      close();
      announce("");
    }
  });
})();
