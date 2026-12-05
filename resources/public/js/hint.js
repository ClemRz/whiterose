// Static hints: a trigger and its sibling `.hint-tip` in a `.hint` wrapper
// (pages.clj's `hint`). CSS shows a hint while its trigger is hovered or
// focused and while the hint itself is hovered, without JavaScript. This
// module adds what CSS cannot (WCAG 1.4.13):
//
// - Esc hides the hint on show without moving focus; it shows again once
//   the pointer and focus have left its trigger.
// - A second click or tap on a trigger that is not a control toggles its
//   hint (the first one focuses it, which shows it).
// - Placement: a hint opens under its trigger, from its start edge; when
//   that would leave the viewport (or a scrolling list it is in), it moves
//   to the end edge or above, by class, and when neither edge fits it slides
//   into the room by a rule in a constructable stylesheet (no style
//   attributes under the CSP).
//
// Every listener is on the document, so hints in a view patched by
// navigation (navigate.js) need nothing re-installed.

const HIDDEN = 'hint-hidden', END = 'hint-end', UP = 'hint-up';
const MARGIN = 8;

const tipOf = wrap => wrap && wrap.querySelector(':scope > .hint-tip');
const shown = wrap => { const t = tipOf(wrap); return !!t && getComputedStyle(t).display !== 'none'; };
const wrapOf = node => (node instanceof Element ? node.closest('.hint') : null);

/** The rectangle a hint must stay in: the viewport, cut by any ancestor that clips its overflow. */
function room(wrap) {
  let r = {left: MARGIN, top: MARGIN, right: window.innerWidth - MARGIN, bottom: window.innerHeight - MARGIN};
  for (let a = wrap.parentElement; a && a !== document.body; a = a.parentElement) {
    const s = getComputedStyle(a);
    if (s.overflowX === 'visible' && s.overflowY === 'visible') continue;
    const b = a.getBoundingClientRect();
    r = {left: Math.max(r.left, b.left), top: Math.max(r.top, b.top),
         right: Math.min(r.right, b.right), bottom: Math.min(r.bottom, b.bottom)};
  }
  return r;
}

/** Moves a shown hint to the side of its trigger that keeps it inside `room`. Hints whose region
 *  anchors them elsewhere (a static wrapper, as in the scrolling tag row) are left to CSS. */
function place(wrap) {
  const tip = tipOf(wrap);
  if (!tip || !shown(wrap) || getComputedStyle(wrap).position === 'static') return;
  wrap.classList.remove(END, UP);
  unshift();
  const r = room(wrap);
  let t = tip.getBoundingClientRect();
  if (t.right > r.right) {
    wrap.classList.add(END);
    // Flush with the trigger's end edge it would cross the start instead: keep the side that fits better.
    const e = tip.getBoundingClientRect();
    if (e.left < r.left && r.left - e.left > t.right - r.right) wrap.classList.remove(END);
  }
  t = tip.getBoundingClientRect();
  if (t.bottom > r.bottom) {
    wrap.classList.add(UP);
    if (tip.getBoundingClientRect().top < r.top) wrap.classList.remove(UP);
  }
  // Wider than the room on either side of its trigger (a phone): slide it into the room.
  t = tip.getBoundingClientRect();
  if (t.left < r.left || t.right > r.right) {
    wrap.classList.remove(END);
    const w = wrap.getBoundingClientRect();
    const left = Math.max(r.left, Math.min(w.left, r.right - t.width)) - w.left;
    shift(tip, left);
  }
}

// A hint slid into the room is placed by one rule in a constructable stylesheet, which the CSP
// allows (no style attributes); it holds the hint shown last only.
let shiftSheet = null;
function shift(tip, left) {
  if (!shiftSheet) {
    shiftSheet = new CSSStyleSheet();
    document.adoptedStyleSheets = [...document.adoptedStyleSheets, shiftSheet];
  }
  shiftSheet.replaceSync(`#${CSS.escape(tip.id)} { left: ${Math.round(left)}px; right: auto; }`);
}
const unshift = () => { if (shiftSheet) shiftSheet.replaceSync(''); };

/** Places `wrap`'s hint once the style for its new state (hover, focus) applies, before it paints. */
const placeSoon = wrap => requestAnimationFrame(() => place(wrap));

let pressedFocused = null;   // the trigger that already had focus when it was pressed

function onPointerDown(e) {
  const wrap = wrapOf(e.target);
  const trigger = wrap && wrap.firstElementChild;
  pressedFocused = trigger && trigger.contains(e.target) && document.activeElement === trigger ? trigger : null;
}

function onClick(e) {
  const wrap = wrapOf(e.target);
  if (!wrap) return;
  const trigger = wrap.firstElementChild;
  // Controls do what they do; only marks (focusable for their hint) toggle it.
  if (!trigger.contains(e.target) || !trigger.hasAttribute('tabindex')) return;
  if (pressedFocused === trigger) wrap.classList.toggle(HIDDEN);
  else wrap.classList.remove(HIDDEN);
  pressedFocused = null;
  placeSoon(wrap);
}

function onKeyDown(e) {
  if (e.key !== 'Escape') return;
  // A hint shows only while its wrapper is hovered or its trigger focused.
  const open = [...document.querySelectorAll('.hint:hover'), wrapOf(document.activeElement)]
    .filter(w => w && !w.classList.contains(HIDDEN) && shown(w));
  if (!open.length) return;
  open.forEach(w => w.classList.add(HIDDEN));
  // Open domains take Esc on the same press: their Domains button keeps focus once clicked, so
  // its hint is nearly always showing, and Esc must not need pressing twice to collapse them.
  if (document.querySelector('#view .row.open a.toggle')) return;
  // Otherwise Esc dismisses the hint and nothing else (not a trace's cursor).
  e.preventDefault();
  e.stopImmediatePropagation();
}

/** A dismissed hint may show again once neither the pointer nor focus is on it. */
function release(wrap) {
  if (wrap && wrap.classList.contains(HIDDEN) && !wrap.matches(':hover') && !wrap.contains(document.activeElement)) {
    wrap.classList.remove(HIDDEN);
  }
}

export function install() {
  document.addEventListener('pointerover', e => { const w = wrapOf(e.target); if (w) placeSoon(w); });
  document.addEventListener('focusin', e => { const w = wrapOf(e.target); if (w) placeSoon(w); });
  document.addEventListener('pointerout', e => {
    const w = wrapOf(e.target);
    if (w && !w.contains(e.relatedTarget)) release(w);
  });
  document.addEventListener('focusout', e => {
    const w = wrapOf(e.target);
    if (w) setTimeout(() => release(w), 0);
  });
  document.addEventListener('pointerdown', onPointerDown, true);
  document.addEventListener('click', onClick);
  // Capture, ahead of the page's and the traces' own Esc.
  document.addEventListener('keydown', onKeyDown, true);
}
