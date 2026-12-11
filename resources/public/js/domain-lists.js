// Ordering and filtering the open device's lists: Blocked, Allowed, First
// looked up and Companies first reached, all four at once, from the small
// control at the top of the domains panel (breakdown.clj's `list-tools`).
//
// In the page only: nothing goes in the URL, and without JavaScript the
// control is hidden and the lists stay as the server lists them. Opening
// another device's panel starts again as listed, unfiltered; the live
// view's refresh morphs the panel back to the server's lists, so what was
// chosen is drawn again after every patch.
//
// Each row carries its place, name, lookups, site and company (`list-row`);
// domain-lists/order.js decides the order, the groups and the matches.

import {flatOrder, groupRows, grouped, matches, normalize, sortRows} from './domain-lists/order.js';
import {fmtNum, plural} from './chart/format.js';

const fresh = key => ({key, order: 'listed', q: '', open: false, groups: new Set()});
let state = fresh(null);
let observer = null;

function el(tag, cls, ...children) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  for (const c of children) if (c != null) e.append(c);
  return e;
}

const rowOf = li => ({
  li, i: Number(li.dataset.i), name: li.dataset.name || '', n: Number(li.dataset.n) || 0,
  site: li.dataset.site, company: li.dataset.company, via: li.dataset.via,
});

/** Show the rows of `rows` that match `q`; the number shown. */
function filterRows(rows, q) {
  let shown = 0;
  for (const r of rows) { r.li.hidden = !matches(r, q); if (!r.li.hidden) shown++; }
  return shown;
}

/** A group of domains as a closed <details>, like the reverse lookups' line; a filter opens the
 *  groups it matches, else it is open when it was left open. */
function groupItem(box, g, q, caret) {
  const id = `${box.dataset.heading}|${state.order}|${g.key}`;
  const shown = filterRows(g.rows, q);
  const details = el('details', null,
    el('summary', null,
       el('span', null, caret.cloneNode(true), `${g.key} · ${plural(g.rows.length, 'domain')}`),
       el('span', 'n', fmtNum(g.n))),
    el('ol', null, ...g.rows.map(r => r.li)));
  details.open = q ? shown > 0 : state.groups.has(id);
  details.addEventListener('toggle', () => {
    if (normalize(state.q)) return;          // a filter's opening is not remembered
    if (details.open) state.groups.add(id); else state.groups.delete(id);
  });
  const li = el('li', `fold ${state.order}`, details);
  li.hidden = !!q && shown === 0;
  return {li, shown};
}

/** Draw one list (`.domains[data-list]`) in the chosen order and filter, from its rows wherever
 *  an earlier drawing left them. */
function drawList(box, caret) {
  const kind = box.dataset.list;
  const ol = box.querySelector(':scope > ol');
  if (!ol) return;
  const fold = ol.querySelector(':scope > li.reverse');
  const rows = [...ol.querySelectorAll('li[data-i]')].filter(li => !li.closest('li.reverse')).map(rowOf);
  const q = normalize(state.q);
  let shown = 0;
  const items = [];
  if (grouped(state.order, kind)) {
    for (const g of groupRows(rows, state.order)) {
      const {li, shown: s} = groupItem(box, g, q, caret);
      items.push(li);
      shown += s;
    }
  } else {
    const sorted = sortRows(rows, flatOrder(state.order), kind);
    shown += filterRows(sorted, q);
    items.push(...sorted.map(r => r.li));
  }
  if (fold) {
    const inner = fold.querySelector('ol');
    const revRows = sortRows([...inner.querySelectorAll(':scope > li[data-i]')].map(rowOf), flatOrder(state.order), kind);
    const s = filterRows(revRows, q);
    inner.replaceChildren(...revRows.map(r => r.li));
    fold.hidden = !!q && s === 0;
    if (q) fold.querySelector('details').open = s > 0;
    shown += s;
    items.push(fold);
  }
  ol.replaceChildren(...items);
  let none = box.querySelector(':scope > p.nomatch');
  if (q && shown === 0) {
    if (!none) { none = el('p', 'none nomatch', 'No match.'); ol.after(none); }
  } else if (none) none.remove();
}

/** Draw the control and the four lists from `state`; a panel of another device starts afresh. */
function draw() {
  const panel = document.querySelector('.panel');
  const tools = panel?.querySelector('.list-tools');
  if (!tools) { state = fresh(null); return; }
  if (panel.id !== state.key) state = fresh(panel.id);
  observer?.disconnect();
  try {
    const toggle = tools.querySelector('.tools-toggle');
    const pop = tools.querySelector('.tools-pop');
    const input = tools.querySelector('.list-filter');
    toggle.setAttribute('aria-expanded', String(state.open));
    pop.hidden = !state.open;
    tools.querySelectorAll('input[name="list-order"]').forEach(r => { r.checked = r.value === state.order; });
    if (document.activeElement !== input && input.value !== state.q) input.value = state.q;
    const caret = tools.querySelector('template.caret').content.firstElementChild;
    panel.querySelectorAll('.domains[data-list]').forEach(box => drawList(box, caret));
  } finally {
    observe();
  }
}

function observe() {
  const main = document.querySelector('main');
  if (main) observer.observe(main, {childList: true, subtree: true});
}

let pending = 0;
const drawSoon = () => { cancelAnimationFrame(pending); pending = requestAnimationFrame(draw); };

function setOpen(open, {focus} = {}) {
  state.open = open;
  draw();
  const tools = document.querySelector('.panel .list-tools');
  if (open && focus) tools?.querySelector('.list-filter')?.focus();
  if (!open && focus) tools?.querySelector('.tools-toggle')?.focus();
}

function onClick(e) {
  const t = e.target instanceof Element ? e.target : null;
  if (!t) return;
  if (t.closest('.list-tools .tools-toggle')) { setOpen(!state.open, {focus: !state.open}); return; }
  if (state.open && !t.closest('.list-tools')) setOpen(false);
}

function onKey(e) {
  if (e.key !== 'Escape' || !state.open) return;
  if (!(e.target instanceof Element) || !e.target.closest('.list-tools')) return;
  // Esc closes the popover only: the open domains (navigate.js) stay open.
  e.preventDefault();
  e.stopImmediatePropagation();
  setOpen(false, {focus: true});
}

function onInput(e) {
  const t = e.target;
  if (!(t instanceof HTMLInputElement) || !t.closest('.panel .list-tools')) return;
  if (t.name === 'list-order') state.order = t.value;
  else if (t.classList.contains('list-filter')) state.q = t.value;
  else return;
  draw();
}

export function install() {
  observer = new MutationObserver(drawSoon);
  document.addEventListener('click', onClick);
  document.addEventListener('keydown', onKey, true);
  document.addEventListener('input', onInput);
  document.addEventListener('change', onInput);
  draw();
}
