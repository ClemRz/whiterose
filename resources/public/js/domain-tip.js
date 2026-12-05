// What a domain is for: hovering (or focusing, or tapping) a domain in a
// device's lists opens a card from GET /domain-info: the service, company and
// category Ghostery's TrackerDB lists for it, and web search links. Nothing
// is sent to a search engine unless a link is clicked. The card stays open
// while the pointer is over it, so its links work.
//
// A domain in the lists is a link to the devices that look it up (the
// pivot); the card links there too, and to all of its TrackerDB company. On
// touch, the first tap on a domain opens its card and a second one follows it.

const SHOW_DELAY = 350, HIDE_DELAY = 250;
const answers = new Map();             // domain -> Promise of the JSON answer
let tip = null, current = null, showTimer = 0, hideTimer = 0, pointerType = '';

function el(tag, attrs = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  for (const c of children) if (c != null) e.append(c);
  return e;
}

const external = (href, text) =>
  /^https?:\/\//i.test(href || '') ? el('a', {href, target: '_blank', rel: 'noopener noreferrer'}, text) : null;

const searchLinks = q => el('span', {class: 'links'},
  external('https://duckduckgo.com/?q=' + encodeURIComponent(q), 'DuckDuckGo ↗'), ' · ',
  external('https://www.google.com/search?q=' + encodeURIComponent(q), 'Google ↗'));

// The pivot links keep the view's window and filters (#view's data-pivot-base).
const pivotHref = (key, value) =>
  '/' + (document.getElementById('view')?.dataset.pivotBase || '?') + key + '=' + encodeURIComponent(value);
const pivotLink = (key, value, text) => el('a', {href: pivotHref(key, value), 'data-nav': ''}, text);

function pivotBlock(domain, t) {
  return el('p', {class: 'dt-pivot'}, 'Devices: ', pivotLink('domain', domain, 'that looked it up'),
            t && t['company-id'] && t.company ? ' · ' : null,
            t && t['company-id'] && t.company ? pivotLink('company', t['company-id'], `that reached ${t.company}`) : null);
}

const day = t => new Date(t * 1000).toLocaleDateString(undefined, {year: 'numeric', month: 'short', day: 'numeric'});

function lookup(domain) {
  if (!answers.has(domain)) {
    const p = fetch('/domain-info?d=' + encodeURIComponent(domain), {headers: {Accept: 'application/json'}})
      .then(r => r.json().then(body => (r.ok ? body : {error: body.error || `HTTP ${r.status}`})))
      .catch(() => ({error: 'whiterose did not answer.'}));
    // Errors are not kept: hovering again retries.
    p.then(a => { if (a.error) answers.delete(domain); });
    answers.set(domain, p);
  }
  return answers.get(domain);
}

function trackerBlock(domain, t) {
  const company = t.company && t.company !== t.service ? t.company : null;
  return [
    el('p', {class: 'dt-title'},
       el('strong', {}, t.service), t.category ? el('span', {class: 'dt-cat'}, t.category) : null),
    company || t.country ? el('p', {class: 'muted'}, [company && `by ${company}`, t.country].filter(Boolean).join(' · ')) : null,
    t['category-description'] ? el('p', {class: 'muted'}, t['category-description']) : null,
    t['company-description'] ? el('p', {}, t['company-description']) : null,
    t.matched !== domain ? el('p', {class: 'muted'}, `Listed under ${t.matched}.`) : null,
    external(t['service-url'] || t['company-url'], 'Website ↗'),
  ];
}

function render(domain, a) {
  const body = [];
  if (!a) body.push(el('p', {class: 'muted'}, 'Looking up…'));
  else if (a.error) body.push(el('p', {}, a.error));
  else if (a.local) body.push(el('p', {}, a.local), pivotBlock(domain, null));
  else {
    body.push(...(a.tracker ? trackerBlock(domain, a.tracker)
                            : [el('p', {class: 'muted'}, a.source ? 'Not in Ghostery\'s tracker database.'
                                                                  : 'The tracker database is not downloaded yet.')]));
    body.push(pivotBlock(domain, a.tracker));
    body.push(el('div', {class: 'dt-search'}, 'Search: ', searchLinks(domain),
                 a.parent ? el('span', {}, el('br'), `${a.parent}: `, searchLinks(a.parent)) : null));
  }
  if (a && a.source && !a.local) {
    body.push(el('p', {class: 'dt-src'}, 'Data: ',
                 external('https://github.com/ghostery/trackerdb', 'Ghostery TrackerDB'),
                 ` (CC BY-NC-SA 4.0), ${day(a.source['imported-at'])}`));
  }
  tip.replaceChildren(el('div', {class: 'dt-head'}, el('code', {}, domain)), ...body.filter(Boolean));
}

function place(target) {
  const r = target.getBoundingClientRect(), w = tip.offsetWidth, h = tip.offsetHeight;
  const left = Math.max(8, Math.min(r.left, window.innerWidth - w - 8));
  const below = r.bottom + 6, above = r.top - h - 6;
  tip.style.left = left + 'px';
  tip.style.top = (below + h <= window.innerHeight - 8 || above < 8 ? below : above) + 'px';
}

function show(target) {
  clearTimeout(hideTimer);
  const domain = target.textContent.trim();
  if (current === target && tip.style.display === 'block') return;
  current = target;
  target.setAttribute('aria-describedby', 'dtip');
  render(domain, null);
  tip.style.display = 'block';
  place(target);
  lookup(domain).then(a => {
    if (current !== target) return;
    render(domain, a);
    place(target);
  });
}

function hide() {
  clearTimeout(showTimer); clearTimeout(hideTimer);
  if (current) current.removeAttribute('aria-describedby');
  current = null;
  if (tip) tip.style.display = 'none';
}

const domainOf = e => e.target.closest && e.target.closest('.domains .domain');

export function install() {
  tip = el('div', {id: 'dtip', role: 'region', 'aria-label': 'What this domain is for'});
  document.body.append(tip);

  document.addEventListener('pointerover', e => {
    const d = domainOf(e);
    if (d) {
      clearTimeout(showTimer); clearTimeout(hideTimer);
      showTimer = setTimeout(() => show(d), current ? 0 : SHOW_DELAY);
    } else if (tip.contains(e.target)) clearTimeout(hideTimer);
  });
  document.addEventListener('pointerout', e => {
    if (domainOf(e) || tip.contains(e.target)) {
      clearTimeout(showTimer);
      hideTimer = setTimeout(hide, HIDE_DELAY);
    }
  });
  document.addEventListener('pointerdown', e => { pointerType = e.pointerType; }, true);
  document.addEventListener('keydown', () => { pointerType = ''; }, true);
  // Capture, so a first tap is stopped before navigation (navigate.js) follows the link.
  document.addEventListener('click', e => {
    const d = domainOf(e);
    if (d) {
      const showing = current === d && tip.style.display === 'block';
      if (d.tagName === 'A' && (pointerType !== 'touch' || showing)) hide();     // followed: the view changes
      else { e.preventDefault(); show(d); }
    } else if (tip.contains(e.target)) {
      if (e.target.closest('a[data-nav]')) hide();
    } else hide();
  }, true);
  document.addEventListener('focusin', e => { const d = domainOf(e); if (d) show(d); });
  document.addEventListener('focusout', e => {
    if (domainOf(e) && !(e.relatedTarget && tip.contains(e.relatedTarget))) hideTimer = setTimeout(hide, HIDE_DELAY);
  });
  document.addEventListener('keydown', e => { if (e.key === 'Escape' && current) { hide(); e.stopImmediatePropagation(); } }, true);
  window.addEventListener('scroll', e => { if (!tip.contains(e.target)) hide(); }, true);
  window.addEventListener('resize', hide);
}
