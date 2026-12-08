// The pointer and the keyboard on a trace: hover, the zoom key's crosshair
// and drag to zoom, a plain drag to pan, a click to list a bar's domains, the
// keyboard cursor, and the tip (#tip) that reads them out. The handlers call
// back into the <wr-chart> for its geometry (unitAt, spanOf, timeAt, ...) and
// its tip text (tipHtml), and change the state every chart shares; chart.js
// hands that state and its redraw over in install().

import {navigate, traces} from '../navigate.js';
import {PAD} from './draw.js';
import {fmtNum, plural, esc, fmtWhen, fmtHM, longView} from './format.js';

const MIN_DRAG_PX = 4;
const PAN_WAIT_MS = 10000;  // after a pan, hold the traces where they were dropped this long at most
// Cmd on Apple platforms (Ctrl-click there is a right click), Ctrl elsewhere.
// userAgentData says "macOS" (Chromium), navigator.platform "MacIntel" (Safari, Firefox).
const APPLE = /mac|iphone|ipad/i.test((navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || '');
const isZoomKey = e => (APPLE ? e.metaKey : e.ctrlKey);
export const KEYS = 'ArrowLeft ArrowRight Home End Shift+ArrowLeft Shift+ArrowRight Enter ArrowDown ArrowUp Shift+ArrowDown Shift+ArrowUp Escape';

let shared = null;          // chart.js's state, shared by every chart and axis
let redrawAll = () => {};

/**
 * Where a pan by `raw` seconds (negative: earlier) takes `view`, as
 * {d, slide, lo, hi, zoomed, base}: `d` is the move in whole `panStep`s and
 * `slide` the unrounded move, both within [lo, hi]; `base` is the range after
 * the move. Unzoomed, the range itself moves and must stay within the
 * history (`coveredFrom`) and before now (`latest`). Zoomed, those bounds
 * hold for the window on screen, and the range moves only as far as it must
 * to keep holding the window, in whole steps.
 */
export function panShift(view, raw) {
  const b0 = view.baseFrom ?? view.from, b1 = view.baseTo ?? view.to;
  const zoomed = view.from > b0 || view.to < b1;
  const [f, t] = zoomed ? [view.from, view.to] : [b0, b1];
  const step = view.panStep || 60;
  // Whole steps, so a move to the start of the history keeps the range whole too.
  const lo = view.coveredFrom === null ? -Infinity : Math.ceil((Math.min(f, view.coveredFrom) - f) / step) * step;
  const hi = view.latest === null ? Infinity : Math.floor((Math.max(t, view.latest) - t) / step) * step;
  const clamp = x => Math.min(hi, Math.max(lo, x));
  const d = clamp(Math.round(raw / step) * step);
  let shift = d;
  if (zoomed) {
    const out = Math.min(0, f + d - b0) || Math.max(0, t + d - b1);
    shift = out < 0 ? Math.floor(out / step) * step : Math.ceil(out / step) * step;
  }
  return {d, slide: clamp(raw), lo, hi, zoomed, base: [b0 + shift, b1 + shift]};
}

/**
 * Slides every trace and the axis `px` CSS pixels sideways (0 puts them back).
 * A CSS transform, so the drag follows the pointer without redrawing; each
 * element's shadow root clips what slides out.
 */
function slide(px) {
  const t = px ? `translateX(${px}px)` : '';
  for (const el of [...shared.charts, ...shared.axes]) el.canvas.style.transform = t;
}

/** Puts a dropped pan's traces back: its view arrived, or never will. */
export function endPan() {
  if (shared.pending) clearTimeout(shared.pending.timer);
  shared.pending = null;
  slide(0);
}

/** True while a zoom or pan drag is under way (past a click's jitter). */
export const dragging = () => !!(shared.drag && shared.drag.moved);

/** Notes whether event `e` has the zoom key down, redrawing when that changes. */
function trackZoomKey(e) {
  const held = isZoomKey(e);
  if (held !== shared.zoomKey) { shared.zoomKey = held; redrawAll(); }
}

const tip = () => document.getElementById('tip');
/** Shows the tooltip above the pointer `at`, or, with `at.below`, under that y (the keyboard cursor's, so the focused trace and the axis reading stay visible). */
function showTip(at, html) {
  const el = tip();
  if (!el) return;
  el.innerHTML = html;
  el.style.display = 'block';
  el.style.left = Math.max(8, Math.min(at.clientX + 12, window.innerWidth - el.offsetWidth - 8)) + 'px';
  const top = at.below === undefined ? at.clientY - el.offsetHeight - 10
    : Math.min(at.below + 6, window.innerHeight - el.offsetHeight - 8);
  el.style.top = Math.max(8, top) + 'px';
}
function hideTip() { const el = tip(); if (el) el.style.display = 'none'; }

/**
 * Where a pan drag of `dx` pixels on `chart` leads, as {label, go, px}; `go`
 * is null when it leads nowhere, `px` is how far the traces slide meanwhile.
 * Dragging right shows earlier times. The window moves by the dragged time
 * in whole minutes (hours in a week, days in a month: `panStep`), never
 * past now nor further back than the history; the range
 * (`baseFrom`..`baseTo`) follows only as far as it must to hold it (see
 * `panShift`).
 */
function panTo(chart, dx) {
  const {pw, view} = chart.geom;
  const span = view.to - view.from;
  const s = panShift(view, -dx / pw * span);
  // The traces follow the pointer exactly; only the new range is whole steps.
  const px = -s.slide / span * pw;
  const label = fmtWhen(view.zone, view.from + s.d, span);
  if (s.d === 0) {
    const edge = dx > 0 && s.lo === 0 ? 'Start of the history' : dx < 0 && s.hi === 0 ? 'Already up to now' : label;
    return {label: edge, go: null, px};
  }
  const q = `${view.panBase}base=${s.base[0]}-${s.base[1]}` + (s.zoomed ? `&from=${view.from + s.d}&to=${view.to + s.d}` : '');
  return {label, go: () => navigate(q), px};
}

/** Hover, drag to zoom or pan, and click on `chart`'s canvas. */
export function bindPointer(chart) {
  const cv = chart.canvas;
  // Measured on the host, not the canvas: a pan slides the canvas under the pointer.
  const local = e => e.clientX - chart.getBoundingClientRect().left;
  const inPlot = px => chart.geom && px >= PAD.l && px <= PAD.l + chart.geom.pw;

  cv.addEventListener('pointerdown', e => {
    const px = local(e);
    if (e.button !== 0 || !inPlot(px)) return;
    cv.setPointerCapture(e.pointerId);
    shared.cursor = null;
    if (shared.pending) endPan();
    const mode = isZoomKey(e) ? 'zoom' : 'pan';
    shared.drag = {chart, x0: px, x1: px, t0: chart.timeAt(px), t1: chart.timeAt(px), moved: false, mode};
    redrawAll();
  });
  cv.addEventListener('pointermove', e => {
    if (!chart.geom) return;
    trackZoomKey(e);
    const px = local(e);
    const d = shared.drag;
    if (d && d.chart === chart) {
      d.t1 = chart.timeAt(px);
      d.x1 = px;
      d.moved = d.moved || Math.abs(px - d.x0) > MIN_DRAG_PX;
      if (d.mode === 'pan' && d.moved) {
        const to = panTo(chart, px - d.x0);
        slide(to.px);
        showTip(e, `<span class="tip-when">${esc(to.label)}</span>`);
      } else hideTip();
      redrawAll();
      return;
    }
    if (!inPlot(px)) { leave(); return; }
    const u = chart.unitAt(px);
    shared.cursor = null;
    shared.hover = chart.spanOf(u);
    showTip(e, chart.tipHtml(u, u, 'Click for its domains'));
    redrawAll();
  });
  cv.addEventListener('pointerup', () => {
    const d = shared.drag;
    if (!d || d.chart !== chart) return;
    shared.drag = null;
    if (!d.moved) { redrawAll(); pick(chart, d.x0); return; }
    if (d.mode === 'pan') {
      const {go} = panTo(chart, d.x1 - d.x0);
      shared.hover = null; hideTip(); redrawAll();
      if (!go) { slide(0); return; }
      // Hold the traces where they were dropped until the new view replaces them.
      const {view} = chart.geom;
      shared.pending = {from: view.from, to: view.to, timer: setTimeout(endPan, PAN_WAIT_MS)};
      go();
      return;
    }
    const {view, edges} = chart.geom;
    const lo = Math.min(d.t0, d.t1), hi = Math.max(d.t0, d.t1);
    // Out to whole bars: a month's local days, else whole buckets.
    const f = edges ? chart.barT(chart.barAt(lo)) : Math.floor(lo / view.bucket) * view.bucket;
    const t = edges ? chart.barT(chart.barAt(hi) + 1) : Math.ceil(hi / view.bucket) * view.bucket;
    shared.hover = null; hideTip();
    navigate(`${view.zoomBase}from=${f}&to=${t}`);
  });
  cv.addEventListener('pointercancel', () => { shared.drag = null; slide(0); hideTip(); redrawAll(); });
  cv.addEventListener('pointerleave', () => { if (!shared.drag) leave(); });
}

/** The keyboard cursor on a focused `chart`. */
export function bindKeys(chart) {
  chart.addEventListener('keydown', e => onKey(chart, e));
  chart.addEventListener('blur', () => { if (shared.cursor && shared.cursor.chart === chart) clearCursor(); });
}

function onKey(chart, e) {
  if (!chart.geom || e.metaKey || e.ctrlKey || e.altKey) return;
  const c = shared.cursor && shared.cursor.chart === chart ? shared.cursor : null;
  const last = chart.geom.units - 1;
  let u;
  switch (e.key) {
    case 'ArrowLeft': u = c ? c.u - 1 : last; break;
    case 'ArrowRight': u = c ? c.u + 1 : 0; break;
    case 'Home': u = 0; break;
    case 'End': u = last; break;
    case 'Enter':
      if (!c) return;
      e.preventDefault(); e.stopPropagation();
      activate(chart, c);
      return;
    case 'ArrowDown':
      if (e.shiftKey ? !openDomains(chart, c) : !moveTrace(chart, c, 1)) return;
      e.preventDefault(); e.stopPropagation();
      return;
    case 'ArrowUp':
      if (e.shiftKey ? !closeDomains(chart) : !moveTrace(chart, c, -1)) return;
      e.preventDefault(); e.stopPropagation();
      return;
    case 'Escape':
      // Without a cursor, Escape is the page's: collapse the open domains.
      if (!c) return;
      e.preventDefault(); e.stopPropagation();
      clearCursor();
      return;
    default: return;
  }
  // Arrows here move the cursor; they must not reach the page's previous/next day keys.
  e.preventDefault(); e.stopPropagation();
  u = Math.min(last, Math.max(0, u));
  const anchor = e.shiftKey ? (c ? (c.anchor ?? c.u) : u) : null;
  moveCursor(chart, u, anchor);
}

/** Puts the keyboard cursor on unit `u` of `chart`, a range from `anchor` unless it is null, and reads it out. */
function moveCursor(chart, u, anchor) {
  const {view} = chart.geom;
  shared.cursor = {chart, u, anchor};
  shared.hover = chart.spanOf(u);
  const ranged = anchor !== null;
  const a = ranged ? Math.min(anchor, u) : u, b = ranged ? Math.max(anchor, u) : u;
  const {t0, t1} = chart.spanOf(a, b);
  const s = chart.sumOf(a, b);
  const rect = chart.getBoundingClientRect();
  showTip({clientX: rect.left + chart.unitCenter(u), below: rect.bottom},
          chart.tipHtml(a, b, ranged ? 'Enter to zoom in · Shift+↓ for its domains' : 'Enter or Shift+↓ for its domains · Shift+←/→ select a range'));
  const picks = chart.picksIn(t0, t1).map(p => `. Pick: ${p.label}`).join('');
  const unusual = chart.unusualIn(t0, t1).map(u => `. ${u.label}`).join('')
    + (chart.quietIn(t0, t1) ? `. ${chart.quietIn(t0, t1)}` : '')
    + chart.retriesIn(t0, t1).map(r => `. ${r.label}`).join('');
  const busiest = chart.busiestText(s);
  chart.live.textContent = `${fmtHM(view.zone, t0, t1 - t0, longView(view))} · ${plural(s.total, 'lookup')}, ${fmtNum(s.blocked)} blocked`
    + (busiest ? ` · ${busiest}` : '') + picks + unusual + (ranged ? '. Enter to zoom in.' : '');
  redrawAll();
}

function clearCursor() {
  shared.cursor = null;
  leave();
}

/** Enter: zoom to the cursor's range, the way a drag does, or open the unit's domains, the way a click does. */
function activate(chart, c) {
  const {view} = chart.geom;
  const ranged = c.anchor !== null;
  const {t0, t1} = chart.spanOf(ranged ? c.anchor : c.u, c.u);
  shared.cursor = null; shared.hover = null; hideTip();
  if (ranged) { navigate(`${view.zoomBase}from=${t0}&to=${t1}`); return; }
  const key = chart.getAttribute('data-device');
  if (key) navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
  else redrawAll();
}

/**
 * Up/Down: focus the trace above (`step` -1) or below (1), taking the
 * cursor `c` along to the same bar or range. False at the first or last trace.
 */
function moveTrace(chart, c, step) {
  const all = traces();
  const next = all[all.indexOf(chart) + step];
  if (!next) return false;
  next.focus();  // this one's blur drops the cursor
  if (c && next.geom) {
    const last = next.geom.units - 1;
    moveCursor(next, Math.min(c.u, last), c.anchor === null ? null : Math.min(c.anchor, last));
  }
  return true;
}

/**
 * Shift+Down: open this device's domains for the cursor's bar or range, or, with
 * no cursor, its Domains toggle (the whole window) unless already open.
 * False when there is nothing to do, so the key keeps its default.
 */
function openDomains(chart, c) {
  const key = chart.getAttribute('data-device');
  if (!key || !chart.geom) return false;
  if (c) {
    const {view} = chart.geom;
    const {t0, t1} = chart.spanOf(c.anchor ?? c.u, c.u);
    shared.cursor = null; shared.hover = null; hideTip();
    navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
    return true;
  }
  const row = chart.closest('.row');
  const toggle = row && row.querySelector('a.toggle');
  if (!toggle || row.classList.contains('open')) return false;
  toggle.click();
  return true;
}

/** Shift+Up: close this device's open domains, the way its Domains toggle does. False when they are not open. */
function closeDomains(chart) {
  const row = chart.closest('.row');
  const toggle = row && row.querySelector('a.toggle');
  if (!toggle || !row.classList.contains('open')) return false;
  shared.cursor = null; shared.hover = null; hideTip();
  toggle.click();
  return true;
}

function leave() { shared.hover = null; hideTip(); redrawAll(); }

/** Open `chart`'s device's domains for the unit (bar or column) at plot x `px`. */
function pick(chart, px) {
  const key = chart.getAttribute('data-device');
  if (!key || !chart.geom) return;
  const {view} = chart.geom;
  const {t0, t1} = chart.spanOf(chart.unitAt(px));
  hideTip();
  navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
}

/**
 * Takes the charts' shared state and their redraw, then listens on the page:
 * Escape cancels a drag, the zoom key shows the crosshair while held.
 */
export function install(state, redraw) {
  shared = state;
  redrawAll = redraw;
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && shared.drag) { shared.drag = null; slide(0); hideTip(); redrawAll(); e.stopImmediatePropagation(); }
  }, true);
  window.addEventListener('keydown', trackZoomKey);
  window.addEventListener('keyup', trackZoomKey);
  window.addEventListener('blur', () => { if (shared.zoomKey) { shared.zoomKey = false; redrawAll(); } });
}
