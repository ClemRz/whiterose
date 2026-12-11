// How the open device's lists of domains and companies are ordered,
// grouped and filtered (domain-lists.js draws it). Pure: rows in, rows out.
//
// A row is what breakdown.clj's `list-row` puts in its data-* attributes:
// {i, name, n, site, company, via}: its place as listed, its name, its
// lookups in the window, and for a domain its site (registrable domain) and
// its TrackerDB company's name, or for a company the domain it was reached
// via. A list holds "domains" or "companies".

/** The orders, the first as the server lists them. */
export const ORDERS = ['listed', 'busiest', 'az', 'site', 'company'];

/** The name of the group of domains TrackerDB lists under no company. */
export const NO_COMPANY = 'Not in TrackerDB';

/** A domain's sort key with its labels reversed, so a site's subdomains sit together:
 *  "a.example.com" -> "com.example.a". */
export const labelKey = name => String(name).toLowerCase().replace(/\.$/, '').split('.').reverse().join('.');

const byPlace = (a, b) => a.i - b.i;
const byName = (a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
const byBusiest = (a, b) => b.n - a.n || byName(a, b);

/** `rows` in `order`, ungrouped: as listed, busiest first (ties by name), or A–Z (domains by
 *  reversed labels, companies by name). A new array. */
export function sortRows(rows, order, kind) {
  const out = [...rows];
  if (order === 'busiest') return out.sort(byBusiest);
  if (order === 'az') {
    const key = kind === 'companies' ? r => r.name.toLowerCase() : r => labelKey(r.name);
    return out.sort((a, b) => {
      const ka = key(a), kb = key(b);
      return ka < kb ? -1 : ka > kb ? 1 : byPlace(a, b);
    });
  }
  return out.sort(byPlace);
}

/** Whether `order` puts a list of `kind` in groups: Site and Company group domains; a list of
 *  companies has one row per company, so it stays flat, busiest first. */
export const grouped = (order, kind) => kind === 'domains' && (order === 'site' || order === 'company');

/** The groups of domain `rows` under `order` (site or company): [{key, rows, n}], busiest
 *  first (ties by key), each group's rows busiest first; domains with no company go under
 *  NO_COMPANY, last. */
export function groupRows(rows, order) {
  const keyOf = r => (order === 'site' ? (r.site || r.name) : (r.company || NO_COMPANY));
  const groups = new Map();
  for (const r of rows) {
    const k = keyOf(r);
    if (!groups.has(k)) groups.set(k, {key: k, rows: [], n: 0});
    const g = groups.get(k);
    g.rows.push(r);
    g.n += r.n;
  }
  const last = g => (order === 'company' && g.key === NO_COMPANY ? 1 : 0);
  return [...groups.values()]
    .map(g => ({...g, rows: g.rows.sort(byBusiest)}))
    .sort((a, b) => last(a) - last(b) || b.n - a.n || (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));
}

/** The order of rows drawn flat under `order`: a grouping order draws the rows it does not
 *  group (a list of companies, the folded reverse lookups) busiest first. */
export const flatOrder = order => (order === 'site' || order === 'company' ? 'busiest' : order);

/** The text filter, trimmed and lower-cased; '' keeps every row. */
export const normalize = q => String(q || '').trim().toLowerCase();

/** Whether `row` matches the normalized filter `q`: a substring of its name, its company or
 *  the domain it was reached via, ignoring case. */
export function matches(row, q) {
  if (!q) return true;
  return [row.name, row.company, row.via].some(s => s && s.toLowerCase().includes(q));
}
