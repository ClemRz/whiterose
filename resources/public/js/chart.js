// <wr-chart data-blocked="0,2,.." data-allowed="3,0,.." data-other="0,0,.." data-peak="12"
//           data-picks="unixSeconds|kind|label;..." data-unusual="from|to|label;..."
//           data-retries="from|to|label;...">:
// one device's trace, a row of bars stacked by verdict (blocked at the
// baseline, so the blocked share reads against a common base from bar to bar),
// with red-pen picks marking events and a red-pen underline under the hours
// the device was busy when it is usually quiet (drawn at their true times,
// whatever the bar width, below the baseline so it never hides a bar), a
// dashed red-pen underline there under the minutes it kept asking again
// (data-retries="from|to|label;...": answers probably not reaching it), and a
// faint wash behind the bars over the hours it is usually quiet
// (data-quiet="from|to|label;...", sent only while bars are under a day). <wr-axis> draws the one time axis shared
// by every row; the rows keep only its grid hairlines and their y maximum.
//
// The time axis comes from the enclosing #view: data-from, data-to,
// data-bucket (seconds per bar), data-ticks (JSON [{at, label}] computed by
// the server in the configured zone), data-zone, data-covered-from/until.
// A month's bars are its local days: data-edges lists their bounds (epoch
// seconds, bars + 1 of them), so a daylight-saving day is a 23- or 25-hour
// bar, drawn that wide, and selections and zooms snap to its midnights.
// The canvas lives in a shadow root, so Datastar morphing #view never
// touches it; attribute changes trigger a redraw. Colours are the page's
// tokens (--ink, --rule, --allowed, --pen, ...), read once per frame.
//
// When bars would be narrower than MIN_COL_DEVICE_PX device pixels (a 24 h
// view of one-minute bars on a phone), adjacent bars share one column of k
// bars, drawn on whole device pixels. Overlapping sub-pixel bars would
// otherwise paint each bar's allowed segment over its neighbour's blocked one
// and hide the blocked share. A column stands as tall as its busiest bar, so
// the y axis stays per bar (per minute) at every width; its segments split
// that height in proportion to the column's summed blocked / allowed / other,
// so the blocked share stays honest. Hover, click and the keyboard cursor work
// on these columns ("units": one bar, or one column of k bars).
//
// Interaction, shared by every chart: hovering shows the same instant on all
// charts; holding the zoom key (Cmd on a Mac, Ctrl elsewhere) shows the
// crosshair, and dragging with it selects a range and zooms all charts to it
// (a navigation, so Back undoes it); a plain drag moves in time instead, like
// grabbing the trace: every trace and the axis follow the pointer, and the
// window on screen moves by the dragged time, never past now nor before the
// history; the range around it (the day, or the day-long `base` dragged off
// the calendar) moves with it, across midnight if need be, only as far as it
// must to hold a zoom, so Zoom out and Reset zoom keep the move; a click on a bar opens that device's domains for that bar.
// From the keyboard, a focused chart takes
// Left/Right/Home/End to move a cursor, Shift to extend a range, Enter to zoom
// to the range (or open the bar's domains), Up/Down to move to the trace
// above or below (the cursor follows, at the same time), Shift+Down to open its device's
// domains (for the cursor's bar or range, else the whole window), Shift+Up to close them and
// Escape to drop the cursor.

import {navigate, traces} from './navigate.js';

// The plot fills the element's width; the top PAD.t pixels are headroom for
// picks and the y maximum, the bottom PAD.b the baseline and, UNDERLINE_GAP_PX under
// it, the unusual-hours and retry-burst underlines (UNDERLINE_PX). <wr-axis> uses the same left/right padding, so its
// ticks line up with every row.
const UNDERLINE_PX = 2;
const UNDERLINE_GAP_PX = 2;  // paper between the baseline and the underlines, so they read as marks
const PAD = {l: 0, r: 0, t: 14, b: 1 + UNDERLINE_GAP_PX + UNDERLINE_PX};
const DASH_PX = [3, 2];    // the retry-burst underline: 3 px of pen, 2 px of gap
const MIN_DRAG_PX = 4;
const PAN_WAIT_MS = 10000;  // after a pan, hold the traces where they were dropped this long at most
const MIN_COL_DEVICE_PX = 2;   // narrower bars share columns at least this wide
const HATCH_PX = 5;        // spacing of the not-fetched hatch, CSS pixels
const MONO = '"JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, monospace';
const SEGMENTS = [
  {key: 'blocked', label: 'blocked', color: 'blocked'},
  {key: 'allowed', label: 'allowed', color: 'allowed'},
  {key: 'other', label: 'other', color: 'other'},
];
// Cmd on Apple platforms (Ctrl-click there is a right click), Ctrl elsewhere.
// userAgentData says "macOS" (Chromium), navigator.platform "MacIntel" (Safari, Firefox).
const APPLE = /mac|iphone|ipad/i.test((navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || '');
const isZoomKey = e => (APPLE ? e.metaKey : e.ctrlKey);
const KEYS = 'ArrowLeft ArrowRight Home End Shift+ArrowLeft Shift+ArrowRight Enter ArrowDown ArrowUp Shift+ArrowDown Shift+ArrowUp Escape';

const shared = {
  charts: new Set(),
  axes: new Set(),
  hover: null,          // {t0, t1}: the unit under the pointer or keyboard cursor, or null
  drag: null,           // {chart, x0, x1, t0, t1, moved, mode}; mode: 'zoom' | 'pan'
  zoomKey: false,       // the zoom key (Cmd / Ctrl) is held
  pending: null,        // {from, to, timer}: a pan dropped, its view not yet arrived
  cursor: null,         // keyboard cursor {chart, u, anchor}; anchor is a unit index or null
  sharedScale: false,
  frame: 0,
  palette: null,
};

/** The time window from a dataset (#view's, or a <wr-axis>'s own). */
function windowFrom(d, base = {}) {
  const num = (v, dflt) => (v === undefined || v === '' ? dflt : Number(v));
  let ticks = base.ticks || [];
  if (d.ticks) {
    try { ticks = JSON.parse(d.ticks); } catch (e) { if (!(e instanceof SyntaxError)) throw e; }
  }
  return {
    from: num(d.from, base.from), to: num(d.to, base.to), bucket: num(d.bucket, base.bucket),
    zone: d.zone || base.zone, ticks,
    zoomBase: d.zoomBase || base.zoomBase || '?', pickBase: d.pickBase || base.pickBase || '?',
    selFrom: num(d.selFrom, base.selFrom ?? null), selTo: num(d.selTo, base.selTo ?? null),
    coveredFrom: num(d.coveredFrom, base.coveredFrom ?? null),
    coveredUntil: num(d.coveredUntil, base.coveredUntil ?? null),
    latest: num(d.latest, base.latest ?? null),
    baseFrom: num(d.baseFrom, base.baseFrom ?? null), baseTo: num(d.baseTo, base.baseTo ?? null),
    panBase: d.panBase || base.panBase || '?',
    panStep: num(d.panStep, base.panStep ?? 60),
    edges: d.edges ? d.edges.split(',').map(Number) : (base.edges ?? null),
  };
}

const viewData = () => {
  const v = document.getElementById('view');
  return v ? windowFrom(v.dataset) : null;
};

// Colours come from the page's tokens, read once per frame (so a theme change
// is picked up on the next redraw). The fallbacks are DESIGN.md's light values.
const TOKENS = {
  ground: ['--ground', '#f1f2ef'],
  ink: ['--ink', '#161a1f'],
  ink3: ['--ink-3', '#5f646b'],
  rule: ['--rule', '#d3d6d0'],
  ruleStrong: ['--rule-strong', '#80858b'],
  allowed: ['--allowed', '#2b5fa8'],
  blocked: ['--blocked', '#c06a12'],
  other: ['--other', '#868a8f'],
  nodata: ['--nodata', '#c9ccc6'],
  pen: ['--pen', '#c0262d'],
  quiet: ['--quiet', 'rgba(22, 26, 31, .05)'],
  focus: ['--focus', '#2b5fa8'],
};
function readPalette() {
  const cs = getComputedStyle(document.documentElement);
  const out = {};
  for (const [k, [name, fallback]] of Object.entries(TOKENS)) out[k] = cs.getPropertyValue(name).trim() || fallback;
  return out;
}

const fmtNum = n => n.toLocaleString();
const plural = (n, word) => `${fmtNum(n)} ${word}${n === 1 ? '' : 's'}`;
const esc = s => String(s).replace(/[&<>"]/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;'})[c]);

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

/** data-picks: "unixSeconds|kind|label;..." (whiterose.trace-marks) → [{t, kind, label}], sorted by time. */
export function parsePicks(raw) {
  if (!raw) return [];
  return raw.split(';').map(entry => {
    const [t, kind, ...rest] = entry.split('|');
    return {t: Number(t), kind: (kind || '').trim(), label: rest.join('|').trim()};
  }).filter(p => Number.isFinite(p.t) && p.label).sort((a, b) => a.t - b.t);
}

/** data-unusual, data-quiet, data-retries: "from|to|label;..." (whiterose.trace-marks)
 *  → [{t0, t1, label}], sorted by time. */
export function parseSpans(raw) {
  if (!raw) return [];
  return raw.split(';').map(entry => {
    const [t0, t1, ...rest] = entry.split('|');
    return {t0: Number(t0), t1: Number(t1), label: rest.join('|').trim()};
  }).filter(u => Number.isFinite(u.t0) && Number.isFinite(u.t1) && u.t1 > u.t0 && u.label).sort((a, b) => a.t0 - b.t0);
}

/** `text` cut to fit `width` with "…": [text, its width]. A trailing
 *  " · HH:MM" (or " · Dec 2 HH:MM") is kept whole, so a cut label still says when. */
function truncate(g, text, width) {
  const m = text.match(/^(.*?)( · (?:\S+ \d{1,2} )?\d{1,2}:\d{2})$/);
  const head = m ? m[1] : text, tail = m ? m[2] : '';
  let lo = 0, hi = head.length;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (g.measureText(head.slice(0, mid).trimEnd() + '…' + tail).width <= width) lo = mid; else hi = mid - 1;
  }
  let out = lo ? head.slice(0, lo).trimEnd() + '…' + tail : '…' + tail;
  if (g.measureText(out).width > width) out = tail.replace(/^ · /, '');
  return [out, g.measureText(out).width];
}

/** A round axis maximum >= v whose midpoint is a whole number of lookups. */
function niceMax(v) {
  if (v <= 1) return 1;
  if (v < 10) return 2 * Math.ceil(v / 2);
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of p >= 100 ? [1, 2, 2.5, 5, 10] : [1, 2, 5, 10]) if (m * p >= v) return m * p;
  return 10 * p;
}

/**
 * Bars grouped k at a time, one entry per column: the summed {blocked,
 * allowed, other, counts}, and `busiest`, the largest single bar in the
 * column (the column's drawn height). With k = 1, busiest is the bar itself.
 */
function aggregate(series, counts, k) {
  const n = counts.length, units = Math.ceil(n / k);
  const out = {blocked: new Array(units).fill(0), allowed: new Array(units).fill(0),
               other: new Array(units).fill(0), counts: new Array(units).fill(0),
               busiest: new Array(units).fill(0)};
  for (const {key} of SEGMENTS) {
    const src = series[key], dst = out[key];
    for (let i = 0; i < n; i++) dst[Math.floor(i / k)] += src[i] || 0;
  }
  for (let i = 0; i < n; i++) {
    const u = Math.floor(i / k);
    out.counts[u] += counts[i];
    if (counts[i] > out.busiest[u]) out.busiest[u] = counts[i];
  }
  return out;
}

const visible = set => [...set].filter(c => c.isConnected && c.offsetParent !== null);

export function redrawAll() {
  cancelAnimationFrame(shared.frame);
  shared.frame = requestAnimationFrame(() => {
    const view = viewData();
    if (shared.pending && (!view || view.from !== shared.pending.from || view.to !== shared.pending.to)) endPan();
    shared.palette = readPalette();
    const axes = visible(shared.axes);
    if (!view) { axes.forEach(a => a.draw(null)); return; }
    const charts = visible(shared.charts);
    charts.forEach(c => c.layout(view));
    // The axis maximum is the busiest single bar, the same at every width.
    const peak = Math.max(1, ...charts.map(c => c.colPeak));
    charts.forEach(c => c.draw(view, peak));
    axes.forEach(a => a.draw(view));
  });
}

export function setSharedScale(on) {
  shared.sharedScale = on;
  redrawAll();
}

let timeFormats = {};
function formats(zone) {
  if (!timeFormats[zone]) {
    timeFormats = {
      [zone]: {
        dt: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        hm: new Intl.DateTimeFormat(undefined, {timeZone: zone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        whm: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        day: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', month: 'short', day: 'numeric'}),
      },
    };
  }
  return timeFormats[zone];
}
const DAY = 86400;
const dateOf = t => new Date(t * 1000);
/** "Mon, Nov 30", or "Mon, Nov 30 – Wed, Dec 2", when [t, t + span) is whole local days; else null. */
function fmtDays(f, t, span) {
  if (span < DAY - 3600 || f.hm.format(dateOf(t)) !== '00:00' || f.hm.format(dateOf(t + span)) !== '00:00') return null;
  return span <= DAY + 3600 ? f.day.format(dateOf(t)) : `${f.day.format(dateOf(t))} – ${f.day.format(dateOf(t + span - 1))}`;
}
function fmtWhen(zone, t, span) {
  const f = formats(zone);
  const days = fmtDays(f, t, span);
  if (days) return days;
  const start = f.dt.format(dateOf(t));
  if (span <= 60) return start;
  return span > DAY ? `${start} – ${f.dt.format(dateOf(t + span))}` : `${start}–${f.hm.format(dateOf(t + span))}`;
}
/** The time of [t, t + span) on the axis and for screen readers; `dated` (a view longer than a day) adds the weekday. */
function fmtHM(zone, t, span, dated = false) {
  const f = formats(zone);
  const days = fmtDays(f, t, span);
  if (days) return days;
  const start = (dated ? f.whm : f.hm).format(dateOf(t));
  return span <= 60 ? start : `${start}–${f.hm.format(dateOf(t + span))}`;
}
/** Whether `view` spans more than a day (25 hours, a daylight-saving day). */
const longView = view => view.to - view.from > DAY + 3600;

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
function endPan() {
  if (shared.pending) clearTimeout(shared.pending.timer);
  shared.pending = null;
  slide(0);
}

/** True while a zoom or pan drag is under way (past a click's jitter). */
const dragging = () => !!(shared.drag && shared.drag.moved);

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

// Crisp hairlines: one device pixel, drawn in device space (the caller has
// reset the transform). `v` is a CSS-pixel coordinate.
const hair = (v, dpr) => Math.round(v * dpr) + 0.5;

/** The not-fetched hatch: thin diagonals, one pattern per colour and pixel ratio. */
let hatchCache = {key: '', pattern: null};
function hatch(g, color, dpr) {
  const key = `${color}@${dpr}`;
  if (hatchCache.key !== key) {
    const s = Math.max(4, Math.round(HATCH_PX * dpr));
    const c = document.createElement('canvas');
    c.width = c.height = s;
    const h = c.getContext('2d');
    h.strokeStyle = color; h.lineWidth = Math.max(1, Math.round(dpr * 0.75));
    h.beginPath();
    // One diagonal per tile, plus its wrap-around corners, so tiles join seamlessly.
    h.moveTo(-1, s + 1); h.lineTo(s + 1, -1);
    h.moveTo(-1, 1); h.lineTo(1, -1);
    h.moveTo(s - 1, s + 1); h.lineTo(s + 1, s - 1);
    h.stroke();
    hatchCache = {key, pattern: g.createPattern(c, 'repeat')};
  }
  return hatchCache.pattern;
}

/**
 * Tick labels, clamped inside [left, right] and thinned so none touch. Date
 * labels (the day boundary, e.g. "Wed, Dec 2") are placed first, so a narrow
 * axis keeps the date and drops the clock times beside it; the rest fill in
 * left to right wherever they fit. Returned left to right.
 */
function placeTicks(g, ticks, x, left, right) {
  const isDate = label => !/^\d{1,2}:\d{2}$/.test(label);
  const candidates = [];
  for (const {at, label} of ticks) {
    const tx = x(at);
    if (tx < left - 0.5 || tx > right + 0.5) continue;
    const half = g.measureText(label).width / 2;
    const cx = Math.min(Math.max(tx, left + half), right - half);
    candidates.push({tx, cx, half, label, date: isDate(label)});
  }
  const out = [];
  const fits = c => out.every(o => Math.abs(c.cx - o.cx) >= c.half + o.half + 10);
  for (const c of [...candidates.filter(c => c.date), ...candidates.filter(c => !c.date)]) {
    if (fits(c)) out.push(c);
  }
  return out.sort((a, b) => a.cx - b.cx).map(({tx, cx, label}) => ({tx, cx, label}));
}

// Constructable stylesheets: the CSP (style-src 'self') blocks inline <style>.
const chartSheet = new CSSStyleSheet();
chartSheet.replaceSync([
  ':host{display:block;position:relative;height:80px;overflow:hidden}',
  '@media (max-width:720px){:host{height:64px}}',
  ':host(:focus){outline:none}',
  ':host(:focus-visible){outline:1px solid var(--focus,currentColor);outline-offset:1px}',
  'canvas{display:block;width:100%;height:100%;cursor:default;touch-action:pan-y;user-select:none}',
  'canvas.zoom{cursor:crosshair}',
  'canvas.pan{cursor:grabbing}',
  '.live{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%);white-space:nowrap}',
].join(''));
const axisSheet = new CSSStyleSheet();
axisSheet.replaceSync([
  ':host{display:block;height:22px;overflow:hidden}',
  'canvas{display:block;width:100%;height:100%}',
].join(''));

class WrChart extends HTMLElement {
  // role and tabindex are watched because morphing #view resets them to the server's markup.
  static observedAttributes = ['data-blocked', 'data-allowed', 'data-other', 'data-peak', 'data-picks', 'data-unusual', 'data-quiet', 'data-retries', 'role', 'tabindex'];

  constructor() {
    super();
    const root = this.attachShadow({mode: 'open'});
    root.adoptedStyleSheets = [chartSheet];
    this.canvas = document.createElement('canvas');
    this.live = document.createElement('div');
    this.live.className = 'live';
    this.live.setAttribute('aria-live', 'polite');
    this.live.setAttribute('aria-atomic', 'true');
    root.append(this.canvas, this.live);
    this.series = {blocked: [], allowed: [], other: []};
    this.counts = [];
    this.peak = 0;
    this.picks = [];
    this.unusual = [];
    this.quiet = [];
    this.retries = [];
    this.cols = null;
    this.colPeak = 0;
    this.geom = null;
    this.bindPointer();
    this.bindKeys();
  }

  connectedCallback() { shared.charts.add(this); this.ensureA11y(); this.readData(); redrawAll(); }
  disconnectedCallback() {
    shared.charts.delete(this);
    if (shared.cursor && shared.cursor.chart === this) shared.cursor = null;
  }
  attributeChangedCallback(name) {
    if (name === 'role' || name === 'tabindex') { this.ensureA11y(); return; }
    this.readData(); redrawAll();
  }

  /** Focusable, and a group (not an img, whose children are hidden) so the live region is heard. */
  ensureA11y() {
    if (this.getAttribute('tabindex') !== '0') this.setAttribute('tabindex', '0');
    if (this.getAttribute('role') !== 'group') this.setAttribute('role', 'group');
    if (!this.hasAttribute('aria-roledescription')) this.setAttribute('aria-roledescription', 'chart');
    if (!this.hasAttribute('aria-keyshortcuts')) this.setAttribute('aria-keyshortcuts', KEYS);
  }

  readData() {
    const read = name => {
      const raw = this.getAttribute(name) || '';
      return raw ? raw.split(',').map(Number) : [];
    };
    this.series = {blocked: read('data-blocked'), allowed: read('data-allowed'), other: read('data-other')};
    this.counts = this.series.allowed.map((a, i) => a + (this.series.blocked[i] || 0) + (this.series.other[i] || 0));
    this.peak = Number(this.getAttribute('data-peak') || 0);
    this.picks = parsePicks(this.getAttribute('data-picks'));
    this.unusual = parseSpans(this.getAttribute('data-unusual'));
    this.quiet = parseSpans(this.getAttribute('data-quiet'));
    this.retries = parseSpans(this.getAttribute('data-retries'));
  }

  /** Plot geometry and the drawn units (bars, or columns of k bars) for `view`. */
  layout(view) {
    const dpr = window.devicePixelRatio || 1;
    const w = this.canvas.clientWidth, h = this.canvas.clientHeight;
    if (!w || !h) { this.geom = null; this.colPeak = 0; return; }
    const pw = w - PAD.l - PAD.r, ph = h - PAD.t - PAD.b;
    const n = this.counts.length || 1, bw = pw / n;
    // A month's days are few: never shared, each drawn between its midnights.
    const edges = view.edges && view.edges.length === n + 1 ? view.edges : null;
    const k = edges ? 1 : Math.max(1, Math.ceil(MIN_COL_DEVICE_PX / (bw * dpr)));
    this.cols = k === 1 ? {...this.series, counts: this.counts, busiest: this.counts}
      : aggregate(this.series, this.counts, k);
    // The busiest bar does not depend on k, so the y maximum is the same at every width.
    this.colPeak = this.counts.length ? Math.max(...this.counts) : this.peak;
    this.geom = {dpr, w, h, pw, ph, n, bw, k, units: Math.max(1, Math.ceil(n / k)), view, edges};
  }

  /** The start of bar i (0..n; n is the end of the last), in epoch seconds. */
  barT(i) {
    const {n, view, edges} = this.geom;
    return edges ? edges[Math.min(n, i)] : Math.min(view.to, view.from + i * view.bucket);
  }

  /** The left edge of bar i (0..n), in CSS pixels. */
  barX(i) {
    const {n, bw, pw, view, edges} = this.geom;
    return edges ? PAD.l + ((edges[Math.min(n, i)] - view.from) / (view.to - view.from)) * pw
      : PAD.l + Math.min(n, i) * bw;
  }

  /** The bar holding time `t`. */
  barAt(t) {
    const {n, view, edges} = this.geom;
    let i;
    if (edges) { i = 0; while (i < n - 1 && edges[i + 1] <= t) i++; }
    else i = Math.floor((t - view.from) / view.bucket);
    return Math.min(n - 1, Math.max(0, i));
  }

  /** [t0, t1) of units u0..u1 (inclusive). */
  spanOf(u0, u1 = u0) {
    const {k} = this.geom;
    return {t0: this.barT(Math.min(u0, u1) * k), t1: this.barT((Math.max(u0, u1) + 1) * k)};
  }

  unitAt(px) {
    const {pw, n, k, units, edges} = this.geom;
    if (edges) return this.barAt(this.timeAt(px));
    return Math.min(units - 1, Math.max(0, Math.floor(((px - PAD.l) / pw) * n / k)));
  }

  unitCenter(u) {
    const {k} = this.geom;
    return (this.barX(u * k) + this.barX((u + 1) * k)) / 2;
  }

  /** Summed counts of units u0..u1 (inclusive), their busiest bar, and how many bars they span. */
  sumOf(u0, u1 = u0) {
    const s = {blocked: 0, allowed: 0, other: 0, total: 0, busiest: 0};
    const a = Math.min(u0, u1), b = Math.max(u0, u1);
    for (let u = a; u <= b; u++) {
      for (const {key} of SEGMENTS) s[key] += this.cols[key][u] || 0;
      s.busiest = Math.max(s.busiest, this.cols.busiest[u] || 0);
    }
    s.total = s.blocked + s.allowed + s.other;
    s.bars = Math.min(this.geom.n, (b + 1) * this.geom.k) - a * this.geom.k;
    return s;
  }

  /** "busiest minute 165" (or hour, or day) for a span of several bars, or '' for one bar. */
  busiestText(s) {
    if (s.bars <= 1) return '';
    const {view: {bucket}, edges} = this.geom;
    const unit = edges ? 'day' : bucket === 60 ? 'minute' : bucket === 3600 ? 'hour' : 'bar';
    return `busiest ${unit} ${fmtNum(s.busiest)}`;
  }

  /** Picks whose time falls in [t0, t1). */
  picksIn(t0, t1) { return this.picks.filter(p => p.t >= t0 && p.t < t1); }

  /** Unusual-hours spans that overlap [t0, t1). */
  unusualIn(t0, t1) { return this.unusual.filter(u => u.t0 < t1 && u.t1 > t0); }

  /** Retry bursts that overlap [t0, t1). */
  retriesIn(t0, t1) { return this.retries.filter(r => r.t0 < t1 && r.t1 > t0); }

  /** "usually quiet …" for the quiet hours [t0, t1) overlaps, unless an unusual
   *  span there already says it; '' otherwise. */
  quietIn(t0, t1) {
    if (this.unusualIn(t0, t1).length) return '';
    return [...new Set(this.quiet.filter(q => q.t0 < t1 && q.t1 > t0).map(q => q.label))].join(', ');
  }

  tipHtml(u0, u1, hint) {
    const {view} = this.geom;
    const {t0, t1} = this.spanOf(u0, u1);
    const s = this.sumOf(u0, u1);
    const rows = [...SEGMENTS].reverse()
      .filter(seg => s[seg.key])
      .map(seg => `<br><i class="swatch ${seg.key}"></i> ${fmtNum(s[seg.key])} ${seg.label}`)
      .join('');
    const picks = this.picksIn(t0, t1).map(p => `<br><span class="tip-pick">${esc(p.label)}</span>`).join('');
    // A month's day can hold several: the first three, then how many more.
    const spans = this.unusualIn(t0, t1);
    const unusual = spans.slice(0, 3).map(u => `<br><span class="tip-pick">${esc(u.label)}</span>`).join('')
      + (spans.length > 3 ? `<br><span class="tip-pick">and ${spans.length - 3} more unusual</span>` : '');
    const bursts = this.retriesIn(t0, t1);
    const retries = bursts.slice(0, 3).map(r => `<br><span class="tip-pick">${esc(r.label)}</span>`).join('')
      + (bursts.length > 3 ? `<br><span class="tip-pick">and ${bursts.length - 3} more retry bursts</span>` : '');
    return `<span class="tip-when">${fmtWhen(view.zone, t0, t1 - t0)}</span>`
      + `<br><b>${fmtNum(s.total)}</b> lookup${s.total === 1 ? '' : 's'}${rows}`
      + (this.busiestText(s) ? `<br>${this.busiestText(s)}` : '') + picks + unusual + retries
      + (this.quietIn(t0, t1) ? `<br><span class="tip-hint">${esc(this.quietIn(t0, t1))}</span>` : '')
      + `<br><span class="tip-hint">${hint}</span>`;
  }

  draw(view, globalPeak) {
    if (!this.geom) return;
    const {dpr, w, h, pw, ph, n, bw, k, units} = this.geom;
    const pal = shared.palette || readPalette();
    if (this.canvas.width !== Math.round(w * dpr) || this.canvas.height !== Math.round(h * dpr)) {
      this.canvas.width = Math.round(w * dpr); this.canvas.height = Math.round(h * dpr);
    }
    const g = this.canvas.getContext('2d');
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.clearRect(0, 0, this.canvas.width, this.canvas.height);
    const span = view.to - view.from;
    const x = t => PAD.l + ((t - view.from) / span) * pw;
    const max = niceMax(shared.sharedScale ? globalPeak : this.colPeak);
    const base = PAD.t + ph;
    const W = this.canvas.width, H = this.canvas.height;

    // Usually quiet hours: a faint wash over the plot, under everything else.
    if (this.quiet.length) {
      g.fillStyle = pal.quiet;
      const top = Math.round(PAD.t * dpr), bottom = Math.round(base * dpr);
      for (const q of this.quiet) {
        if (q.t1 <= view.from || q.t0 >= view.to) continue;
        const a = Math.round(x(Math.max(q.t0, view.from)) * dpr), b = Math.round(x(Math.min(q.t1, view.to)) * dpr);
        if (b > a) g.fillRect(a, top, b - a, bottom - top);
      }
    }

    // Not-yet-fetched periods are hatched, so they never read as zero.
    const gaps = [];
    if (view.coveredFrom === null) gaps.push([PAD.l, PAD.l + pw]);
    else {
      if (view.coveredFrom > view.from) gaps.push([PAD.l, Math.min(PAD.l + pw, x(view.coveredFrom))]);
      if (view.coveredUntil < view.to) gaps.push([Math.max(PAD.l, x(view.coveredUntil)), PAD.l + pw]);
    }
    if (gaps.length) {
      g.fillStyle = hatch(g, pal.nodata, dpr);
      for (const [a, b] of gaps) {
        const l = Math.round(a * dpr), r = Math.round(b * dpr);
        if (r > l) g.fillRect(l, Math.round(PAD.t * dpr), r - l, Math.round(base * dpr) - Math.round(PAD.t * dpr));
      }
    }

    // The drum grid: a hairline at every axis tick, the full height of the row,
    // so the grid reads continuous down the page; a dashed hairline at the y maximum.
    g.lineWidth = 1;
    g.strokeStyle = pal.rule;
    g.beginPath();
    for (const {at} of view.ticks) {
      if (at <= view.from || at >= view.to) continue;
      const tx = hair(x(at), dpr);
      g.moveTo(tx, 0); g.lineTo(tx, H);
    }
    g.stroke();
    const ymax = hair(PAD.t, dpr);
    g.setLineDash([2 * dpr, 3 * dpr]);
    g.beginPath(); g.moveTo(Math.round(PAD.l * dpr), ymax); g.lineTo(Math.round((PAD.l + pw) * dpr), ymax); g.stroke();
    g.setLineDash([]);

    // Bars on whole device pixels. Each unit (one bar, or a column of k bars)
    // owns its pixels, so none paints over its neighbour. A unit stands as
    // tall as its busiest bar; its segments split that height by the unit's
    // summed counts (for one bar, exactly its counts). Segment edges are
    // rounded from the running total, so the stack's height stays true; a
    // non-zero segment keeps at least one device pixel. Wide bars get a gap.
    const colors = SEGMENTS.map(seg => pal[seg.color]);
    const baseD = Math.round(base * dpr), phd = ph * dpr;
    const edge = u => Math.round(this.barX(u * k) * dpr);
    const gapD = k === 1 ? Math.round((bw >= 8 ? 2 : bw >= 4 ? 1 : 0) * dpr) : 0;
    const {counts, busiest} = this.cols;
    const tops = new Array(units).fill(baseD);
    for (let u = 0; u < units; u++) {
      if (!counts[u]) continue;
      const scale = busiest[u] / counts[u];
      const left = edge(u), width = Math.max(1, edge(u + 1) - left - gapD);
      let sum = 0, top = baseD;
      for (let j = 0; j < SEGMENTS.length; j++) {
        const v = this.cols[SEGMENTS[j].key][u];
        if (!v) continue;
        sum += v;
        const next = Math.min(top - 1, Math.round(baseD - ((sum * scale) / max) * phd));
        g.fillStyle = colors[j];
        g.fillRect(left, next, width, top - next);
        top = next;
      }
      tops[u] = top;
    }
    const barTop = u => tops[u] / dpr;

    // Baseline, just under the bars.
    g.strokeStyle = pal.ruleStrong;
    g.beginPath(); g.moveTo(0, baseD + 0.5); g.lineTo(W, baseD + 0.5); g.stroke();

    // Unusual hours: a pen underline under the baseline, at their true
    // times (an hour is a sliver of a month's day bar, never under 2 px).
    if (this.unusual.length) {
      const ul = Math.max(1, Math.round(UNDERLINE_PX * dpr)), minW = Math.round(2 * dpr);
      g.fillStyle = pal.pen;
      for (const u of this.unusual) {
        if (u.t1 <= view.from || u.t0 >= view.to) continue;
        const a = Math.round(x(Math.max(u.t0, view.from)) * dpr);
        const b = Math.max(a + minW, Math.round(x(Math.min(u.t1, view.to)) * dpr));
        g.fillRect(Math.min(a, W - minW), H - ul, Math.min(b, W) - Math.min(a, W - minW), ul);
      }
    }

    // Retry bursts: a dashed pen underline in the same strip, at their true
    // times (never under one dash); over an unusual hour it clears the solid
    // line first, so the dashes still read as dashes.
    if (this.retries.length) {
      const ul = Math.max(1, Math.round(UNDERLINE_PX * dpr));
      const on = Math.round(DASH_PX[0] * dpr), off = Math.round(DASH_PX[1] * dpr);
      g.fillStyle = pal.pen;
      for (const r of this.retries) {
        if (r.t1 <= view.from || r.t0 >= view.to) continue;
        const a = Math.min(Math.round(x(Math.max(r.t0, view.from)) * dpr), W - on);
        const b = Math.min(W, Math.max(a + on, Math.round(x(Math.min(r.t1, view.to)) * dpr)));
        g.clearRect(a, H - ul, b - a, ul);
        for (let d = a; d < b; d += on + off) g.fillRect(d, H - ul, Math.min(on, b - d), ul);
      }
    }

    // The bar whose domains are listed, on every chart: an outline just outside it.
    if (view.selFrom !== null && view.selTo > view.from && view.selFrom < view.to) {
      const lw = Math.max(1, Math.round(dpr));
      const a = Math.round(Math.max(PAD.l, x(view.selFrom)) * dpr);
      const b = Math.max(a + 1, Math.round(Math.min(PAD.l + pw, x(view.selTo)) * dpr) - gapD);
      const top = Math.round(PAD.t * dpr);
      g.fillStyle = pal.focus;
      g.fillRect(a - lw, top - lw, lw, baseD - top + lw);
      g.fillRect(b, top - lw, lw, baseD - top + lw);
      g.fillRect(a - lw, top - lw, b - a + 2 * lw, lw);
    }

    // Drag or keyboard range: a faint ink wash with ink edges.
    const d = shared.drag;
    const mine = d && d.chart === this ? d.mode : null;
    this.canvas.classList.toggle('pan', mine === 'pan' && d.moved);
    this.canvas.classList.toggle('zoom', mine === 'zoom' || (!mine && shared.zoomKey));
    const range = d && d.moved && d.mode === 'zoom' ? {t0: Math.min(d.t0, d.t1), t1: Math.max(d.t0, d.t1)} : shared.cursor && shared.cursor.anchor !== null
      ? shared.cursor.chart.spanOf(shared.cursor.anchor, shared.cursor.u) : null;
    if (range) {
      const a = Math.round(x(range.t0) * dpr), b = Math.round(x(range.t1) * dpr);
      g.fillStyle = pal.ink; g.globalAlpha = 0.08;
      g.fillRect(a, 0, b - a, H);
      g.globalAlpha = 1;
      g.strokeStyle = pal.ink;
      g.beginPath();
      g.moveTo(a + 0.5, 0); g.lineTo(a + 0.5, H);
      g.moveTo(b - 0.5, 0); g.lineTo(b - 0.5, H);
      g.stroke();
    }
    if (!dragging() && shared.hover !== null) {
      const hx = hair(x((shared.hover.t0 + shared.hover.t1) / 2), dpr);
      g.strokeStyle = pal.ink;
      g.beginPath(); g.moveTo(hx, 0); g.lineTo(hx, H); g.stroke();
    }

    // Text in CSS pixels from here on.
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.textBaseline = 'alphabetic';
    const marks = this.drawPicks(g, pal, x, barTop);
    this.drawYMax(g, pal, fmtNum(max), marks);
  }

  /**
   * The y maximum, inside the headroom: top left, or top right when a pick's
   * tick or label would touch it on the left, or not at all when picks hold
   * both ends. Picks win: the label never overlaps their text or ticks.
   */
  drawYMax(g, pal, label, marks) {
    const {pw} = this.geom;
    g.font = `400 9.5px ${MONO}`;
    const tw = g.measureText(label).width;
    const PADX = 2, CLEAR = 4;
    const clear = l => {
      const r = l + tw;
      return marks.ticks.every(t => t < l - CLEAR || t > r + CLEAR)
        && marks.labels.every(o => o.y !== 0 || o.r < l - CLEAR || o.l > r + CLEAR);
    };
    const l = [PAD.l + PADX, PAD.l + pw - PADX - tw].find(clear);
    if (l === undefined) return;
    g.fillStyle = pal.ink3; g.textAlign = 'left';
    g.fillText(label, l, PAD.t - 3);
  }

  /**
   * Red-pen picks: a 1 px tick from the top of the plot down to the bar at
   * that time, capped, with its label wholly beside it (right of the tick, or
   * left when the right has no room), never across it. A label that would
   * touch another is tried on the other side, then dropped one line lower; a
   * label too long for either side is cut short with "…". Returns the tick
   * x positions and label boxes {l, r, y} drawn, in CSS pixels.
   */
  drawPicks(g, pal, x, barTop) {
    const {dpr, pw, view} = this.geom;
    const marks = {ticks: [], labels: []};
    const picks = this.picks.filter(p => p.t >= view.from && p.t < view.to);
    if (!picks.length) return marks;
    const left = PAD.l, right = PAD.l + pw;
    const LINE = 12, CAP = 3, GAP = 4, SEP = 6;
    g.font = `500 11px ${MONO}`;
    g.textAlign = 'left';
    const taken = marks.labels;
    for (const p of picks) {
      const u = this.geom.edges ? this.barAt(p.t)
        : Math.min(this.geom.units - 1, Math.max(0, Math.floor((p.t - view.from) / (this.geom.k * view.bucket))));
      const cx = this.unitCenter(u);
      const tx = Math.round(cx * dpr) + 0.5;
      const bottom = Math.max(1, Math.round(barTop(u) * dpr));
      // The tick and its cap, in device pixels.
      g.save();
      g.setTransform(1, 0, 0, 1, 0, 0);
      g.strokeStyle = pal.pen; g.lineWidth = 1;
      g.beginPath();
      g.moveTo(tx, Math.round(dpr)); g.lineTo(tx, bottom);
      g.moveTo(tx - Math.round(CAP * dpr), Math.round(dpr) + 0.5); g.lineTo(tx + Math.round(CAP * dpr) + 1, Math.round(dpr) + 0.5);
      g.stroke();
      g.restore();
      marks.ticks.push(tx / dpr);

      // Room on each side of the tick (past its cap and a GAP), within the plot.
      const nearR = cx + CAP + GAP, nearL = cx - CAP - GAP;
      const room = {1: right - 1 - nearR, [-1]: nearL - (left + 1)};
      let text = p.label, tw = g.measureText(text).width;
      if (tw > room[1] && tw > room[-1]) {
        [text, tw] = truncate(g, text, Math.max(room[1], room[-1]));
      }
      const first = tw <= room[1] ? 1 : -1;
      const sides = tw <= room[-first] ? [first, -first] : [first];
      const at = (side, line) => ({l: side > 0 ? nearR : nearL - tw, y: line, side});
      const hits = c => taken.filter(o => o.y === c.y && c.l < o.r + SEP && c.l + tw + SEP > o.l);
      // Slid away from the tick, just past whatever it hits on the top line, when that stays near the tick.
      const slid = side => {
        const c = at(side, 0), hit = hits(c);
        if (!hit.length) return c;
        const l = side > 0 ? Math.max(...hit.map(o => o.r + SEP)) : Math.min(...hit.map(o => o.l - SEP)) - tw;
        const near = side > 0 ? l - nearR <= 48 && l + tw <= right - 1 : nearL - (l + tw) <= 48 && l >= left + 1;
        return near ? {l, y: 0, side} : c;
      };
      const candidates = [];
      for (const side of sides) candidates.push(at(side, 0), slid(side));
      for (const line of [1, 2]) for (const side of sides) candidates.push(at(side, line));
      const spot = candidates.find(c => !hits(c).length) || at(first, 2);
      spot.r = spot.l + tw;
      taken.push(spot);
      const baseY = 10 + spot.y * LINE;
      if (spot.y > 0) {
        // Lowered labels sit over the plot: give them a ground-coloured backing.
        g.fillStyle = pal.ground; g.globalAlpha = 0.85;
        g.fillRect(spot.l - 2, baseY - 9, tw + 4, LINE);
        g.globalAlpha = 1;
      }
      g.fillStyle = pal.pen;
      g.fillText(text, spot.l, baseY);
    }
    return marks;
  }

  /**
   * Where a pan drag of `dx` pixels leads, as {label, go, px}; `go` is null
   * when it leads nowhere, `px` is how far the traces slide meanwhile.
   * Dragging right shows earlier times. The window moves by the dragged time
   * in whole minutes (hours in a week, days in a month: `panStep`), never
   * past now nor further back than the history; the range
   * (`baseFrom`..`baseTo`) follows only as far as it must to hold it (see
   * `panShift`).
   */
  panTo(dx) {
    const {pw, view} = this.geom;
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

  timeAt(px) {
    const {pw, view} = this.geom;
    const f = Math.min(1, Math.max(0, (px - PAD.l) / pw));
    return view.from + f * (view.to - view.from);
  }

  bindPointer() {
    const cv = this.canvas;
    // Measured on the host, not the canvas: a pan slides the canvas under the pointer.
    const local = e => e.clientX - this.getBoundingClientRect().left;
    const inPlot = px => this.geom && px >= PAD.l && px <= PAD.l + this.geom.pw;

    cv.addEventListener('pointerdown', e => {
      const px = local(e);
      if (e.button !== 0 || !inPlot(px)) return;
      cv.setPointerCapture(e.pointerId);
      shared.cursor = null;
      if (shared.pending) endPan();
      const mode = isZoomKey(e) ? 'zoom' : 'pan';
      shared.drag = {chart: this, x0: px, x1: px, t0: this.timeAt(px), t1: this.timeAt(px), moved: false, mode};
      redrawAll();
    });
    cv.addEventListener('pointermove', e => {
      if (!this.geom) return;
      trackZoomKey(e);
      const px = local(e);
      const d = shared.drag;
      if (d && d.chart === this) {
        d.t1 = this.timeAt(px);
        d.x1 = px;
        d.moved = d.moved || Math.abs(px - d.x0) > MIN_DRAG_PX;
        if (d.mode === 'pan' && d.moved) {
          const to = this.panTo(px - d.x0);
          slide(to.px);
          showTip(e, `<span class="tip-when">${esc(to.label)}</span>`);
        } else hideTip();
        redrawAll();
        return;
      }
      if (!inPlot(px)) { this.leave(); return; }
      const u = this.unitAt(px);
      shared.cursor = null;
      shared.hover = this.spanOf(u);
      showTip(e, this.tipHtml(u, u, 'Click for its domains'));
      redrawAll();
    });
    cv.addEventListener('pointerup', () => {
      const d = shared.drag;
      if (!d || d.chart !== this) return;
      shared.drag = null;
      if (!d.moved) { redrawAll(); this.pick(d.x0); return; }
      if (d.mode === 'pan') {
        const {go} = this.panTo(d.x1 - d.x0);
        shared.hover = null; hideTip(); redrawAll();
        if (!go) { slide(0); return; }
        // Hold the traces where they were dropped until the new view replaces them.
        const {view} = this.geom;
        shared.pending = {from: view.from, to: view.to, timer: setTimeout(endPan, PAN_WAIT_MS)};
        go();
        return;
      }
      const {view, edges} = this.geom;
      const lo = Math.min(d.t0, d.t1), hi = Math.max(d.t0, d.t1);
      // Out to whole bars: a month's local days, else whole buckets.
      const f = edges ? this.barT(this.barAt(lo)) : Math.floor(lo / view.bucket) * view.bucket;
      const t = edges ? this.barT(this.barAt(hi) + 1) : Math.ceil(hi / view.bucket) * view.bucket;
      shared.hover = null; hideTip();
      navigate(`${view.zoomBase}from=${f}&to=${t}`);
    });
    cv.addEventListener('pointercancel', () => { shared.drag = null; slide(0); hideTip(); redrawAll(); });
    cv.addEventListener('pointerleave', () => { if (!shared.drag) this.leave(); });
  }

  bindKeys() {
    this.addEventListener('keydown', e => this.onKey(e));
    this.addEventListener('blur', () => { if (shared.cursor && shared.cursor.chart === this) this.clearCursor(); });
  }

  onKey(e) {
    if (!this.geom || e.metaKey || e.ctrlKey || e.altKey) return;
    const c = shared.cursor && shared.cursor.chart === this ? shared.cursor : null;
    const last = this.geom.units - 1;
    let u;
    switch (e.key) {
      case 'ArrowLeft': u = c ? c.u - 1 : last; break;
      case 'ArrowRight': u = c ? c.u + 1 : 0; break;
      case 'Home': u = 0; break;
      case 'End': u = last; break;
      case 'Enter':
        if (!c) return;
        e.preventDefault(); e.stopPropagation();
        this.activate(c);
        return;
      case 'ArrowDown':
        if (e.shiftKey ? !this.openDomains(c) : !this.moveTrace(c, 1)) return;
        e.preventDefault(); e.stopPropagation();
        return;
      case 'ArrowUp':
        if (e.shiftKey ? !this.closeDomains() : !this.moveTrace(c, -1)) return;
        e.preventDefault(); e.stopPropagation();
        return;
      case 'Escape':
        // Without a cursor, Escape is the page's: collapse the open domains.
        if (!c) return;
        e.preventDefault(); e.stopPropagation();
        this.clearCursor();
        return;
      default: return;
    }
    // Arrows here move the cursor; they must not reach the page's previous/next day keys.
    e.preventDefault(); e.stopPropagation();
    u = Math.min(last, Math.max(0, u));
    const anchor = e.shiftKey ? (c ? (c.anchor ?? c.u) : u) : null;
    this.moveCursor(u, anchor);
  }

  moveCursor(u, anchor) {
    const {view} = this.geom;
    shared.cursor = {chart: this, u, anchor};
    shared.hover = this.spanOf(u);
    const ranged = anchor !== null;
    const a = ranged ? Math.min(anchor, u) : u, b = ranged ? Math.max(anchor, u) : u;
    const {t0, t1} = this.spanOf(a, b);
    const s = this.sumOf(a, b);
    const rect = this.getBoundingClientRect();
    showTip({clientX: rect.left + this.unitCenter(u), below: rect.bottom},
            this.tipHtml(a, b, ranged ? 'Enter to zoom in · Shift+↓ for its domains' : 'Enter or Shift+↓ for its domains · Shift+←/→ select a range'));
    const picks = this.picksIn(t0, t1).map(p => `. Pick: ${p.label}`).join('');
    const unusual = this.unusualIn(t0, t1).map(u => `. ${u.label}`).join('')
      + (this.quietIn(t0, t1) ? `. ${this.quietIn(t0, t1)}` : '')
      + this.retriesIn(t0, t1).map(r => `. ${r.label}`).join('');
    const busiest = this.busiestText(s);
    this.live.textContent = `${fmtHM(view.zone, t0, t1 - t0, longView(view))} · ${plural(s.total, 'lookup')}, ${fmtNum(s.blocked)} blocked`
      + (busiest ? ` · ${busiest}` : '') + picks + unusual + (ranged ? '. Enter to zoom in.' : '');
    redrawAll();
  }

  clearCursor() {
    shared.cursor = null;
    this.leave();
  }

  /** Enter: zoom to the cursor's range, the way a drag does, or open the unit's domains, the way a click does. */
  activate(c) {
    const {view} = this.geom;
    const ranged = c.anchor !== null;
    const {t0, t1} = this.spanOf(ranged ? c.anchor : c.u, c.u);
    shared.cursor = null; shared.hover = null; hideTip();
    if (ranged) { navigate(`${view.zoomBase}from=${t0}&to=${t1}`); return; }
    const key = this.getAttribute('data-device');
    if (key) navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
    else redrawAll();
  }

  /**
   * Up/Down: focus the trace above (`step` -1) or below (1), taking the
   * cursor `c` along to the same bar or range. False at the first or last trace.
   */
  moveTrace(c, step) {
    const all = traces();
    const next = all[all.indexOf(this) + step];
    if (!next) return false;
    next.focus();  // this one's blur drops the cursor
    if (c && next.geom) {
      const last = next.geom.units - 1;
      next.moveCursor(Math.min(c.u, last), c.anchor === null ? null : Math.min(c.anchor, last));
    }
    return true;
  }

  /**
   * Shift+Down: open this device's domains for the cursor's bar or range, or, with
   * no cursor, its Domains toggle (the whole window) unless already open.
   * False when there is nothing to do, so the key keeps its default.
   */
  openDomains(c) {
    const key = this.getAttribute('data-device');
    if (!key || !this.geom) return false;
    if (c) {
      const {view} = this.geom;
      const {t0, t1} = this.spanOf(c.anchor ?? c.u, c.u);
      shared.cursor = null; shared.hover = null; hideTip();
      navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
      return true;
    }
    const row = this.closest('.row');
    const toggle = row && row.querySelector('a.toggle');
    if (!toggle || row.classList.contains('open')) return false;
    toggle.click();
    return true;
  }

  /** Shift+Up: close this device's open domains, the way its Domains toggle does. False when they are not open. */
  closeDomains() {
    const row = this.closest('.row');
    const toggle = row && row.querySelector('a.toggle');
    if (!toggle || !row.classList.contains('open')) return false;
    shared.cursor = null; shared.hover = null; hideTip();
    toggle.click();
    return true;
  }

  leave() { shared.hover = null; hideTip(); redrawAll(); }

  /** Open this device's domains for the unit (bar or column) at plot x `px`. */
  pick(px) {
    const key = this.getAttribute('data-device');
    if (!key || !this.geom) return;
    const {view} = this.geom;
    const {t0, t1} = this.spanOf(this.unitAt(px));
    hideTip();
    navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${t0}-${t1}`);
  }
}

/**
 * <wr-axis>: the one time axis shared by every row, drawn with the charts'
 * padding so its ticks sit over their grid hairlines. It reads the window from
 * its own data-from, data-to, data-bucket, data-zone, data-ticks (the same
 * names #view carries), falling back to #view for any it lacks. While the
 * pointer or keyboard cursor is on a chart, it marks that time.
 */
class WrAxis extends HTMLElement {
  static observedAttributes = ['data-from', 'data-to', 'data-bucket', 'data-zone', 'data-ticks'];

  constructor() {
    super();
    const root = this.attachShadow({mode: 'open'});
    root.adoptedStyleSheets = [axisSheet];
    this.canvas = document.createElement('canvas');
    root.append(this.canvas);
  }

  connectedCallback() {
    shared.axes.add(this);
    if (!this.hasAttribute('aria-hidden')) this.setAttribute('aria-hidden', 'true');
    redrawAll();
  }
  disconnectedCallback() { shared.axes.delete(this); }
  attributeChangedCallback() { redrawAll(); }

  draw(pageView) {
    const view = windowFrom(this.dataset, pageView || {});
    const dpr = window.devicePixelRatio || 1;
    const w = this.canvas.clientWidth, h = this.canvas.clientHeight;
    if (!w || !h || !(view.to > view.from)) return;
    const W = Math.round(w * dpr), H = Math.round(h * dpr);
    if (this.canvas.width !== W || this.canvas.height !== H) { this.canvas.width = W; this.canvas.height = H; }
    const pal = shared.palette || readPalette();
    const g = this.canvas.getContext('2d');
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.clearRect(0, 0, W, H);
    const pw = w - PAD.l - PAD.r;
    const x = t => PAD.l + ((t - view.from) / (view.to - view.from)) * pw;
    const TICK = 4;

    // The axis line along the bottom, and a short mark at every tick.
    g.lineWidth = 1;
    g.strokeStyle = pal.ruleStrong;
    g.beginPath();
    g.moveTo(Math.round(PAD.l * dpr), H - 0.5); g.lineTo(Math.round((PAD.l + pw) * dpr), H - 0.5);
    for (const {at} of view.ticks) {
      if (at < view.from || at > view.to) continue;
      const tx = hair(Math.min(x(at), PAD.l + pw - 1 / dpr), dpr);
      g.moveTo(tx, H); g.lineTo(tx, H - Math.round(TICK * dpr));
    }
    g.stroke();

    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.font = `400 10.5px ${MONO}`;
    g.textBaseline = 'alphabetic'; g.textAlign = 'center';
    const labelY = h - TICK - 4;
    const placed = placeTicks(g, view.ticks, x, PAD.l, PAD.l + pw);

    // The hovered instant, as a reading on the axis; tick labels it covers are dropped.
    let mark = null;
    if (shared.hover && view.zone && !dragging()) {
      const {t0, t1} = shared.hover;
      const label = fmtHM(view.zone, t0, t1 - t0, longView(view));
      const tw = g.measureText(label).width;
      const cx = Math.min(Math.max(x((t0 + t1) / 2), PAD.l + tw / 2 + 3), PAD.l + pw - tw / 2 - 3);
      mark = {cx, tw, label, hx: x((t0 + t1) / 2)};
    }

    g.fillStyle = pal.ink3;
    for (const {cx, label} of placed) {
      if (mark && Math.abs(cx - mark.cx) < (g.measureText(label).width + mark.tw) / 2 + 8) continue;
      g.fillText(label, cx, labelY);
    }
    if (mark) {
      g.fillStyle = pal.ground;
      g.fillRect(mark.cx - mark.tw / 2 - 3, labelY - 10, mark.tw + 6, 13);
      g.fillStyle = pal.ink;
      g.fillText(mark.label, mark.cx, labelY);
      g.setTransform(1, 0, 0, 1, 0, 0);
      g.strokeStyle = pal.ink;
      const hx = hair(mark.hx, dpr);
      g.beginPath(); g.moveTo(hx, H); g.lineTo(hx, H - Math.round(TICK * dpr)); g.stroke();
    }
  }
}

export function install() {
  customElements.define('wr-chart', WrChart);
  customElements.define('wr-axis', WrAxis);
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && shared.drag) { shared.drag = null; slide(0); hideTip(); redrawAll(); e.stopImmediatePropagation(); }
  }, true);
  window.addEventListener('keydown', trackZoomKey);
  window.addEventListener('keyup', trackZoomKey);
  window.addEventListener('blur', () => { if (shared.zoomKey) { shared.zoomKey = false; redrawAll(); } });
  window.addEventListener('resize', redrawAll);
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', redrawAll);
  // Canvas text uses JetBrains Mono once it has loaded.
  if (document.fonts) {
    document.fonts.ready.then(redrawAll);
    document.fonts.addEventListener('loadingdone', redrawAll);
  }
}
