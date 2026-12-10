/*
 * Focus-mode navigation for stream-whatever. Injected into the top frame of every page.
 *
 * Exposes window.__tvnav:
 *   setEnabled(bool)  show/hide the focus ring
 *   move(dir)         'left' | 'right' | 'up' | 'down'  ->  'moved' | 'scrolled' | 'keys' | 'none'
 *   activate()        ->  'tap:<xFraction>,<yFraction>' (native side taps there) | 'focused' | 'media'
 *   media(action)     'toggle' | 'ff' | 'rw'  ->  'ok' | 'none'
 *   hover(xf, yf)     pointer-mode hover fallback at a screen fraction  ->  'native' | 'ok' | 'none'
 *   corner()          fullscreen-button spot of the player on screen  ->  'tap:<xf>,<yf>' | 'wait' | 'none'
 *   fullscreenPlayer()  arm a fullscreen request for the player; native side taps to fire it  ->  'tap:..' | 'none'
 *
 * Written in ES5 so it also runs on the older WebViews that ship with early Fire OS.
 */
(function () {
  'use strict';
  if (window.__tvnav) return;

  var SELECTOR = [
    'a[href]', 'button', 'input:not([type="hidden"])', 'select', 'textarea', 'summary',
    'video[controls]', 'audio[controls]', 'iframe',
    '[tabindex]:not([tabindex="-1"])',
    '[role="button"]', '[role="link"]', '[role="tab"]', '[role="menuitem"]', '[role="option"]',
    '[role="checkbox"]', '[role="switch"]', '[role="radio"]', '[role="slider"]',
    '[onclick]', '[contenteditable="true"]', '[contenteditable=""]'
  ].join(',');

  var NO_AUTOFOCUS = /^(INPUT|TEXTAREA|SELECT|IFRAME)$/;

  // Cloudflare's "Verify you are human" box is an iframe inside a closed shadow root, which page
  // script cannot see into. What it can see is the hidden form field the box fills in; the box is
  // the element next to that. Its checkbox is at the left end, and the box itself is 300px wide
  // even when the element holding it is stretched across the page.
  var WIDGET_FIELD = 'input[name="cf-turnstile-response"]';
  var WIDGET_WIDTH = 300;
  var WIDGET_CHECKBOX_X = 30;
  var HEURISTIC_BUDGET = 6000;   // max getComputedStyle() calls per scan for cursor:pointer nodes
  var CACHE_MS = 2000;
  var RING_PAD = 4;
  var SEEK_SECONDS = 10;
  var CORNER_DX = 24;            // CSS px in from a player's right / bottom edge: lands on the
  var CORNER_DY = 22;            // last button of the control bar in the common web players
  var CORNER_MIN_W = 200;        // ignore ad and tracking frames
  var CORNER_MIN_H = 110;

  var enabled = false;
  var current = null;
  var lastRect = null;
  var ring = null;
  var followUntil = 0;
  var following = false;
  var cache = null;
  var cacheAt = 0;
  var dirty = true;

  // ---------------------------------------------------------------- helpers

  function vw() { return window.innerWidth; }
  function vh() { return window.innerHeight; }

  function fullscreenEl() {
    return document.fullscreenElement || document.webkitFullscreenElement || null;
  }

  function connected(el) {
    if (!el) return false;
    if (typeof el.isConnected === 'boolean') return el.isConnected;
    return document.documentElement.contains(el);
  }

  function parentOf(node) {
    return node.parentNode || node.host || null;
  }

  function containsDeep(ancestor, node) {
    for (var n = node; n; n = parentOf(n)) if (n === ancestor) return true;
    return false;
  }

  function deepElementFromPoint(x, y) {
    var el = document.elementFromPoint(x, y);
    while (el && el.shadowRoot && el.shadowRoot.elementFromPoint) {
      var inner = el.shadowRoot.elementFromPoint(x, y);
      if (!inner || inner === el) break;
      el = inner;
    }
    return el;
  }

  function rectOf(el) {
    var r = el.getBoundingClientRect();
    if (el.__tvnavWidget && r.width > WIDGET_WIDTH) {
      return { left: r.left, top: r.top, right: r.left + WIDGET_WIDTH, bottom: r.bottom, width: WIDGET_WIDTH, height: r.height };
    }
    if ((r.width < 4 || r.height < 4) && el.firstElementChild) {
      // Inline <a> wrapping a block or image: use the children's box instead.
      var l = Infinity, t = Infinity, rt = -Infinity, b = -Infinity, kids = el.children;
      for (var i = 0; i < kids.length && i < 8; i++) {
        var k = kids[i].getBoundingClientRect();
        if (k.width < 1 || k.height < 1) continue;
        l = Math.min(l, k.left); t = Math.min(t, k.top);
        rt = Math.max(rt, k.right); b = Math.max(b, k.bottom);
      }
      if (rt > l && b > t) return { left: l, top: t, right: rt, bottom: b, width: rt - l, height: b - t };
    }
    return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height };
  }

  function inViewport(r) {
    return r.right > 0 && r.bottom > 0 && r.left < vw() && r.top < vh();
  }

  function rectContains(outer, inner) {
    return inner.left >= outer.left - 1 && inner.right <= outer.right + 1 &&
           inner.top >= outer.top - 1 && inner.bottom <= outer.bottom + 1;
  }

  /** A point inside the element that actually hits it (not something stacked on top), or null. */
  function hitPoint(el, r) {
    var l = Math.max(r.left, 0), t = Math.max(r.top, 0);
    var rt = Math.min(r.right, vw()), b = Math.min(r.bottom, vh());
    if (rt - l < 2 || b - t < 2) return null;
    var pts = [
      [(l + rt) / 2, (t + b) / 2],
      [l + (rt - l) * 0.2, (t + b) / 2],
      [(l + rt) / 2, t + (b - t) * 0.25],
      [l + (rt - l) * 0.8, t + (b - t) * 0.75]
    ];
    for (var i = 0; i < pts.length; i++) {
      var hit = deepElementFromPoint(pts[i][0], pts[i][1]);
      if (hit && (hit === el || containsDeep(el, hit))) return { x: pts[i][0], y: pts[i][1] };
    }
    return null;
  }

  // ---------------------------------------------------------------- candidates

  /** All potentially interactive elements, in document order. Cached; rects are not. */
  function gather() {
    var now = Date.now();
    if (cache && !dirty && now - cacheAt < CACHE_MS) return cache;

    var fs = fullscreenEl();
    var out = [];
    if (fs && (fs.tagName === 'VIDEO' || fs.tagName === 'IFRAME')) {
      cache = out; cacheAt = now; dirty = false;
      return out;
    }

    var covered = new Set();
    var budget = HEURISTIC_BUDGET;
    var heuristics = true;
    try {
      heuristics = !document.body || getComputedStyle(document.body).cursor !== 'pointer';
    } catch (e) { heuristics = false; }

    (function walk(root) {
      var all = root.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        var el = all[i];
        if (el === ring) continue;
        var parent = el.parentElement || (el.parentNode && el.parentNode.host) || null;
        var parentCovered = parent ? covered.has(parent) : false;
        if (el.matches(SELECTOR)) {
          out.push(el);
          covered.add(el);
        } else if (parentCovered) {
          covered.add(el);
        } else if (heuristics && budget > 0) {
          // Click targets with no semantics (div + JS listener) nearly always set cursor:pointer.
          budget--;
          if (getComputedStyle(el).cursor === 'pointer') {
            covered.add(el);
            el.__tvnavHeuristic = true;
            out.push(el);
          }
        }
        if (el.shadowRoot) walk(el.shadowRoot);
      }
    })(fs || document);

    var fields = (fs || document).querySelectorAll(WIDGET_FIELD);
    for (var j = 0; j < fields.length; j++) {
      var box = fields[j].previousElementSibling || fields[j].parentElement;
      if (!box) continue;
      box.__tvnavWidget = true;
      if (out.indexOf(box) < 0) out.push(box);
    }

    cache = out; cacheAt = now; dirty = false;
    return out;
  }

  /** Candidates that are visible, enabled and within half a screen of the viewport. */
  function measure() {
    var els = gather(), out = [];
    var w = vw(), h = vh();
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (!connected(el) || el.disabled) continue;
      var r = rectOf(el);
      if (r.width < 4 || r.height < 4) continue;
      if (r.bottom < -0.6 * h || r.top > 1.6 * h || r.right < -0.6 * w || r.left > 1.6 * w) continue;
      if (el.tagName === 'IFRAME' && (r.width < 60 || r.height < 40)) continue;
      if (el.__tvnavHeuristic && r.width * r.height > 0.6 * w * h) continue;
      var cs = getComputedStyle(el);
      if (cs.visibility !== 'visible' || cs.display === 'none' || cs.pointerEvents === 'none') continue;
      if (parseFloat(cs.opacity) < 0.02) continue;
      if (el.closest && el.closest('[aria-hidden="true"],[inert]')) continue;
      var visible = inViewport(r);
      if (visible && el !== current && !hitPoint(el, r)) continue;   // covered by a modal, clipped, ...
      out.push({ el: el, r: r, visible: visible });
    }
    return out;
  }

  // ---------------------------------------------------------------- spatial search

  // Re-express a rect along the direction of travel: near/far on the travel axis, s1/s2 across it.
  function along(r, dir) {
    switch (dir) {
      case 'right': return { near: r.left, far: r.right, s1: r.top, s2: r.bottom };
      case 'left': return { near: -r.right, far: -r.left, s1: r.top, s2: r.bottom };
      case 'down': return { near: r.top, far: r.bottom, s1: r.left, s2: r.right };
      default: return { near: -r.bottom, far: -r.top, s1: r.left, s2: r.right };
    }
  }

  function pick(dir, from, cands, strict, visibleOnly) {
    var f = along(from, dir), fc = (f.near + f.far) / 2;
    var best = null, bestScore = Infinity;
    for (var i = 0; i < cands.length; i++) {
      var c = cands[i];
      if (c.el === current) continue;
      if (visibleOnly && !c.visible) continue;
      var a = along(c.r, dir), ac = (a.near + a.far) / 2;
      if (ac <= fc + 1) continue;                                   // must be ahead of us
      var nested = rectContains(from, c.r) || rectContains(c.r, from);
      var tolerance = Math.min(f.far - f.near, a.far - a.near) * 0.5;
      if (!nested && a.near < f.far - tolerance) continue;          // must start past our far edge
      var primary = Math.max(0, a.near - f.far);
      var overlap = Math.min(f.s2, a.s2) - Math.max(f.s1, a.s1);
      var ortho = overlap > 0 ? 0 : -overlap;
      if (strict && ortho > primary * 2 + (f.s2 - f.s1)) continue;  // outside the cone of travel
      var align = Math.abs((a.s1 + a.s2) / 2 - (f.s1 + f.s2) / 2);
      var score = primary + ortho * 2.5 + (overlap > 0 ? 0 : 40) + align * 0.15;
      if (score < bestScore) { bestScore = score; best = c; }
    }
    return best;
  }

  /** Tab-order neighbour: next/previous candidate in document order. */
  function sequential(dir, cands) {
    for (var i = 0; i < cands.length; i++) {
      if (cands[i].el === current) return cands[dir === 'right' ? i + 1 : i - 1] || null;
    }
    return null;
  }

  function firstVisible(cands) {
    var fallback = null;
    for (var i = 0; i < cands.length; i++) {
      var r = cands[i].r;
      if (!cands[i].visible) continue;
      if (r.top >= 0 && r.left >= 0 && r.bottom <= vh() && r.right <= vw()) return cands[i];
      if (!fallback) fallback = cands[i];
    }
    return fallback;
  }

  // ---------------------------------------------------------------- ring

  function ensureRing() {
    if (!ring) {
      ring = document.createElement('div');
      ring.setAttribute('aria-hidden', 'true');
      var s = ring.style;
      s.position = 'fixed';
      s.zIndex = '2147483647';
      s.pointerEvents = 'none';
      s.boxSizing = 'border-box';
      s.border = '3px solid #ffffff';
      s.borderRadius = '8px';
      s.boxShadow = '0 0 0 3px #1e9bff, 0 0 18px 4px rgba(30,155,255,0.75), inset 0 0 0 1px rgba(0,0,0,0.6)';
      s.transition = 'left 90ms ease-out, top 90ms ease-out, width 90ms ease-out, height 90ms ease-out';
      s.display = 'none';
      s.margin = '0';
      s.padding = '0';
      s.background = 'transparent';
    }
    var fs = fullscreenEl();
    var host = fs && fs.tagName !== 'VIDEO' && fs.tagName !== 'IFRAME' ? fs : document.documentElement;
    if (ring.parentNode !== host) host.appendChild(ring);
    return ring;
  }

  function placeRing() {
    if (!enabled || !current || !connected(current)) {
      if (ring) ring.style.display = 'none';
      return;
    }
    var r = rectOf(current);
    if (r.width < 1 && r.height < 1) {
      if (ring) ring.style.display = 'none';
      return;
    }
    lastRect = r;
    var s = ensureRing().style;
    s.left = (r.left - RING_PAD) + 'px';
    s.top = (r.top - RING_PAD) + 'px';
    s.width = (r.width + RING_PAD * 2) + 'px';
    s.height = (r.height + RING_PAD * 2) + 'px';
    s.display = 'block';
  }

  function follow(ms) {
    followUntil = Date.now() + ms;
    if (following) return;
    following = true;
    (function tick() {
      placeRing();
      if (Date.now() < followUntil) requestAnimationFrame(tick); else following = false;
    })();
  }

  function setCurrent(el) {
    current = el;
    if (!NO_AUTOFOCUS.test(el.tagName) && !el.isContentEditable) {
      try { el.focus({ preventScroll: true }); } catch (e) { /* not focusable */ }
    }
    var r = rectOf(el), margin = 70;
    var offV = r.top < margin || r.bottom > vh() - margin;
    var offH = r.left < 0 || r.right > vw();
    if (offV || offH) {
      try {
        el.scrollIntoView({
          behavior: 'smooth',
          block: offV ? 'center' : 'nearest',
          inline: offH ? 'center' : 'nearest'
        });
      } catch (e) { el.scrollIntoView(); }
    }
    placeRing();
    follow(900);
  }

  // ---------------------------------------------------------------- scrolling

  function canScroll(el, dir) {
    if (!el || el.nodeType !== 1) return false;
    var isRoot = el === document.scrollingElement || el === document.documentElement || el === document.body;
    var vertical = dir === 'up' || dir === 'down';
    if (!isRoot) {
      var cs = getComputedStyle(el), o = vertical ? cs.overflowY : cs.overflowX;
      if (o !== 'auto' && o !== 'scroll' && o !== 'overlay') return false;
    }
    var view = isRoot ? (vertical ? vh() : vw()) : (vertical ? el.clientHeight : el.clientWidth);
    var size = vertical ? el.scrollHeight : el.scrollWidth;
    var pos = vertical ? el.scrollTop : el.scrollLeft;
    if (size <= view + 1) return false;
    return dir === 'up' || dir === 'left' ? pos > 0 : pos + view < size - 1;
  }

  function scrollPage(dir) {
    var starts = [];
    if (current && connected(current)) starts.push(current);
    var mid = deepElementFromPoint(vw() / 2, vh() / 2);
    if (mid) starts.push(mid);
    if (document.scrollingElement) starts.push(document.scrollingElement);
    for (var i = 0; i < starts.length; i++) {
      for (var n = starts[i]; n; n = parentOf(n)) {
        if (!canScroll(n, dir)) continue;
        var vertical = dir === 'up' || dir === 'down';
        var isRoot = n === document.scrollingElement || n === document.documentElement || n === document.body;
        var amount = 0.55 * (vertical ? (isRoot ? vh() : n.clientHeight) : (isRoot ? vw() : n.clientWidth));
        if (dir === 'up' || dir === 'left') amount = -amount;
        var opts = vertical ? { top: amount, behavior: 'smooth' } : { left: amount, behavior: 'smooth' };
        try { n.scrollBy(opts); } catch (e) { n.scrollTop += vertical ? amount : 0; n.scrollLeft += vertical ? 0 : amount; }
        follow(900);
        return true;
      }
    }
    return false;
  }

  // ---------------------------------------------------------------- media

  function findVideo() {
    var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
    if (!vids.length) {
      var els = document.querySelectorAll('*');
      for (var i = 0; i < els.length && i < 8000; i++) {
        if (els[i].shadowRoot) vids = vids.concat(Array.prototype.slice.call(els[i].shadowRoot.querySelectorAll('video')));
      }
    }
    var best = null, bestScore = -1;
    for (var j = 0; j < vids.length; j++) {
      var v = vids[j], r = v.getBoundingClientRect();
      var score = r.width * r.height + (!v.paused && !v.ended ? 1e9 : 0);
      if (r.width < 40 || r.height < 30) continue;
      if (score > bestScore) { bestScore = score; best = v; }
    }
    return best;
  }

  function media(action) {
    var v = findVideo();
    if (!v) return 'none';
    if (action === 'toggle') {
      if (v.paused) { var p = v.play(); if (p && p.catch) p.catch(function () {}); } else v.pause();
    } else {
      var t = v.currentTime + (action === 'ff' ? SEEK_SECONDS : -SEEK_SECONDS);
      var end = isFinite(v.duration) ? v.duration : t;
      v.currentTime = Math.max(0, Math.min(end, t));
    }
    return 'ok';
  }

  // ---------------------------------------------------------------- hover fallback

  // Pointer mode sends native mouse-hover events, but some vendor WebViews (Fire OS) drop them.
  // When no real mousemove has been seen lately, synthesise the hover events in-page so that
  // "show controls on mouse move" player UIs still react. (CSS :hover cannot be faked.)
  var lastTrustedMove = 0;
  var hoverEl = null;
  document.addEventListener('mousemove', function (e) { if (e.isTrusted) lastTrustedMove = Date.now(); }, true);

  function fire(el, type, x, y, bubbles, related) {
    var init = {
      bubbles: bubbles, cancelable: bubbles, composed: true, view: window,
      clientX: x, clientY: y, screenX: x, screenY: y, relatedTarget: related || null,
      pointerId: 1, pointerType: 'mouse', isPrimary: true
    };
    try {
      var pointer = type.indexOf('pointer') === 0 && window.PointerEvent;
      el.dispatchEvent(pointer ? new PointerEvent(type, init) : new MouseEvent(type, init));
    } catch (e) { /* detached or exotic node */ }
  }

  function chain(el) {
    var out = [];
    for (var n = el; n && n.nodeType === 1 && out.length < 40; n = parentOf(n)) out.push(n);
    return out;
  }

  function hover(fx, fy) {
    if (Date.now() - lastTrustedMove < 600) return 'native';
    var vv = window.visualViewport;
    var x = vv ? vv.offsetLeft + fx * vv.width : fx * vw();
    var y = vv ? vv.offsetTop + fy * vv.height : fy * vh();
    var el = deepElementFromPoint(x, y);
    if (!el || el === ring) return 'none';
    if (el !== hoverEl) {
      var old = hoverEl && connected(hoverEl) ? hoverEl : null;
      var entering = chain(el), leaving = old ? chain(old) : [], i;
      if (old) {
        fire(old, 'pointerout', x, y, true, el);
        fire(old, 'mouseout', x, y, true, el);
        for (i = 0; i < leaving.length; i++) {
          if (entering.indexOf(leaving[i]) < 0) fire(leaving[i], 'mouseleave', x, y, false, el);
        }
      }
      fire(el, 'pointerover', x, y, true, old);
      fire(el, 'mouseover', x, y, true, old);
      for (i = entering.length - 1; i >= 0; i--) {
        if (leaving.indexOf(entering[i]) < 0) fire(entering[i], 'mouseenter', x, y, false, old);
      }
      hoverEl = el;
    }
    fire(el, 'pointermove', x, y, true, null);
    fire(el, 'mousemove', x, y, true, null);
    return 'ok';
  }

  // ---------------------------------------------------------------- public API

  function move(dir) {
    var fs = fullscreenEl();
    if (fs && fs.tagName === 'VIDEO') {
      if (dir === 'left' || dir === 'right') media(dir === 'right' ? 'ff' : 'rw');
      return 'media';
    }
    if (fs && fs.tagName === 'IFRAME') return 'keys';

    var cands = measure();
    if (!cands.length) return scrollPage(dir) ? 'scrolled' : 'none';

    var from = null;
    if (current && connected(current)) {
      var r = rectOf(current);
      if (r.width >= 1 && r.height >= 1 && inViewport(r)) from = r;
    } else if (lastRect && inViewport(lastRect)) {
      current = null;
      from = lastRect;   // the focused node was removed (SPA re-render): continue from where it was
    }
    if (!from) {
      var first = firstVisible(cands);
      if (first) { setCurrent(first.el); return 'moved'; }
      return scrollPage(dir) ? 'scrolled' : 'none';
    }

    var horizontal = dir === 'left' || dir === 'right';
    var next = pick(dir, from, cands, true, false);
    if (!next && !horizontal) next = pick(dir, from, cands, false, true);
    if (!next && horizontal) next = sequential(dir, cands);
    if (next) { setCurrent(next.el); return 'moved'; }
    return scrollPage(dir) ? 'scrolled' : 'none';
  }

  function activate() {
    var fs = fullscreenEl();
    if (fs && fs.tagName === 'VIDEO') { media('toggle'); return 'media'; }
    if (fs && fs.tagName === 'IFRAME') return 'tap:0.5,0.5';

    if (!current || !connected(current)) {
      var cands = measure();
      var first = firstVisible(cands);
      if (first) { setCurrent(first.el); return 'focused'; }
      return cands.length ? 'focused' : 'tap:0.5,0.5';
    }
    var r = rectOf(current);
    if (!inViewport(r)) { setCurrent(current); return 'focused'; }
    var pt = current.__tvnavWidget
      ? { x: r.left + Math.min(WIDGET_CHECKBOX_X, r.width / 2), y: (r.top + r.bottom) / 2 }
      : hitPoint(current, r) || {
        x: (Math.max(r.left, 0) + Math.min(r.right, vw())) / 2,
        y: (Math.max(r.top, 0) + Math.min(r.bottom, vh())) / 2
      };
    // Map layout-viewport px to a fraction of what is on screen.
    var vv = window.visualViewport;
    var fx = vv ? (pt.x - vv.offsetLeft) / vv.width : pt.x / vw();
    var fy = vv ? (pt.y - vv.offsetTop) / vv.height : pt.y / vh();
    return 'tap:' + fx.toFixed(5) + ',' + fy.toFixed(5);
  }

  // ---------------------------------------------------------------- player corner

  var PLAYER_TAGS = /^(IFRAME|VIDEO|EMBED|OBJECT)$/;

  function visibleArea(r) {
    var w = Math.min(r.right, vw()) - Math.max(r.left, 0);
    var h = Math.min(r.bottom, vh()) - Math.max(r.top, 0);
    return w > 0 && h > 0 ? w * h : 0;
  }

  /** The player the corner tap is aimed at: fullscreen element, else the focused one, else the biggest on screen. */
  function findPlayer() {
    var fs = fullscreenEl();
    if (fs) return fs;
    if (current && connected(current) && PLAYER_TAGS.test(current.tagName)) return current;
    var els = document.querySelectorAll('iframe,video,embed,object');
    var best = null, bestScore = 0;
    for (var i = 0; i < els.length; i++) {
      var r = els[i].getBoundingClientRect();
      if (r.width < CORNER_MIN_W || r.height < CORNER_MIN_H) continue;
      var cs = getComputedStyle(els[i]);
      if (cs.visibility !== 'visible' || cs.display === 'none') continue;
      // Whatever is on screen wins; a player scrolled out of view only counts when nothing is.
      var seen = visibleArea(r);
      var score = seen > 0 ? 1e12 + seen : r.width * r.height;
      if (score > bestScore) { bestScore = score; best = els[i]; }
    }
    return best || findVideo();   // findVideo also looks inside shadow roots
  }

  /**
   * Where a player's fullscreen button nearly always sits: the right end of the control bar,
   * just inside the bottom-right corner. Works for players in cross-origin iframes, which the
   * focus ring cannot see into.  ->  'tap:<xf>,<yf>' | 'wait' (scrolling it into view) | 'none'
   */
  function corner() {
    var el = findPlayer();
    if (!el) return 'none';
    var r = el.getBoundingClientRect();
    if (r.width < 1 || r.height < 1) return 'none';
    var x = r.right - Math.min(CORNER_DX, r.width / 4);
    var y = r.bottom - Math.min(CORNER_DY, r.height / 4);
    if (x < 0 || y < 0 || x >= vw() || y >= vh()) {
      try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) { el.scrollIntoView(); }
      follow(600);
      return 'wait';
    }
    var vv = window.visualViewport;
    var fx = vv ? (x - vv.offsetLeft) / vv.width : x / vw();
    var fy = vv ? (y - vv.offsetTop) / vv.height : y / vh();
    return 'tap:' + fx.toFixed(5) + ',' + fy.toFixed(5);
  }

  // ---------------------------------------------------------------- player fullscreen

  var catcher = null;

  function dropCatcher() {
    if (catcher && catcher.parentNode) catcher.parentNode.removeChild(catcher);
    catcher = null;
  }

  /**
   * Fullscreen the player element itself (the iframe or video) from this document, so nothing
   * inside a cross-origin player has to be found or clicked. The Fullscreen API only works from a
   * user gesture, which script injected by the app does not have: a transparent catcher is laid
   * over the page, the native side taps it, and the request is made from that tap's handler.
   *   ->  'tap:<xf>,<yf>' | 'none'
   */
  function fullscreenPlayer() {
    var el = findPlayer();
    if (!el) return 'none';
    dropCatcher();
    var c = catcher = document.createElement('div');
    c.setAttribute('aria-hidden', 'true');
    c.style.cssText = 'position:fixed;left:0;top:0;width:100vw;height:100vh;margin:0;padding:0;' +
      'border:0;background:transparent;z-index:2147483647;pointer-events:auto;';
    c.addEventListener('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      if (c === catcher) dropCatcher();
      var request = el.requestFullscreen || el.webkitRequestFullscreen || el.webkitEnterFullscreen;
      if (!request) return;
      try {
        var p = request.call(el);
        if (p && p.catch) p.catch(function () {});
      } catch (err) { /* refused: stays as it was */ }
    }, true);
    document.documentElement.appendChild(c);
    setTimeout(function () { if (c === catcher) dropCatcher(); }, 1500);
    return 'tap:0.50000,0.50000';
  }

  function setEnabled(value) {
    enabled = !!value;
    if (!enabled) {
      if (ring) ring.style.display = 'none';
      return 'off';
    }
    if (current && connected(current)) {
      placeRing();
    } else {
      var first = firstVisible(measure());
      if (first) { current = first.el; placeRing(); }   // show where we are, but do not steal focus
    }
    return 'on';
  }

  // ---------------------------------------------------------------- upkeep

  try {
    new MutationObserver(function () { dirty = true; }).observe(document.documentElement, {
      childList: true, subtree: true, attributes: true,
      attributeFilter: ['class', 'style', 'hidden', 'disabled', 'aria-hidden', 'href', 'tabindex', 'role']
    });
  } catch (e) { /* always rescan */ }

  window.addEventListener('scroll', function () { if (enabled && current) placeRing(); }, true);
  window.addEventListener('resize', function () { if (enabled && current) placeRing(); });
  document.addEventListener('fullscreenchange', function () { dirty = true; placeRing(); });
  document.addEventListener('webkitfullscreenchange', function () { dirty = true; placeRing(); });
  setInterval(function () { if (enabled && current && !following) placeRing(); }, 400);

  window.__tvnav = {
    setEnabled: setEnabled, move: move, activate: activate, media: media, hover: hover,
    corner: corner, fullscreenPlayer: fullscreenPlayer
  };
})();
