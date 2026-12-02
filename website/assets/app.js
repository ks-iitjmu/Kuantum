// Fills in the latest release from /release.json. The page already holds sensible
// defaults, so everything still works if this script or the fetch fails.
(function () {
  "use strict";

  var $all = function (sel) { return Array.prototype.slice.call(document.querySelectorAll(sel)); };
  var setText = function (sel, text) { $all(sel).forEach(function (el) { el.textContent = text; }); };

  function formatSize(bytes) {
    // Decimal megabytes, matching what Android's Files app shows.
    return (bytes / 1e6).toFixed(1) + " MB";
  }

  function formatDate(iso) {
    var d = new Date(iso + "T00:00:00");
    if (isNaN(d.getTime())) return iso;
    try {
      return d.toLocaleDateString("en-GB", { day: "numeric", month: "long", year: "numeric" });
    } catch (e) {
      return iso;
    }
  }

  function apply(r) {
    if (!r || typeof r !== "object") return;
    if (typeof r.version === "string") setText("[data-rel-version]", r.version);
    if (typeof r.size === "number" && r.size > 0) setText("[data-rel-size]", formatSize(r.size));
    if (typeof r.sha256 === "string" && /^[0-9a-f]{64}$/i.test(r.sha256)) setText("[data-rel-sha]", r.sha256.toLowerCase());
    if (typeof r.minAndroid === "string") setText("[data-rel-min]", r.minAndroid);
    if (typeof r.file === "string" && r.file.indexOf("/downloads/") === 0) {
      $all("[data-rel-href]").forEach(function (a) { a.setAttribute("href", r.file); });
    }
    if (typeof r.date === "string") {
      $all("[data-rel-date]").forEach(function (el) {
        el.setAttribute("datetime", r.date);
        el.textContent = formatDate(r.date);
      });
    }
    if (Array.isArray(r.notes) && r.notes.length) {
      $all("[data-rel-notes]").forEach(function (ul) {
        var frag = document.createDocumentFragment();
        r.notes.forEach(function (n) {
          if (typeof n !== "string" || !n.trim()) return;
          var li = document.createElement("li");
          li.textContent = n;
          frag.appendChild(li);
        });
        if (frag.childNodes.length) {
          ul.textContent = "";
          ul.appendChild(frag);
        }
      });
    }
  }

  function loadRelease() {
    if (!window.fetch) return;
    fetch("/release.json", { cache: "no-cache", credentials: "same-origin" })
      .then(function (res) { return res.ok ? res.json() : null; })
      .then(apply)
      .catch(function () { /* keep the defaults */ });
  }

  function copyText(text) {
    if (navigator.clipboard && window.isSecureContext) return navigator.clipboard.writeText(text);
    return new Promise(function (resolve, reject) {
      var ta = document.createElement("textarea");
      ta.value = text;
      ta.setAttribute("readonly", "");
      ta.className = "sr-only";
      document.body.appendChild(ta);
      ta.select();
      try { document.execCommand("copy") ? resolve() : reject(); } catch (e) { reject(e); }
      document.body.removeChild(ta);
    });
  }

  function setupCopy() {
    var btn = document.querySelector("[data-copy]");
    var sha = document.querySelector("[data-rel-sha]");
    var status = document.querySelector("[data-copy-status]");
    if (!btn || !sha) return;
    var label = btn.querySelector(".copy-text");
    var icon = btn.querySelector("use");
    var timer;
    btn.addEventListener("click", function () {
      copyText(sha.textContent.trim()).then(function () {
        btn.classList.add("copied");
        if (label) label.textContent = "Copied";
        if (icon) icon.setAttribute("href", "#i-check");
        if (status) status.textContent = "Checksum copied to clipboard";
        clearTimeout(timer);
        timer = setTimeout(function () {
          btn.classList.remove("copied");
          if (label) label.textContent = "Copy";
          if (icon) icon.setAttribute("href", "#i-copy");
          if (status) status.textContent = "";
        }, 2000);
      }, function () {
        // Clipboard unavailable: select the text so it can be copied by hand.
        var range = document.createRange();
        range.selectNodeContents(sha);
        var sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(range);
        if (status) status.textContent = "Checksum selected; copy it manually";
      });
    });
  }

  function setupPlatformNote() {
    var ua = navigator.userAgent || "";
    var isIOS = /iPhone|iPad|iPod/.test(ua) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
    if (isIOS) $all(".ios-note").forEach(function (el) { el.hidden = false; });
  }

  setText("[data-year]", String(new Date().getFullYear()));
  setupCopy();
  setupPlatformNote();
  loadRelease();
})();
