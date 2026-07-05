// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// dev-annotate.js — Figma-style comment overlay for the Observatory SPA dev harness.
//
// PRODUCTION SAFETY: this file is a no-op unless window.__OBSERVATORY_WS_BASE is set.
// The production Worker does NOT inject that variable, so even if this file is deployed
// (as a cached static asset) it will silently exit after the first guard check.
//
// USAGE (dev server injects this automatically):
//   1. Click "💬 comment mode" (bottom-right toggle) to enter comment mode.
//   2. Hover to highlight an element; click to open a comment form.
//   3. Type a note and click "add comment" — the dev server stores it in
//      .observatory-dev/comments.jsonl (the agent queue).
//   4. Numbered pins appear on commented elements (amber = open, green = resolved).
//   5. Click a pin to read the note or mark it resolved.
//
// AGENT CONTRACT: an agent (Claude Code / Codex) watches .observatory-dev/comments.jsonl,
// implements fixes for each status:"open" entry, then calls POST /__dev/resolve with the
// comment id.  The live-reload watcher picks up the changed public/ file and refreshes the
// browser automatically, closing the loop.

(function () {
  "use strict";

  // ── Production guard ────────────────────────────────────────────────────────

  if (!window.__OBSERVATORY_WS_BASE) return; // no-op outside the dev server

  // ── Stable CSS selector ─────────────────────────────────────────────────────
  //
  // This algorithm is intentionally duplicated from observatory-dev-core.mjs so
  // that dev-annotate.js has zero module dependencies and works as a plain script.
  // Keep the two in sync when changing the priority rules.
  //
  // Priority: #id → [data-*] → nth-of-type path up to <body>.

  function stableSelector(el) {
    if (el.id) {
      return "#" + el.id.replace(/([^\w-])/g, "\\$1");
    }
    if (el.dataset) {
      for (var entries = Object.entries(el.dataset), i = 0; i < entries.length; i++) {
        var k = entries[i][0], v = entries[i][1];
        if (v && v.indexOf('"') === -1 && v.indexOf("'") === -1) {
          return "[data-" + k + '="' + v + '"]';
        }
      }
    }
    // nth-of-type path
    var parts = [];
    var cur = el;
    while (cur && cur.tagName) {
      var tag = cur.tagName.toUpperCase();
      if (tag === "BODY" || tag === "HTML") break;
      var tagLower = cur.tagName.toLowerCase();
      var nth = 1;
      var sib = cur.previousElementSibling;
      while (sib) {
        if (sib.tagName && sib.tagName.toUpperCase() === tag) nth++;
        sib = sib.previousElementSibling;
      }
      parts.unshift(tagLower + ":nth-of-type(" + nth + ")");
      cur = cur.parentElement;
    }
    return parts.length ? parts.join(" > ") : (el.tagName || "div").toLowerCase();
  }

  // ── Styles ──────────────────────────────────────────────────────────────────

  var css = [
    "#__dev-toggle{position:fixed;bottom:16px;right:16px;z-index:99999;",
    "  padding:8px 14px;border-radius:20px;background:#1a1a2e;color:#fff;",
    "  border:2px solid #555;cursor:pointer;font:13px/1 monospace;opacity:.85;}",
    "#__dev-toggle.active{background:#f59e0b;color:#000;border-color:#f59e0b;opacity:1;}",
    ".__dev-hover{outline:2px dashed #f59e0b !important;outline-offset:2px;cursor:crosshair !important;}",
    "#__dev-form{position:fixed;z-index:100000;background:#1a1a2e;border:1px solid #555;",
    "  border-radius:8px;padding:12px;width:280px;box-shadow:0 4px 16px rgba(0,0,0,.4);}",
    "#__dev-form textarea{width:100%;box-sizing:border-box;background:#111;color:#eee;",
    "  border:1px solid #444;border-radius:4px;padding:6px;font:13px/1.4 monospace;",
    "  height:80px;resize:vertical;}",
    "#__dev-form-meta{display:block;color:#888;font:11px monospace;",
    "  margin-bottom:6px;word-break:break-all;}",
    "#__dev-form-actions{display:flex;gap:6px;margin-top:8px;}",
    "#__dev-form-actions button{flex:1;padding:6px;border-radius:4px;border:none;",
    "  cursor:pointer;font:12px/1 monospace;}",
    "#__dev-form-submit{background:#f59e0b;color:#000;}",
    "#__dev-form-cancel{background:#333;color:#eee;}",
    ".__dev-pin{position:fixed;z-index:99998;width:22px;height:22px;border-radius:50%;",
    "  display:flex;align-items:center;justify-content:center;",
    "  font:bold 11px/1 monospace;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.4);",
    "  user-select:none;}",
    ".__dev-pin.open{background:#f59e0b;color:#000;}",
    ".__dev-pin.resolved{background:#22c55e;color:#000;}",
    "#__dev-detail{position:fixed;z-index:100001;background:#1a1a2e;border:1px solid #555;",
    "  border-radius:8px;padding:12px;max-width:320px;",
    "  box-shadow:0 4px 16px rgba(0,0,0,.4);color:#eee;}",
    "#__dev-detail p{margin:0 0 8px;font:13px/1.4 sans-serif;word-break:break-word;}",
    "#__dev-detail small{color:#888;font:11px monospace;display:block;margin-bottom:6px;}",
    "#__dev-detail-actions{display:flex;gap:6px;margin-top:8px;}",
    "#__dev-detail-actions button{flex:1;padding:6px;border-radius:4px;border:none;",
    "  cursor:pointer;font:12px/1 monospace;}",
    "#__dev-detail-resolve{background:#22c55e;color:#000;}",
    "#__dev-detail-close{background:#333;color:#eee;}",
  ].join("");
  var styleEl = document.createElement("style");
  styleEl.textContent = css;
  document.head.appendChild(styleEl);

  // ── State ───────────────────────────────────────────────────────────────────

  var commentMode = false;
  var hoveredEl   = null;
  var formEl      = null;
  var detailEl    = null;
  var pinLayer    = null;
  var pollTimer   = null;

  // ── Toggle button ───────────────────────────────────────────────────────────

  var toggleBtn = document.createElement("button");
  toggleBtn.id = "__dev-toggle";
  toggleBtn.textContent = "💬 comment mode";
  document.body.appendChild(toggleBtn);

  // ── Pin layer (container for all pins, re-populated on each poll) ───────────

  pinLayer = document.createElement("div");
  pinLayer.id = "__dev-pins";
  document.body.appendChild(pinLayer);

  // ── Helper: is the element part of the dev-overlay chrome? ──────────────────

  function isDevEl(el) {
    return !!(el.closest &&
      el.closest("#__dev-toggle,#__dev-form,#__dev-detail,#__dev-pins,.__dev-pin"));
  }

  // ── Hover highlight ─────────────────────────────────────────────────────────

  function onMouseOver(e) {
    if (!commentMode || formEl) return;
    if (hoveredEl) hoveredEl.classList.remove("__dev-hover");
    hoveredEl = e.target;
    if (hoveredEl && !isDevEl(hoveredEl)) hoveredEl.classList.add("__dev-hover");
  }

  function onMouseOut() {
    if (hoveredEl) { hoveredEl.classList.remove("__dev-hover"); hoveredEl = null; }
  }

  // ── Comment form ─────────────────────────────────────────────────────────────

  function closeForm() {
    if (formEl) { formEl.remove(); formEl = null; }
  }

  function showForm(el, clientX, clientY) {
    closeForm();
    if (hoveredEl) { hoveredEl.classList.remove("__dev-hover"); hoveredEl = null; }

    var rect = el.getBoundingClientRect();
    var sel  = stableSelector(el);
    var html = el.outerHTML.slice(0, 300) + (el.outerHTML.length > 300 ? "…" : "");

    formEl = document.createElement("div");
    formEl.id = "__dev-form";
    // Clamp to viewport so the form is never off-screen
    var fx = Math.min(clientX, window.innerWidth - 296);
    var fy = Math.min(clientY + 8, window.innerHeight - 160);
    formEl.style.left = fx + "px";
    formEl.style.top  = fy + "px";

    var meta = document.createElement("span");
    meta.id = "__dev-form-meta";
    meta.textContent = sel;

    var textarea = document.createElement("textarea");
    textarea.placeholder = "Describe the change…";

    var actions = document.createElement("div");
    actions.id = "__dev-form-actions";

    var submitBtn = document.createElement("button");
    submitBtn.id = "__dev-form-submit";
    submitBtn.textContent = "💾 add comment";
    submitBtn.onclick = function () {
      var note = textarea.value.trim();
      if (!note) { textarea.focus(); return; }
      var record = {
        id:          "c-" + Date.now() + "-" + Math.random().toString(36).slice(2, 8),
        ts:          new Date().toISOString(),
        url:         location.href,
        selector:    sel,
        rect:        { x: Math.round(rect.left), y: Math.round(rect.top),
                       w: Math.round(rect.width), h: Math.round(rect.height) },
        elementHtml: html,
        comment:     note,
        status:      "open",
      };
      fetch("/__dev/comment", {
        method:  "POST",
        headers: { "content-type": "application/json" },
        body:    JSON.stringify(record),
      })
        .then(function (r) { return r.json(); })
        .then(function ()  { closeForm(); refreshPins(); })
        .catch(function (e) { console.warn("[dev-annotate] POST comment failed:", e); });
    };

    var cancelBtn = document.createElement("button");
    cancelBtn.id = "__dev-form-cancel";
    cancelBtn.textContent = "cancel";
    cancelBtn.onclick = closeForm;

    actions.appendChild(submitBtn);
    actions.appendChild(cancelBtn);
    formEl.appendChild(meta);
    formEl.appendChild(textarea);
    formEl.appendChild(actions);
    document.body.appendChild(formEl);
    textarea.focus();
  }

  function onClick(e) {
    if (!commentMode) return;
    if (isDevEl(e.target)) return;
    e.preventDefault();
    e.stopPropagation();
    showForm(e.target, e.clientX, e.clientY);
  }

  // ── Detail popup ────────────────────────────────────────────────────────────

  function closeDetail() {
    if (detailEl) { detailEl.remove(); detailEl = null; }
  }

  function showDetail(comment, pinX, pinY) {
    closeDetail();
    detailEl = document.createElement("div");
    detailEl.id = "__dev-detail";

    // Position to the right of the pin, clamped to viewport
    var dx = Math.min(pinX + 14, window.innerWidth - 340);
    var dy = Math.min(pinY,      window.innerHeight - 180);
    detailEl.style.left = dx + "px";
    detailEl.style.top  = dy + "px";

    var body = document.createElement("p");
    body.textContent = comment.comment;

    var meta = document.createElement("small");
    meta.textContent = comment.selector + "  ·  " + comment.status + "  ·  " +
      comment.ts.slice(0, 16).replace("T", " ");

    var acts = document.createElement("div");
    acts.id = "__dev-detail-actions";

    if (comment.status !== "resolved") {
      var resolveBtn = document.createElement("button");
      resolveBtn.id = "__dev-detail-resolve";
      resolveBtn.textContent = "✅ resolve";
      resolveBtn.onclick = function () {
        fetch("/__dev/resolve", {
          method:  "POST",
          headers: { "content-type": "application/json" },
          body:    JSON.stringify({ id: comment.id }),
        })
          .then(function () { closeDetail(); refreshPins(); })
          .catch(function (e) { console.warn("[dev-annotate] POST resolve failed:", e); });
      };
      acts.appendChild(resolveBtn);
    }

    var closeBtn = document.createElement("button");
    closeBtn.id = "__dev-detail-close";
    closeBtn.textContent = "close";
    closeBtn.onclick = closeDetail;
    acts.appendChild(closeBtn);

    detailEl.appendChild(body);
    detailEl.appendChild(meta);
    detailEl.appendChild(acts);
    document.body.appendChild(detailEl);
  }

  // ── Pin rendering ───────────────────────────────────────────────────────────
  //
  // Pins are positioned with `position:fixed` relative to the current viewport.
  // They are re-rendered every 2 s (the poll interval), which also keeps them
  // aligned after the user scrolls.

  function refreshPins() {
    fetch("/__dev/comments")
      .then(function (r) { return r.json(); })
      .then(function (comments) {
        pinLayer.innerHTML = ""; // clear; will re-populate below
        comments.forEach(function (c, i) {
          // Try to locate the element in the current DOM by its stored selector
          var el = null;
          try { el = document.querySelector(c.selector); } catch (_) {}

          // Fall back to the stored bounding rect if the element isn't found
          var px, py;
          if (el) {
            var r = el.getBoundingClientRect();
            px = r.left + r.width * 0.5;
            py = r.top;
          } else if (c.rect && c.rect.x != null) {
            px = c.rect.x;
            py = c.rect.y;
          } else {
            return; // nowhere to anchor; skip
          }

          var pin = document.createElement("div");
          pin.className = "__dev-pin " + (c.status === "resolved" ? "resolved" : "open");
          pin.textContent = String(i + 1);
          pin.style.left  = (px - 11) + "px";
          pin.style.top   = (py - 11) + "px";
          pin.title = c.comment;

          // Capture loop variables
          (function (comment, pinLeft, pinTop) {
            pin.onclick = function (e) {
              e.stopPropagation();
              showDetail(comment, pinLeft + 22, pinTop);
            };
          })(c, px, py);

          pinLayer.appendChild(pin);
        });
      })
      .catch(function () {}); // dev server not running → silent no-op
  }

  // ── Toggle handler ──────────────────────────────────────────────────────────

  toggleBtn.onclick = function () {
    commentMode = !commentMode;
    toggleBtn.classList.toggle("active", commentMode);
    if (!commentMode) {
      closeForm();
      closeDetail();
      if (hoveredEl) { hoveredEl.classList.remove("__dev-hover"); hoveredEl = null; }
    }
  };

  // ── Global event listeners ──────────────────────────────────────────────────

  document.addEventListener("mouseover", onMouseOver, true);
  document.addEventListener("mouseout",  onMouseOut,  true);
  document.addEventListener("click",     onClick,     true);

  // Escape closes open form or detail popup
  document.addEventListener("keydown", function (e) {
    if (e.key === "Escape") { closeForm(); closeDetail(); }
  });

  // Click outside the detail panel closes it
  document.addEventListener("click", function (e) {
    if (detailEl && !detailEl.contains(e.target) && !(e.target.closest && e.target.closest(".__dev-pin"))) {
      closeDetail();
    }
  });

  // ── Kick off polling ────────────────────────────────────────────────────────

  refreshPins();                        // load existing pins on page load
  pollTimer = setInterval(refreshPins, 2000); // re-render pins + check for new comments

})();
