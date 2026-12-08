// Drawing a trace and the axis on their canvases (DESIGN.md's Trace, Red-pen
// pick, Unusual hours and No answer?). Each function is given the canvas
// context, the layout the element computed and the data it read; it draws and
// keeps nothing, so the same inputs always paint the same pixels.
//
// A trace's layout L: {dpr, w, h, pw, ph, n, bw, k, units, view, edges} and
// its bar geometry, barX(i), barAt(t) and unitCenter(u), in CSS pixels.
// Lines are drawn in device pixels (whole pixels, hairlines on half ones),
// text in CSS pixels.

import {fmtNum, fmtHM, longView} from './format.js';

// The plot fills the element's width; the top PAD.t pixels are headroom for
// picks and the y maximum, the bottom PAD.b the baseline and, UNDERLINE_GAP_PX under
// it, the unusual-hours and retry-burst underlines (UNDERLINE_PX). <wr-axis> uses the same left/right padding, so its
// ticks line up with every row.
const UNDERLINE_PX = 2;
const UNDERLINE_GAP_PX = 2;  // paper between the baseline and the underlines, so they read as marks
export const PAD = {l: 0, r: 0, t: 14, b: 1 + UNDERLINE_GAP_PX + UNDERLINE_PX};
const DASH_PX = [3, 2];    // the retry-burst underline: 3 px of pen, 2 px of gap
const HATCH_PX = 5;        // spacing of the not-fetched hatch, CSS pixels
const MONO = '"JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, monospace';
export const SEGMENTS = [
  {key: 'blocked', label: 'blocked', color: 'blocked'},
  {key: 'allowed', label: 'allowed', color: 'allowed'},
  {key: 'other', label: 'other', color: 'other'},
];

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
export function readPalette() {
  const cs = getComputedStyle(document.documentElement);
  const out = {};
  for (const [k, [name, fallback]] of Object.entries(TOKENS)) out[k] = cs.getPropertyValue(name).trim() || fallback;
  return out;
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
export function niceMax(v) {
  if (v <= 1) return 1;
  if (v < 10) return 2 * Math.ceil(v / 2);
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of p >= 100 ? [1, 2, 2.5, 5, 10] : [1, 2, 5, 10]) if (m * p >= v) return m * p;
  return 10 * p;
}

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

/**
 * One trace, on a cleared canvas with the identity transform: the quiet wash,
 * the not-fetched hatch, the grid, the bars, the baseline, the underlines,
 * the listed bar's outline, the drag or keyboard range, the hover line, then
 * the picks and the y maximum. `data`: {cols, picks, unusual, quiet,
 * retries}; `state`: {pal, max (the y maximum), range ({t0, t1} or null),
 * hover ({t0, t1} or null)}.
 */
export function drawTrace(g, L, data, state) {
  const {dpr, pw, view} = L;
  const {pal} = state;
  const x = t => PAD.l + ((t - view.from) / (view.to - view.from)) * pw;
  drawQuiet(g, L, x, data.quiet, pal);
  drawHatch(g, L, x, pal);
  drawGrid(g, L, x, pal);
  const tops = drawBars(g, L, data.cols, state.max, pal);
  const barTop = u => tops[u] / dpr;
  drawBaseline(g, L, pal);
  drawUnusual(g, L, x, data.unusual, pal);
  drawRetries(g, L, x, data.retries, pal);
  drawListed(g, L, x, pal);
  drawRange(g, L, x, state.range, pal);
  drawHover(g, L, x, state.hover, pal);

  // Text in CSS pixels from here on.
  g.setTransform(dpr, 0, 0, dpr, 0, 0);
  g.textBaseline = 'alphabetic';
  const marks = drawPicks(g, L, x, barTop, data.picks, pal);
  drawYMax(g, L, fmtNum(state.max), marks, pal);
}

/** The plot's baseline, in CSS pixels. */
const baseOf = L => PAD.t + L.ph;

/** Gap between wide bars, in device pixels; columns of k bars get none. */
const gapOf = ({k, bw, dpr}) => (k === 1 ? Math.round((bw >= 8 ? 2 : bw >= 4 ? 1 : 0) * dpr) : 0);

/** Usually quiet hours: a faint wash over the plot, under everything else. */
function drawQuiet(g, L, x, quiet, pal) {
  if (!quiet.length) return;
  const {dpr, view} = L;
  g.fillStyle = pal.quiet;
  const top = Math.round(PAD.t * dpr), bottom = Math.round(baseOf(L) * dpr);
  for (const q of quiet) {
    if (q.t1 <= view.from || q.t0 >= view.to) continue;
    const a = Math.round(x(Math.max(q.t0, view.from)) * dpr), b = Math.round(x(Math.min(q.t1, view.to)) * dpr);
    if (b > a) g.fillRect(a, top, b - a, bottom - top);
  }
}

/** Not-yet-fetched periods are hatched, so they never read as zero. */
function drawHatch(g, L, x, pal) {
  const {dpr, pw, view} = L;
  const base = baseOf(L);
  const gaps = [];
  if (view.coveredFrom === null) gaps.push([PAD.l, PAD.l + pw]);
  else {
    if (view.coveredFrom > view.from) gaps.push([PAD.l, Math.min(PAD.l + pw, x(view.coveredFrom))]);
    if (view.coveredUntil < view.to) gaps.push([Math.max(PAD.l, x(view.coveredUntil)), PAD.l + pw]);
  }
  if (!gaps.length) return;
  g.fillStyle = hatch(g, pal.nodata, dpr);
  for (const [a, b] of gaps) {
    const l = Math.round(a * dpr), r = Math.round(b * dpr);
    if (r > l) g.fillRect(l, Math.round(PAD.t * dpr), r - l, Math.round(base * dpr) - Math.round(PAD.t * dpr));
  }
}

/**
 * The drum grid: a hairline at every axis tick, the full height of the row,
 * so the grid reads continuous down the page; a dashed hairline at the y maximum.
 */
function drawGrid(g, {dpr, pw, view}, x, pal) {
  const H = g.canvas.height;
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
}

/**
 * Bars on whole device pixels. Each unit (one bar, or a column of k bars)
 * owns its pixels, so none paints over its neighbour. A unit stands as
 * tall as its busiest bar; its segments split that height by the unit's
 * summed counts (for one bar, exactly its counts). Segment edges are
 * rounded from the running total, so the stack's height stays true; a
 * non-zero segment keeps at least one device pixel. Wide bars get a gap.
 * Returns each unit's top, in device pixels.
 */
function drawBars(g, L, cols, max, pal) {
  const {dpr, ph, k, units, barX} = L;
  const colors = SEGMENTS.map(seg => pal[seg.color]);
  const baseD = Math.round(baseOf(L) * dpr), phd = ph * dpr;
  const edge = u => Math.round(barX(u * k) * dpr);
  const gapD = gapOf(L);
  const {counts, busiest} = cols;
  const tops = new Array(units).fill(baseD);
  for (let u = 0; u < units; u++) {
    if (!counts[u]) continue;
    const scale = busiest[u] / counts[u];
    const left = edge(u), width = Math.max(1, edge(u + 1) - left - gapD);
    let sum = 0, top = baseD;
    for (let j = 0; j < SEGMENTS.length; j++) {
      const v = cols[SEGMENTS[j].key][u];
      if (!v) continue;
      sum += v;
      const next = Math.min(top - 1, Math.round(baseD - ((sum * scale) / max) * phd));
      g.fillStyle = colors[j];
      g.fillRect(left, next, width, top - next);
      top = next;
    }
    tops[u] = top;
  }
  return tops;
}

/** Baseline, just under the bars. */
function drawBaseline(g, L, pal) {
  const baseD = Math.round(baseOf(L) * L.dpr);
  g.strokeStyle = pal.ruleStrong;
  g.beginPath(); g.moveTo(0, baseD + 0.5); g.lineTo(g.canvas.width, baseD + 0.5); g.stroke();
}

/**
 * Unusual hours: a pen underline under the baseline, at their true
 * times (an hour is a sliver of a month's day bar, never under 2 px).
 */
function drawUnusual(g, {dpr, view}, x, unusual, pal) {
  if (!unusual.length) return;
  const W = g.canvas.width, H = g.canvas.height;
  const ul = Math.max(1, Math.round(UNDERLINE_PX * dpr)), minW = Math.round(2 * dpr);
  g.fillStyle = pal.pen;
  for (const u of unusual) {
    if (u.t1 <= view.from || u.t0 >= view.to) continue;
    const a = Math.round(x(Math.max(u.t0, view.from)) * dpr);
    const b = Math.max(a + minW, Math.round(x(Math.min(u.t1, view.to)) * dpr));
    g.fillRect(Math.min(a, W - minW), H - ul, Math.min(b, W) - Math.min(a, W - minW), ul);
  }
}

/**
 * Retry bursts: a dashed pen underline in the same strip, at their true
 * times (never under one dash); over an unusual hour it clears the solid
 * line first, so the dashes still read as dashes.
 */
function drawRetries(g, {dpr, view}, x, retries, pal) {
  if (!retries.length) return;
  const W = g.canvas.width, H = g.canvas.height;
  const ul = Math.max(1, Math.round(UNDERLINE_PX * dpr));
  const on = Math.round(DASH_PX[0] * dpr), off = Math.round(DASH_PX[1] * dpr);
  g.fillStyle = pal.pen;
  for (const r of retries) {
    if (r.t1 <= view.from || r.t0 >= view.to) continue;
    const a = Math.min(Math.round(x(Math.max(r.t0, view.from)) * dpr), W - on);
    const b = Math.min(W, Math.max(a + on, Math.round(x(Math.min(r.t1, view.to)) * dpr)));
    g.clearRect(a, H - ul, b - a, ul);
    for (let d = a; d < b; d += on + off) g.fillRect(d, H - ul, Math.min(on, b - d), ul);
  }
}

/** The bar whose domains are listed, on every chart: an outline just outside it. */
function drawListed(g, L, x, pal) {
  const {dpr, pw, view} = L;
  if (!(view.selFrom !== null && view.selTo > view.from && view.selFrom < view.to)) return;
  const baseD = Math.round(baseOf(L) * dpr);
  const lw = Math.max(1, Math.round(dpr));
  const a = Math.round(Math.max(PAD.l, x(view.selFrom)) * dpr);
  const b = Math.max(a + 1, Math.round(Math.min(PAD.l + pw, x(view.selTo)) * dpr) - gapOf(L));
  const top = Math.round(PAD.t * dpr);
  g.fillStyle = pal.focus;
  g.fillRect(a - lw, top - lw, lw, baseD - top + lw);
  g.fillRect(b, top - lw, lw, baseD - top + lw);
  g.fillRect(a - lw, top - lw, b - a + 2 * lw, lw);
}

/** Drag or keyboard range [t0, t1): a faint ink wash with ink edges. */
function drawRange(g, {dpr}, x, range, pal) {
  if (!range) return;
  const H = g.canvas.height;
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

/** The hovered unit [t0, t1): one ink line at its middle. */
function drawHover(g, {dpr}, x, hover, pal) {
  if (hover === null) return;
  const H = g.canvas.height;
  const hx = hair(x((hover.t0 + hover.t1) / 2), dpr);
  g.strokeStyle = pal.ink;
  g.beginPath(); g.moveTo(hx, 0); g.lineTo(hx, H); g.stroke();
}

/**
 * The y maximum, inside the headroom: top left, or top right when a pick's
 * tick or label would touch it on the left, or not at all when picks hold
 * both ends. Picks win: the label never overlaps their text or ticks.
 */
function drawYMax(g, {pw}, label, marks, pal) {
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
function drawPicks(g, L, x, barTop, allPicks, pal) {
  const {dpr, pw, view} = L;
  const marks = {ticks: [], labels: []};
  const picks = allPicks.filter(p => p.t >= view.from && p.t < view.to);
  if (!picks.length) return marks;
  const left = PAD.l, right = PAD.l + pw;
  const LINE = 12, CAP = 3, GAP = 4, SEP = 6;
  g.font = `500 11px ${MONO}`;
  g.textAlign = 'left';
  const taken = marks.labels;
  for (const p of picks) {
    const u = L.edges ? L.barAt(p.t)
      : Math.min(L.units - 1, Math.max(0, Math.floor((p.t - view.from) / (L.k * view.bucket))));
    const cx = L.unitCenter(u);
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
 * The time axis, on a cleared canvas with the identity transform: the axis
 * line, a short mark and a thinned label at every tick, and the hovered
 * instant `hover` ({t0, t1} or null) as a reading, over the labels it covers.
 * `L`: {dpr, w, h, view}, `view` the window the axis shows.
 */
export function drawAxis(g, {dpr, w, h, view}, hover, pal) {
  const H = g.canvas.height;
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
  if (hover) {
    const {t0, t1} = hover;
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
