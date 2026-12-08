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

// The modules under chart/: format.js (numbers and times), marks.js (the
// data-* marks), draw.js (the canvas), input.js (pointer and keyboard). This
// one keeps the elements, their layout and the redraw that ties them together.

import {parsePicks, parseSpans} from './chart/marks.js';
import {PAD, SEGMENTS, readPalette, niceMax, drawTrace, drawAxis} from './chart/draw.js';
import {install as installInput, bindPointer, bindKeys, endPan, dragging, KEYS} from './chart/input.js';
import {fmtNum, esc, fmtWhen} from './chart/format.js';

export {parsePicks, parseSpans} from './chart/marks.js';
export {panShift} from './chart/input.js';

const MIN_COL_DEVICE_PX = 2;   // narrower bars share columns at least this wide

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
    bindPointer(this);
    bindKeys(this);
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
    const {dpr, w, h} = this.geom;
    const pal = shared.palette || readPalette();
    if (this.canvas.width !== Math.round(w * dpr) || this.canvas.height !== Math.round(h * dpr)) {
      this.canvas.width = Math.round(w * dpr); this.canvas.height = Math.round(h * dpr);
    }
    const g = this.canvas.getContext('2d');
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.clearRect(0, 0, this.canvas.width, this.canvas.height);
    const max = niceMax(shared.sharedScale ? globalPeak : this.colPeak);

    // The cursor while dragging or holding the zoom key; the range a zoom
    // drag or the keyboard cursor spans, drawn on every chart.
    const d = shared.drag;
    const mine = d && d.chart === this ? d.mode : null;
    this.canvas.classList.toggle('pan', mine === 'pan' && d.moved);
    this.canvas.classList.toggle('zoom', mine === 'zoom' || (!mine && shared.zoomKey));
    const range = d && d.moved && d.mode === 'zoom' ? {t0: Math.min(d.t0, d.t1), t1: Math.max(d.t0, d.t1)} : shared.cursor && shared.cursor.anchor !== null
      ? shared.cursor.chart.spanOf(shared.cursor.anchor, shared.cursor.u) : null;
    const hover = !dragging() && shared.hover !== null ? shared.hover : null;

    const L = {...this.geom, barX: i => this.barX(i), barAt: t => this.barAt(t), unitCenter: u => this.unitCenter(u)};
    drawTrace(g, L, {cols: this.cols, picks: this.picks, unusual: this.unusual, quiet: this.quiet, retries: this.retries},
              {pal, max, range, hover});
  }

  timeAt(px) {
    const {pw, view} = this.geom;
    const f = Math.min(1, Math.max(0, (px - PAD.l) / pw));
    return view.from + f * (view.to - view.from);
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
    const hover = shared.hover && view.zone && !dragging() ? shared.hover : null;
    drawAxis(g, {dpr, w, h, view}, hover, pal);
  }
}

export function install() {
  installInput(shared, redrawAll);
  customElements.define('wr-chart', WrChart);
  customElements.define('wr-axis', WrAxis);
  window.addEventListener('resize', redrawAll);
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', redrawAll);
  // Canvas text uses JetBrains Mono once it has loaded.
  if (document.fonts) {
    document.fonts.ready.then(redrawAll);
    document.fonts.addEventListener('loadingdone', redrawAll);
  }
}
