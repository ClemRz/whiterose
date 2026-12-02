// Navigation: the address bar is the whole view state.
//
// Every control in #view is a plain link (or a GET form) so the page works
// without JavaScript. This module turns them into in-place updates: it writes
// the address bar (push or replace), then dispatches `wr-navigate` on <body>,
// whose Datastar expression fetches /view for that query and patches #view.
// Back and Forward re-dispatch for the address bar's query without writing it.

export const NAVIGATE_EVENT = 'wr-navigate';

/** Show the view for query string `q` ('' or '?day=...'). mode: 'push' | 'replace' | 'none'. */
export function navigate(q, mode = 'push') {
  const url = '/' + (q || '');
  const current = window.location.pathname + window.location.search;
  if (mode === 'push' && url !== current) history.pushState(null, '', url);
  else if (mode === 'replace') history.replaceState(null, '', url);
  document.body.dispatchEvent(new CustomEvent(NAVIGATE_EVENT, {detail: {q: q || ''}}));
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

function onDateChange(e) {
  const input = e.target;
  if (!(input instanceof HTMLInputElement) || input.name !== 'day' || !input.value) return;
  const open = new URLSearchParams(window.location.search).get('open');
  navigate('?day=' + encodeURIComponent(input.value) + (open ? '&open=' + encodeURIComponent(open) : ''));
}

/** Click the #view link matching `selector`, if it exists. */
export function follow(selector) {
  const a = document.querySelector('#view ' + selector);
  if (a && a.tagName === 'A') a.click();
}

function onKey(e) {
  if (e.target instanceof HTMLInputElement || e.metaKey || e.ctrlKey || e.altKey) return;
  if (e.key === 'ArrowLeft') follow('a[aria-label="Previous day"]');
  else if (e.key === 'ArrowRight') follow('a[aria-label="Next day"]');
  else if (e.key === 'Escape' || e.key === '-') follow('a[title^="Zoom out"]');
}

/** True when the view is the rolling last 24 h, unzoomed. */
function isLive() {
  const v = document.getElementById('view');
  return v && v.dataset.zoomed === 'false' && !new URLSearchParams(window.location.search).has('day');
}

export function install() {
  document.addEventListener('click', onClick);
  document.addEventListener('change', onDateChange);
  document.addEventListener('keydown', onKey);
  window.addEventListener('popstate', () => navigate(currentQuery(), 'none'));
  // Keep the rolling view current while it is on screen.
  setInterval(() => { if (isLive() && !document.hidden) navigate(currentQuery(), 'none'); }, 60000);
}
