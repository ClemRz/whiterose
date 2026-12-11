// Client entry: charts, navigation, the filter, the scale toggle, Fetch now,
// the domain cards, the hints, copying addresses, ordering the domain lists.

import {install as installCharts, redrawAll, setSharedScale} from './chart.js';
import {install as installNavigation, navigate, currentQuery} from './navigate.js';
import {install as installDomainTip} from './domain-tip.js';
import {install as installHints} from './hint.js';
import {install as installCopy} from './copy.js';
import {install as installDomainLists} from './domain-lists.js';

const SCALE_KEY = 'whiterose.scale';
const THEME_KEY = 'whiterose.theme';   // also read by theme.js

function readPref(key) {
  try { return window.localStorage.getItem(key); } catch { return null; }
}
function writePref(key, value) {
  try { window.localStorage.setItem(key, value); } catch { /* private mode: not remembered */ }
}

// The text filter (q) is in the URL and filters cards on the server. Typing
// hides rows at once, writes q to the address bar, then (after a pause)
// fetches the view so its links, tags and rows follow.
const FILTER_DELAY_MS = 400;
let filterTimer = null;

// Groups of cards (?group=) closed in this tab: the server renders every group
// open, so `applyFilter` closes them again after each navigation patch.
const closedGroups = new Set();

const urlQuery = () => new URLSearchParams(window.location.search).get('q') || '';

function applyFilter() {
  const input = document.getElementById('filter');
  // Navigation patches leave the input alone: show the URL's q unless typing.
  if (input && document.activeElement !== input && input.value.trim() !== urlQuery()) input.value = urlQuery();
  const q = (input ? input.value : '').trim().toLowerCase();
  document.querySelectorAll('#devices .row, #silent li').forEach(row => {
    row.hidden = !!q && !(row.dataset.filter || '').includes(q);
  });
  document.querySelectorAll('#devices details.group[open]').forEach(g => {
    if (closedGroups.has(g.dataset.group)) g.open = false;
  });
  redrawAll();
}

function onFilterInput(e) {
  if (!(e.target instanceof HTMLInputElement) || e.target.id !== 'filter') return;
  applyFilter();
  const params = new URLSearchParams(window.location.search);
  const q = e.target.value.trim();
  if (q) params.set('q', q); else params.delete('q');
  const search = params.toString() ? '?' + params.toString() : '';
  history.replaceState(null, '', '/' + search);
  clearTimeout(filterTimer);
  filterTimer = setTimeout(() => navigate(currentQuery(), 'none'), FILTER_DELAY_MS);
}

function applyScale(mode) {
  document.querySelectorAll('[data-scale]').forEach(b =>
    b.setAttribute('aria-pressed', String(b.dataset.scale === mode)));
  setSharedScale(mode === 'shared');
}

// Light and Dark set data-theme on the root (app.css's overrides); Auto
// removes it, so the computer's setting decides. theme.js applied the stored
// choice before the first paint; this marks its button.
function applyTheme(mode) {
  const root = document.documentElement;
  if (mode === 'light' || mode === 'dark') root.dataset.theme = mode; else delete root.dataset.theme;
  const shown = root.dataset.theme || 'auto';
  document.querySelectorAll('[data-theme-choice]').forEach(b =>
    b.setAttribute('aria-pressed', String(b.dataset.themeChoice === shown)));
  redrawAll();   // the traces read their colours from the tokens
}

async function fetchNow(button) {
  const status = document.getElementById('status');
  button.disabled = true;
  if (status) status.textContent = 'fetching from Pi-hole…';
  try {
    await fetch('/ingest', {method: 'POST'});
    for (let i = 0; i < 120; i++) {           // up to 2 minutes
      await new Promise(r => setTimeout(r, 1000));
      const s = await (await fetch('/ingest')).json();
      if (!s['running?']) break;
    }
  } catch {
    // The view patch below cannot arrive either: say so in the freshness line.
    button.disabled = false;
    if (status) status.textContent = 'Fetch now failed: whiterose did not answer. Try again in a moment.';
    return;
  }
  button.disabled = false;
  navigate(currentQuery(), 'none');
}

installCharts();
installNavigation();
installDomainTip();
installHints();
installCopy();
installDomainLists();

document.addEventListener('input', onFilterInput);
document.querySelectorAll('[data-scale]').forEach(b => b.addEventListener('click', () => {
  applyScale(b.dataset.scale);
  writePref(SCALE_KEY, b.dataset.scale);
}));
document.querySelectorAll('[data-theme-choice]').forEach(b => b.addEventListener('click', () => {
  applyTheme(b.dataset.themeChoice);
  writePref(THEME_KEY, b.dataset.themeChoice);
}));
document.getElementById('fetch-now')?.addEventListener('click', e => fetchNow(e.currentTarget));
// A closed group's charts have no width: they are drawn when it opens.
// `toggle` does not bubble.
document.addEventListener('toggle', e => {
  const g = e.target;
  if (!(g instanceof HTMLDetailsElement) || !g.classList.contains('group')) return;
  if (g.open) { closedGroups.delete(g.dataset.group); redrawAll(); } else closedGroups.add(g.dataset.group);
}, true);

// #view is morphed by navigation patches: re-apply the filter to new rows and
// redraw when the time axis changes. Ordering a domain list (domain-lists.js)
// only moves the panel's rows: nothing to filter or redraw.
const inDomainLists = r => r.target instanceof Element && !!r.target.closest('.panel .domains');
new MutationObserver(records => { if (!records.every(inDomainLists)) applyFilter(); }).observe(document.querySelector('main'), {
  childList: true, subtree: true,
  attributes: true, attributeFilter: ['data-from', 'data-to', 'data-ticks', 'data-bucket', 'data-edges', 'data-sel-from', 'data-sel-to'],
});

applyScale(readPref(SCALE_KEY) === 'shared' ? 'shared' : 'own');
applyTheme(readPref(THEME_KEY));
