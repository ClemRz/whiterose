// Navigation: the address bar is the whole view state.
//
// Every control in #view is a plain link (or a GET form) so the page works
// without JavaScript; forms carry the rest of the view as hidden inputs. This module turns them into in-place updates: it writes
// the address bar (push or replace), then dispatches `wr-navigate` on <body>,
// whose Datastar expression fetches /view for that query and patches #view.
// Back and Forward re-dispatch for the address bar's query without writing it.

export const NAVIGATE_EVENT = 'wr-navigate';

// While a view is on its way, #view is aria-busy (CSS dims it after a short
// delay, so a quick patch never flickers). The patch morphs #view to the
// server's markup, which has no aria-busy; the timer clears it if none comes.
const BUSY_MAX_MS = 10000;
let busyTimer = 0;
function markBusy() {
  const v = document.getElementById('view');
  if (!v) return;
  v.setAttribute('aria-busy', 'true');
  clearTimeout(busyTimer);
  busyTimer = setTimeout(() => v.removeAttribute('aria-busy'), BUSY_MAX_MS);
}

/** Show the view for query string `q` ('' or '?day=...'). mode: 'push' | 'replace' | 'none'. */
export function navigate(q, mode = 'push') {
  const url = '/' + (q || '');
  const current = window.location.pathname + window.location.search;
  if (mode === 'push' && url !== current) history.pushState(null, '', url);
  else if (mode === 'replace') history.replaceState(null, '', url);
  markBusy();
  document.body.dispatchEvent(new CustomEvent(NAVIGATE_EVENT, {detail: {q: q || ''}}));
  scheduleRefresh();
}

/** The current view's query string. */
export const currentQuery = () => window.location.search;

const isPlainClick = e =>
  e.button === 0 && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey && !e.defaultPrevented;

function onClick(e) {
  const a = e.target.closest && e.target.closest('a[data-nav]');
  if (!a || !isPlainClick(e)) return;
  e.preventDefault();
  navigate(new URL(a.href, window.location.href).search);
}

/** The query string a GET `form` submits, without empty fields; `q` is the address bar's (typing writes it there first). */
function formQuery(form) {
  const params = new URLSearchParams();
  for (const [k, v] of new FormData(form)) {
    if (k !== 'q' && typeof v === 'string' && v.trim() !== '') params.append(k, v);
  }
  const q = form.elements.namedItem('q') ? form.elements.namedItem('q').value.trim()
                                         : new URLSearchParams(window.location.search).get('q');
  if (q) params.append('q', q);
  const s = params.toString();
  return s ? '?' + s : '';
}

function onDateChange(e) {
  const input = e.target;
  if (!(input instanceof HTMLInputElement) || input.name !== 'day' || !input.value || !input.form) return;
  navigate(formQuery(input.form));
}

function onSubmit(e) {
  const form = e.target;
  if (!(form instanceof HTMLFormElement) || !form.hasAttribute('data-nav')) return;
  e.preventDefault();
  navigate(formQuery(form));
}

/** Click the #view link matching `selector`, if it exists. */
export function follow(selector) {
  const a = document.querySelector('#view ' + selector);
  if (a && a.tagName === 'A') a.click();
}

/** The traces shown, top to bottom: those of rows the filter hides, or in a closed group, are left out. */
export function traces() {
  return [...document.querySelectorAll('#view .row:not([hidden]) wr-chart')]
    .filter(t => !t.closest('details.group:not([open])'));
}

function onKey(e) {
  if (e.target instanceof HTMLInputElement || e.metaKey || e.ctrlKey || e.altKey) return;
  // No trace focused (a focused one takes its own arrows): Down selects the first, Up the last.
  if ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && !e.shiftKey) {
    const all = traces();
    const t = e.key === 'ArrowDown' ? all[0] : all[all.length - 1];
    if (t) { e.preventDefault(); t.focus(); }
  }
  // Previous / next day, week or month, whichever the view shows.
  else if (e.key === 'ArrowLeft') follow('a[aria-label^="Previous "]');
  else if (e.key === 'ArrowRight') follow('a[aria-label^="Next "]');
  // Escape collapses the open domains (dropping any selected bar); only - zooms out. A Domains
  // button focused by the click that opened them lets go, so the key press does not show its
  // focus ring and hint once they close.
  else if (e.key === 'Escape') {
    const toggle = document.querySelector('#view .row.open a.toggle');
    follow('.row.open a.toggle');
    if (toggle && document.activeElement === toggle) toggle.blur();
  }
  else if (e.key === '-') follow('a[data-key="-"]');
}

/** True when the view is the rolling last 24 h: no day, no moved range, no zoom, no week or month
 *  (the current week or month is not refetched every minute: a month is heavy for the Pi). */
function isLive() {
  const params = new URLSearchParams(window.location.search);
  return !!document.getElementById('view') && !['day', 'base', 'from', 'range'].some(k => params.has(k));
}

// The live view refetches itself every REFRESH_MS while it is on screen. The
// count restarts with every navigation, so a refresh never lands just after
// one; a refresh due while the tab is hidden waits until it is shown again.
// #refresh, a hairline along the header's rule, fills over the count.
const REFRESH_MS = 60000;
let refreshTimer = 0;
let refreshDue = false;

function scheduleRefresh() {
  clearTimeout(refreshTimer);
  refreshDue = false;
  const live = isLive();
  const bar = document.getElementById('refresh');
  if (bar) {
    bar.hidden = !live;
    bar.style.animationDuration = REFRESH_MS + 'ms';
    // Restart the fill: drop the animation, flush styles, put it back.
    bar.classList.remove('running');
    void bar.offsetWidth;
    if (live) bar.classList.add('running');
  }
  if (live) refreshTimer = setTimeout(refreshLive, REFRESH_MS);
}

function refreshLive() {
  if (!isLive()) return;
  if (document.hidden) refreshDue = true;
  else navigate(currentQuery(), 'none');
}

export function install() {
  document.addEventListener('click', onClick);
  document.addEventListener('change', onDateChange);
  document.addEventListener('submit', onSubmit);
  document.addEventListener('keydown', onKey);
  window.addEventListener('popstate', () => navigate(currentQuery(), 'none'));
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && refreshDue) navigate(currentQuery(), 'none');
  });
  scheduleRefresh();
}
