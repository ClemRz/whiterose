// A trace's marks, as the server writes them in its data-* attributes
// (whiterose.view.trace-marks): entries joined by ";", fields by "|", the label
// last (it may hold "|" itself). Entries with a bad time or no label are
// left out.
//
//   data-picks                            "unixSeconds|kind|label;..."
//   data-unusual, data-quiet, data-retries  "from|to|label;..."

/** data-picks: "unixSeconds|kind|label;..." (whiterose.view.trace-marks) → [{t, kind, label}], sorted by time. */
export function parsePicks(raw) {
  if (!raw) return [];
  return raw.split(';').map(entry => {
    const [t, kind, ...rest] = entry.split('|');
    return {t: Number(t), kind: (kind || '').trim(), label: rest.join('|').trim()};
  }).filter(p => Number.isFinite(p.t) && p.label).sort((a, b) => a.t - b.t);
}

/** data-unusual, data-quiet, data-retries: "from|to|label;..." (whiterose.view.trace-marks)
 *  → [{t0, t1, label}], sorted by time. */
export function parseSpans(raw) {
  if (!raw) return [];
  return raw.split(';').map(entry => {
    const [t0, t1, ...rest] = entry.split('|');
    return {t0: Number(t0), t1: Number(t1), label: rest.join('|').trim()};
  }).filter(u => Number.isFinite(u.t0) && Number.isFinite(u.t1) && u.t1 > u.t0 && u.label).sort((a, b) => a.t0 - b.t0);
}
