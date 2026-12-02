// <wr-chart data-blocked="0,2,.." data-allowed="3,0,.." data-other="0,0,.." data-peak="12">:
// one device's bars, stacked by verdict (blocked at the baseline, so the
// blocked share reads against a common base from bar to bar).
//
// The time axis comes from the enclosing #view: data-from, data-to,
// data-bucket (seconds per bar), data-ticks (JSON [{at, label}] computed by
// the server in the configured zone), data-zone, data-covered-from/until.
// The canvas lives in a shadow root, so Datastar morphing #view never
// touches it; attribute changes trigger a redraw.
//
// Interaction, shared by every chart: hovering shows the same instant on all
// charts; dragging selects a range and zooms all charts to it (a navigation,
// so Back undoes it); a click on a bar opens that device's domains for that
// bar; double-click zooms out.

import {navigate, follow} from './navigate.js';

const PAD = {l: 34, r: 4, t: 4, b: 16};
const MIN_DRAG_PX = 4;
const CLICK_DELAY = 250;   // wait this long for a second click (zoom out) before picking a bar
const SEGMENTS = [
  {key: 'blocked', label: 'blocked', color: '--blocked'},
  {key: 'allowed', label: 'allowed', color: '--series-1'},
  {key: 'other', label: 'other', color: '--other'},
];

const shared = {
  charts: new Set(),
  hover: null,          // bar index under the pointer, or null
  drag: null,           // {chart, x0, t0, t1, moved}
  sharedScale: false,
  frame: 0,
  pickTimer: 0,
};

const viewData = () => {
  const v = document.getElementById('view');
  if (!v) return null;
  const d = v.dataset;
  let ticks = [];
  try { ticks = JSON.parse(d.ticks || '[]'); } catch (e) { if (!(e instanceof SyntaxError)) throw e; }
  return {
    from: Number(d.from), to: Number(d.to), bucket: Number(d.bucket),
    zone: d.zone, ticks, zoomBase: d.zoomBase || '?', pickBase: d.pickBase || '?',
    selFrom: d.selFrom ? Number(d.selFrom) : null, selTo: d.selTo ? Number(d.selTo) : null,
    coveredFrom: d.coveredFrom ? Number(d.coveredFrom) : null,
    coveredUntil: d.coveredUntil ? Number(d.coveredUntil) : null,
  };
};

const css = name => getComputedStyle(document.documentElement).getPropertyValue(name).trim();
const fmtNum = n => n.toLocaleString();

function niceMax(v) {
  if (v <= 0) return 1;
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of [1, 2, 2.5, 5, 10]) if (m * p >= v) return m * p;
  return 10 * p;
}

const visibleCharts = () => [...shared.charts].filter(c => c.isConnected && c.offsetParent !== null);

export function redrawAll() {
  cancelAnimationFrame(shared.frame);
  shared.frame = requestAnimationFrame(() => {
    const view = viewData();
    if (!view) return;
    const peak = Math.max(1, ...visibleCharts().map(c => c.peak));
    visibleCharts().forEach(c => c.draw(view, peak));
  });
}

export function setSharedScale(on) {
  shared.sharedScale = on;
  redrawAll();
}

let timeFormats = {};
function fmtWhen(zone, t, bucket) {
  if (!timeFormats[zone]) {
    timeFormats = {
      [zone]: {
        dt: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        hm: new Intl.DateTimeFormat(undefined, {timeZone: zone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
      },
    };
  }
  const f = timeFormats[zone];
  const start = f.dt.format(new Date(t * 1000));
  return bucket === 60 ? start : `${start}–${f.hm.format(new Date((t + bucket) * 1000))}`;
}

const tip = () => document.getElementById('tip');
function showTip(e, html) {
  const el = tip();
  if (!el) return;
  el.innerHTML = html;
  el.style.display = 'block';
  el.style.left = Math.min(e.clientX + 12, window.innerWidth - el.offsetWidth - 8) + 'px';
  el.style.top = Math.max(8, e.clientY - el.offsetHeight - 10) + 'px';
}
function hideTip() { const el = tip(); if (el) el.style.display = 'none'; }

// A constructable stylesheet: the CSP (style-src 'self') blocks inline <style>.
const chartSheet = new CSSStyleSheet();
chartSheet.replaceSync(':host{display:block}canvas{display:block;width:100%;height:96px;cursor:crosshair;touch-action:pan-y;user-select:none}');

class WrChart extends HTMLElement {
  static observedAttributes = ['data-blocked', 'data-allowed', 'data-other', 'data-peak'];

  constructor() {
    super();
    const root = this.attachShadow({mode: 'open'});
    root.adoptedStyleSheets = [chartSheet];
    this.canvas = document.createElement('canvas');
    root.appendChild(this.canvas);
    this.series = {blocked: [], allowed: [], other: []};
    this.counts = [];
    this.peak = 0;
    this.geom = null;
    this.bindPointer();
  }

  connectedCallback() { shared.charts.add(this); this.readData(); redrawAll(); }
  disconnectedCallback() { shared.charts.delete(this); }
  attributeChangedCallback() { this.readData(); redrawAll(); }

  readData() {
    const read = name => {
      const raw = this.getAttribute(name) || '';
      return raw ? raw.split(',').map(Number) : [];
    };
    this.series = {blocked: read('data-blocked'), allowed: read('data-allowed'), other: read('data-other')};
    this.counts = this.series.allowed.map((a, i) => a + (this.series.blocked[i] || 0) + (this.series.other[i] || 0));
    this.peak = Number(this.getAttribute('data-peak') || 0);
  }

  draw(view, globalPeak) {
    const dpr = window.devicePixelRatio || 1;
    const w = this.canvas.clientWidth, h = this.canvas.clientHeight;
    if (!w || !h) return;
    if (this.canvas.width !== Math.round(w * dpr) || this.canvas.height !== Math.round(h * dpr)) {
      this.canvas.width = Math.round(w * dpr); this.canvas.height = Math.round(h * dpr);
    }
    const g = this.canvas.getContext('2d');
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.clearRect(0, 0, w, h);
    const pw = w - PAD.l - PAD.r, ph = h - PAD.t - PAD.b;
    const span = view.to - view.from;
    const x = t => PAD.l + ((t - view.from) / span) * pw;
    const n = this.counts.length || 1, bw = pw / n;
    const max = niceMax(shared.sharedScale ? globalPeak : this.peak);
    this.geom = {pw, ph, n, bw, view};

    // Not-yet-fetched periods are shaded, so they never read as zero.
    g.fillStyle = css('--nodata');
    if (view.coveredFrom === null) g.fillRect(PAD.l, PAD.t, pw, ph);
    else {
      if (view.coveredFrom > view.from) g.fillRect(PAD.l, PAD.t, Math.min(pw, x(view.coveredFrom) - PAD.l), ph);
      if (view.coveredUntil < view.to) {
        const s = Math.max(PAD.l, x(view.coveredUntil));
        g.fillRect(s, PAD.t, PAD.l + pw - s, ph);
      }
    }

    // The bar whose domains are listed, on every chart.
    if (view.selFrom !== null && view.selTo > view.from && view.selFrom < view.to) {
      const a = Math.max(PAD.l, x(view.selFrom)), b = Math.min(PAD.l + pw, x(view.selTo));
      g.fillStyle = css('--select');
      g.fillRect(a - 1, PAD.t, Math.max(2, b - a + 2), ph);
    }

    g.font = '10px system-ui, -apple-system, sans-serif';
    g.fillStyle = css('--text-muted'); g.strokeStyle = css('--grid'); g.lineWidth = 1;
    g.textAlign = 'right'; g.textBaseline = 'middle';
    for (const f of [0, 0.5, 1]) {
      const y = Math.round(PAD.t + ph - f * ph) + 0.5;
      g.beginPath(); g.moveTo(PAD.l, y); g.lineTo(PAD.l + pw, y); g.stroke();
      g.fillText(fmtNum(Math.round(f * max)), PAD.l - 4, y);
    }

    g.textBaseline = 'top';
    let lastRight = -Infinity;
    for (const {at, label} of view.ticks) {
      const tx = x(at), half = g.measureText(label).width / 2;
      // Keep labels inside the plot, and skip any that would touch the previous one.
      const cx = Math.min(Math.max(tx, PAD.l + half), PAD.l + pw - half);
      if (cx - half < lastRight + 8) continue;
      g.textAlign = 'center';
      g.fillText(label, cx, PAD.t + ph + 3);
      lastRight = cx + half;
    }

    // Stacked segments, bottom to top. A non-zero segment is at least 1 px,
    // so a single blocked lookup stays visible; wide bars get a 1 px surface
    // gap between segments.
    const gap = bw >= 8 ? 2 : bw >= 4 ? 1 : 0;
    const segGap = bw >= 4 ? 1 : 0;
    const colors = SEGMENTS.map(s => css(s.color));
    for (let i = 0; i < this.counts.length; i++) {
      if (!this.counts[i]) continue;
      let y = PAD.t + ph;
      SEGMENTS.forEach((s, k) => {
        const v = this.series[s.key][i] || 0;
        if (!v) return;
        const bh = Math.max(1, (v / max) * ph);
        g.fillStyle = colors[k];
        g.fillRect(PAD.l + i * bw, y - bh, Math.max(1, bw - gap), bh);
        y -= bh + (bh >= 2 ? segGap : 0);
      });
    }

    const d = shared.drag;
    if (d && d.moved) {
      const a = x(Math.min(d.t0, d.t1)), b = x(Math.max(d.t0, d.t1));
      g.fillStyle = css('--select'); g.fillRect(a, PAD.t, b - a, ph);
      g.strokeStyle = css('--series-1');
      g.beginPath();
      g.moveTo(Math.round(a) + 0.5, PAD.t); g.lineTo(Math.round(a) + 0.5, PAD.t + ph);
      g.moveTo(Math.round(b) + 0.5, PAD.t); g.lineTo(Math.round(b) + 0.5, PAD.t + ph);
      g.stroke();
    } else if (shared.hover !== null) {
      const hx = Math.round(PAD.l + (shared.hover + 0.5) * bw) + 0.5;
      g.strokeStyle = css('--text-primary'); g.globalAlpha = 0.45;
      g.beginPath(); g.moveTo(hx, PAD.t); g.lineTo(hx, PAD.t + ph); g.stroke();
      g.globalAlpha = 1;
    }
  }

  timeAt(px) {
    const {pw, view} = this.geom;
    const f = Math.min(1, Math.max(0, (px - PAD.l) / pw));
    return view.from + f * (view.to - view.from);
  }

  bindPointer() {
    const cv = this.canvas;
    const local = e => e.clientX - cv.getBoundingClientRect().left;
    const inPlot = px => this.geom && px >= PAD.l && px <= PAD.l + this.geom.pw;

    cv.addEventListener('pointerdown', e => {
      const px = local(e);
      if (e.button !== 0 || !inPlot(px)) return;
      cv.setPointerCapture(e.pointerId);
      shared.drag = {chart: this, x0: px, t0: this.timeAt(px), t1: this.timeAt(px), moved: false};
    });
    cv.addEventListener('pointermove', e => {
      if (!this.geom) return;
      const px = local(e);
      const d = shared.drag;
      if (d && d.chart === this) {
        d.t1 = this.timeAt(px);
        d.moved = d.moved || Math.abs(px - d.x0) > MIN_DRAG_PX;
        hideTip(); redrawAll();
        return;
      }
      if (!inPlot(px)) { this.leave(); return; }
      const {pw, n, view} = this.geom;
      const i = Math.min(n - 1, Math.floor(((px - PAD.l) / pw) * n));
      shared.hover = i;
      const v = this.counts[i] || 0;
      const rows = v ? [...SEGMENTS].reverse()
        .filter(s => this.series[s.key][i])
        .map(s => `<br><i class="swatch ${s.key}"></i> ${fmtNum(this.series[s.key][i])} ${s.label}`)
        .join('') : '';
      showTip(e, `${fmtWhen(view.zone, view.from + i * view.bucket, view.bucket)}<br><b>${fmtNum(v)}</b> request${v === 1 ? '' : 's'}${rows}<br><span class="tip-hint">Click for its domains</span>`);
      redrawAll();
    });
    cv.addEventListener('pointerup', () => {
      const d = shared.drag;
      if (!d || d.chart !== this) return;
      shared.drag = null;
      if (!d.moved) { redrawAll(); this.pickLater(d.x0); return; }
      const {view} = this.geom;
      const f = Math.floor(Math.min(d.t0, d.t1) / view.bucket) * view.bucket;
      const t = Math.ceil(Math.max(d.t0, d.t1) / view.bucket) * view.bucket;
      shared.hover = null; hideTip();
      navigate(`${view.zoomBase}from=${f}&to=${t}`);
    });
    cv.addEventListener('pointercancel', () => { shared.drag = null; redrawAll(); });
    cv.addEventListener('pointerleave', () => { if (!shared.drag) this.leave(); });
    cv.addEventListener('dblclick', e => {
      e.preventDefault();
      clearTimeout(shared.pickTimer);
      follow('a[title^="Zoom out"]');
    });
  }

  leave() { shared.hover = null; hideTip(); redrawAll(); }

  /** Open this device's domains for the bar at plot x `px`, unless a double-click follows. */
  pickLater(px) {
    const key = this.getAttribute('data-device');
    if (!key || !this.geom) return;
    const {pw, n, view} = this.geom;
    const i = Math.min(n - 1, Math.max(0, Math.floor(((px - PAD.l) / pw) * n)));
    const f = view.from + i * view.bucket, t = Math.min(view.to, f + view.bucket);
    clearTimeout(shared.pickTimer);
    shared.pickTimer = setTimeout(() => {
      hideTip();
      navigate(`${view.pickBase}open=${encodeURIComponent(key)}&sel=${f}-${t}`);
    }, CLICK_DELAY);
  }
}

export function install() {
  customElements.define('wr-chart', WrChart);
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && shared.drag) { shared.drag = null; redrawAll(); e.stopImmediatePropagation(); }
  }, true);
  window.addEventListener('resize', redrawAll);
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', redrawAll);
}
