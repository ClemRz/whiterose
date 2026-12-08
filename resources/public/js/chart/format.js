// Numbers, plurals, escaping and times as the page writes them: the trace
// tooltip, the axis reading, the keyboard readout and the domain explainer.
// Times are in the view's zone (#view's data-zone), the one the server
// computes the axis ticks in; a date with no zone is the browser's.

export const DAY = 86400;

export const fmtNum = n => n.toLocaleString();
export const plural = (n, word) => `${fmtNum(n)} ${word}${n === 1 ? '' : 's'}`;
export const esc = s => String(s).replace(/[&<>"]/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;'})[c]);

/** "Dec 2, 2026": a date in the browser's zone, as the domain explainer dates its data. */
export const fmtDate = t => new Date(t * 1000).toLocaleDateString(undefined, {year: 'numeric', month: 'short', day: 'numeric'});

let timeFormats = {};
/** The time formats of `zone`, made once for the last zone asked. */
export function formats(zone) {
  if (!timeFormats[zone]) {
    timeFormats = {
      [zone]: {
        dt: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        hm: new Intl.DateTimeFormat(undefined, {timeZone: zone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        whm: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'}),
        day: new Intl.DateTimeFormat(undefined, {timeZone: zone, weekday: 'short', month: 'short', day: 'numeric'}),
      },
    };
  }
  return timeFormats[zone];
}
const dateOf = t => new Date(t * 1000);
/** "Mon, Nov 30", or "Mon, Nov 30 – Wed, Dec 2", when [t, t + span) is whole local days; else null. */
function fmtDays(f, t, span) {
  if (span < DAY - 3600 || f.hm.format(dateOf(t)) !== '00:00' || f.hm.format(dateOf(t + span)) !== '00:00') return null;
  return span <= DAY + 3600 ? f.day.format(dateOf(t)) : `${f.day.format(dateOf(t))} – ${f.day.format(dateOf(t + span - 1))}`;
}
/** The time of [t, t + span) in the tooltip: dated, the day itself for whole days. */
export function fmtWhen(zone, t, span) {
  const f = formats(zone);
  const days = fmtDays(f, t, span);
  if (days) return days;
  const start = f.dt.format(dateOf(t));
  if (span <= 60) return start;
  return span > DAY ? `${start} – ${f.dt.format(dateOf(t + span))}` : `${start}–${f.hm.format(dateOf(t + span))}`;
}
/** The time of [t, t + span) on the axis and for screen readers; `dated` (a view longer than a day) adds the weekday. */
export function fmtHM(zone, t, span, dated = false) {
  const f = formats(zone);
  const days = fmtDays(f, t, span);
  if (days) return days;
  const start = (dated ? f.whm : f.hm).format(dateOf(t));
  return span <= 60 ? start : `${start}–${f.hm.format(dateOf(t + span))}`;
}
/** Whether `view` spans more than a day (25 hours, a daylight-saving day). */
export const longView = view => view.to - view.from > DAY + 3600;
