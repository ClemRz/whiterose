// Client entry: charts, navigation, the filter, the scale toggle, Fetch now,
// the domain cards.

import {install as installCharts, redrawAll, setSharedScale} from './chart.js';
import {install as installNavigation, navigate, currentQuery} from './navigate.js';
import {install as installDomainTip} from './domain-tip.js';

const SCALE_KEY = 'whiterose.scale';

function readPref(key) {
  try { return window.localStorage.getItem(key); } catch { return null; }
}
function writePref(key, value) {
  try { window.localStorage.setItem(key, value); } catch { /* private mode: not remembered */ }
}

function applyFilter() {
  const input = document.getElementById('filter');
  const q = (input ? input.value : '').trim().toLowerCase();
  document.querySelectorAll('#devices .card').forEach(card => {
    card.hidden = !!q && !(card.dataset.filter || '').includes(q);
  });
  redrawAll();
}

function applyScale(mode) {
  document.querySelectorAll('[data-scale]').forEach(b =>
    b.setAttribute('aria-pressed', String(b.dataset.scale === mode)));
  setSharedScale(mode === 'shared');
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
  } finally {
    button.disabled = false;
    navigate(currentQuery(), 'none');
  }
}

installCharts();
installNavigation();
installDomainTip();

document.getElementById('filter')?.addEventListener('input', applyFilter);
document.querySelectorAll('[data-scale]').forEach(b => b.addEventListener('click', () => {
  applyScale(b.dataset.scale);
  writePref(SCALE_KEY, b.dataset.scale);
}));
document.getElementById('fetch-now')?.addEventListener('click', e => fetchNow(e.currentTarget));

// #view is morphed by navigation patches: re-apply the filter to new cards and
// redraw when the time axis changes.
new MutationObserver(applyFilter).observe(document.querySelector('main'), {
  childList: true, subtree: true,
  attributes: true, attributeFilter: ['data-from', 'data-to', 'data-ticks', 'data-bucket', 'data-sel-from', 'data-sel-to'],
});

applyScale(readPref(SCALE_KEY) === 'shared' ? 'shared' : 'own');
