---
name: whiterose
description: A home network's DNS lookups per device, per minute, read as a drum record.
colors:
  drum-paper: "#f1f2ef"
  paper-light: "#fafbf9"
  trace-ink: "#161a1f"
  ink-secondary: "#4d525a"
  ink-muted: "#5f646b"
  hairline: "#d3d6d0"
  rule-strong: "#80858b"
  allowed-blue: "#2b5fa8"
  blocked-orange: "#c06a12"
  other-grey: "#868a8f"
  not-fetched: "#c9ccc6"
  red-pen: "#c0262d"
  focus: "#2b5fa8"
  drum-paper-night: "#101317"
  paper-night: "#171b21"
  trace-ink-night: "#e8eaec"
  ink-secondary-night: "#b4b9bf"
  ink-muted-night: "#8b9097"
  hairline-night: "#262b32"
  rule-strong-night: "#6b7179"
  allowed-blue-night: "#6c9be0"
  blocked-orange-night: "#e0923c"
  other-grey-night: "#7d8288"
  not-fetched-night: "#353b42"
  red-pen-night: "#f05a5f"
  focus-night: "#8fb4ec"
typography:
  display:
    fontFamily: "Archivo, system-ui, -apple-system, Segoe UI, sans-serif"
    fontSize: "22px"
    fontWeight: 700
    lineHeight: 1
    letterSpacing: "-0.025em"
  headline:
    fontFamily: "Archivo, system-ui, -apple-system, Segoe UI, sans-serif"
    fontSize: "16.5px"
    fontWeight: 700
    lineHeight: "22px"
    letterSpacing: "-0.01em"
  title:
    fontFamily: "Archivo, system-ui, -apple-system, Segoe UI, sans-serif"
    fontSize: "13px"
    fontWeight: 600
    lineHeight: 1.4
  body:
    fontFamily: "Archivo, system-ui, -apple-system, Segoe UI, sans-serif"
    fontSize: "13px"
    fontWeight: 400
    lineHeight: 1.4
    fontFeature: "tnum"
  label:
    fontFamily: "Archivo, system-ui, -apple-system, Segoe UI, sans-serif"
    fontSize: "12.5px"
    fontWeight: 500
    lineHeight: 1
  data:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, Menlo, monospace"
    fontSize: "12px"
    fontWeight: 400
    lineHeight: 1.4
  pick:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, Menlo, monospace"
    fontSize: "11px"
    fontWeight: 500
  axis:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, Menlo, monospace"
    fontSize: "10.5px"
    fontWeight: 400
rounded:
  none: "0px"
  control: "2px"
  pill: "11px"
spacing:
  xs: "4px"
  sm: "8px"
  md: "16px"
  lg: "24px"
  lead: "320px"
components:
  button:
    backgroundColor: "{colors.paper-light}"
    textColor: "{colors.trace-ink}"
    typography: "{typography.label}"
    rounded: "{rounded.control}"
    padding: "0 11px"
    height: "28px"
  button-on:
    backgroundColor: "{colors.trace-ink}"
    textColor: "{colors.drum-paper}"
    rounded: "{rounded.control}"
    height: "28px"
  button-disabled:
    textColor: "{colors.ink-muted}"
    rounded: "{rounded.control}"
    height: "28px"
  input:
    backgroundColor: "{colors.paper-light}"
    textColor: "{colors.trace-ink}"
    rounded: "{rounded.control}"
    padding: "0 8px"
    height: "28px"
  pill:
    backgroundColor: "{colors.paper-light}"
    textColor: "{colors.trace-ink}"
    rounded: "{rounded.pill}"
    padding: "0 8px"
    height: "22px"
  pill-on:
    backgroundColor: "{colors.trace-ink}"
    textColor: "{colors.drum-paper}"
    rounded: "{rounded.pill}"
    height: "22px"
  pill-flag:
    textColor: "{colors.red-pen}"
    rounded: "{rounded.pill}"
    height: "22px"
  pill-flag-on:
    backgroundColor: "{colors.red-pen}"
    textColor: "{colors.drum-paper}"
    rounded: "{rounded.pill}"
    height: "22px"
  domains-panel:
    backgroundColor: "{colors.paper-light}"
    textColor: "{colors.trace-ink}"
    rounded: "{rounded.none}"
    padding: "14px 24px 18px"
  tooltip:
    backgroundColor: "{colors.paper-light}"
    textColor: "{colors.trace-ink}"
    borderColor: "{colors.trace-ink}"
    typography: "{typography.body}"
    rounded: "{rounded.none}"
    padding: "6px 10px"
---

# Design System: whiterose

## Overview

**Creative North Star: "The Drum Record"**

whiterose reads like a helicorder drum: every device is a station's trace on one shared time axis, stacked top to bottom on cool paper, ruled by hairlines that run continuously down the page. The reader scans the stack, not a grid of tiles. Events are marked by hand in one red pen, and only where they earn it, so most rows carry no ink.

The world is dense and instrumental. Type is small (13px body) and figures are tabular; machine facts (MACs, IPs, times, the freshness line, axis labels, pick labels) are set in a monospace so they read as readings, not prose. Controls are square-ish and outlined in 1px rules; there are no shadows, no cards and no rounded panels. Colour is spent on data: three verdict series, a pale hatch for what was never fetched, and the pen.

The system rejects the category default of tile dashboards with equal-weight panels and stat cards. Figures live in the trace and in each chart's accessible label, not in a row of numbers above it.

**Key Characteristics:**
- One shared time axis; every row is a trace aligned to it through a fixed left column.
- Hairline grid at one device pixel, continuous from row to row.
- Blocked sits at the baseline, allowed above it, other on top.
- One red pen, for picks, unusual hours, retry bursts and their flags only.
- Archivo for the interface, JetBrains Mono for machine facts.
- 1px rules, 2px control corners, no shadows, no rounded panels.
- Light and dark follow the OS; both themes are contrast-audited.

## Colors

A cool, nearly colourless paper-and-ink ground with three data hues and a single red reserved for marks.

### Primary
- **Trace Ink** (trace-ink): primary text, the 1px rule under the header and the axis, the border of hovered controls, and the fill of a selected control or pill. In the canvas it draws the hover line and the drag-range edges (with an 8% ink wash between them), and, as a fainter 5% wash (`--quiet`, 6% paper ink in dark mode), a device's usually quiet hours.

### Secondary
- **Allowed Blue** (allowed-blue): the allowed share of each bar and of the share bar, the legend swatch, links inside the domain explainer, caret and accent colour for native inputs. The focus ring and the outline around the bar whose domains are listed use the same hue (focus).
- **Blocked Orange** (blocked-orange): the blocked share of each bar, always drawn first, at the baseline (at the left of the share bar). The direction contract named #d07a1c; it measured 2.7:1 on the drum paper, below the 3:1 graphics floor, so the shipped light value is darker. The night value was tuned to the same floor.
- **Other Grey** (other-grey): errors and unanswered lookups, stacked on top of allowed (after it in the share bar).

### Tertiary
- **Red Pen** (red-pen): picks drawn on the trace (a 1px capped tick and a mono label), the unusual-hours underline and the dashed retry-burst underline, the pick, unusual and retry lines in the hover tooltip, and the flag pills and facets ("Looked up home devices", "Unusual hours", "retries"). Nothing else.

### Neutral
- **Drum Paper** (drum-paper): the page ground, also the sticky toolbar's background so traces scroll under it cleanly.
- **Light Paper** (paper-light): control fills, the open domains panel, tooltips and the limits list.
- **Ink Secondary** (ink-secondary): freshness line, legend text, counts, notes.
- **Ink Muted** (ink-muted): placeholders, disabled text, pill counts, y-maximum and axis tick labels; still 4.5:1 on the ground.
- **Hairline** (hairline): the drum grid at each axis tick, row separators, the dashed y-maximum line, list dividers.
- **Rule Strong** (rule-strong): control and pill borders, the chart baseline and the axis line; 3:1 on the ground.
- **Not Fetched** (not-fetched): the stroke of the diagonal hatch over periods never fetched (5px spacing in the canvas; a 135-degree 1px-on-3px gradient in the legend swatch), so a gap never reads as zero.

Every token has a night counterpart (the `-night` keys), applied when the OS prefers dark unless `data-theme="light"` is set, or when `data-theme="dark"` is set.

### Named Rules
**The One Pen Rule.** Red pen marks only picks, unusual hours, retry bursts, and the flags and facets that lead to them ("Looked up home devices", "Unusual hours", "retries"). It is never a status colour, an error colour, a hover colour or a decoration.

**The Measured Contrast Rule.** Every text pair meets 4.5:1 and every series colour and control border meets 3:1 against the ground, in both themes. A colour that fails is darkened (or lightened at night) until it passes; the rule changes the value, never the threshold.

**The Baseline Rule.** Bars stack blocked, then allowed, then other, from the baseline up, so the blocked share is always read against the same edge.

## Typography

**Display Font:** Archivo (variable 100-900, self-hosted woff2, with system-ui fallback)
**Body Font:** Archivo
**Label/Mono Font:** JetBrains Mono 400 (self-hosted woff2, with ui-monospace fallback)

**Character:** A compact grotesque with tight negative tracking at the top end, paired with a plain mono for anything a machine produced. The pairing makes names read as names and addresses read as readings.

### Hierarchy
- **Display** (700, 22px, line-height 1, -0.025em): the lowercase wordmark only.
- **Headline** (700, 16.5px, 22px, -0.01em): device nicknames, truncated with an ellipsis rather than wrapped.
- **Title** (600, 13px): headings inside the domains panel, the selection line.
- **Body** (400, 13px, 1.4, tabular figures): base text; notes cap at 75ch.
- **Label** (500, 12.5px, line-height 1): buttons and inputs; pills and secondary text at 12px.
- **Data** (mono 400, 12px): MAC, IP, vendor line, freshness, range label, date inputs, domain names, tooltip times.
- **Pick** (mono 500, 11px): red-pen labels on the canvas. The y-maximum label is mono 400 at 9.5px.
- **Axis** (mono 400, 10.5px): time-axis tick labels and the hovered-instant reading.

### Named Rules
**The Machine Facts Rule.** Anything a machine produced (addresses, timestamps, counts on the trace, domains) is set in JetBrains Mono; anything a person named or reads as language is set in Archivo.

**The Tabular Rule.** Body figures are tabular (`font-variant-numeric: tabular-nums`) so counts and times align down the stack.

## Layout

A single column, full width, padded 24px each side (16px at 720px and below). The header row (wordmark with the GitHub link, freshness with the source lights, scale toggle, Fetch now) closes on a 1px ink rule. Below it a sticky toolbar (bleeding to the page edges, its hairline kept inside the padding) holds the Day / Week / Month switch, date navigation, the rolling 24 h link, the range label and the legend; a filter row (text filter, the All lookups / Names only switch, tag pills with counts, the order and grouping switches) sits between hairlines. A pivot adds its line under it (see Pivot). The page ends on a hairline footer, small and muted: the GitHub link, the limits disclosure (its list opening upward) and, with a password, Sign out at the far end.

The record is a two-column grid repeated per row: a fixed lead column (320px, 280px at 1100px and below) and the trace taking the rest, with a 16px column gap. The shared time axis uses the same grid, so its ticks align with every trace. The lead column holds the nickname with its Domains toggle, the mono address line and the tag pills. Traces are 80px tall (64px on narrow screens); rows are separated by hairlines. The open domains panel spans both columns and bleeds to the page edges.

At 1100px and below the freshness line drops to its own line under the wordmark and the controls. At 720px and below the grid collapses to one column: long labels swap for short ones (wide and narrow spans: "Own scale", "Shared scale", "Fetch now"), the axis lead hides, rows stack lead above trace, the tag row scrolls horizontally, and the chrome compresses so the first device row and its trace fit the first screen. On coarse pointers controls grow to 40px (pills and small toggles to 30px, with an invisible enlarged hit area so the row does not move).

Spacing runs on small steps: 4px and 8px inside controls and pill rows, 16px between columns, 24px page padding.

### Named Rules
**The Shared Axis Rule.** Every chart and the axis use the same left column width and the same horizontal padding; a new row type that breaks the alignment breaks the record.

**The Honest Column Rule.** When a bar is narrower than 2 device pixels, neighbouring bars share one drawn column. The column stands as tall as its busiest single bar, and its segments split that height by the column's summed blocked, allowed and other shares, so the blocked share stays honest. The y axis is per bar at every width: per minute in a day, per hour in a week, per day in a month. A column is never thinner than one device pixel and never paints over its neighbour.

**The Calendar Day Rule.** A month's bars are its local days, drawn between their midnights: a daylight-saving day is a 23- or 25-hour bar, as wide as it lasted, never a 24-hour bar that drifts an hour off the calendar.

## Elevation & Depth

Flat. There are no drop shadows anywhere. Depth is conveyed by tone and rule weight: the light paper surface lifts the open panel, tooltips and the limits list off the drum paper, and a 1px ink border marks the floating layers that matter most (domain explainer, limits list, panel bottom edge). The one `box-shadow` in the build is an inset 1px ring that thickens a border (a zoomed range control, a hovered flag pill); it is a stroke, not elevation.

### Named Rules
**The Paper Rule.** Surfaces are paper on paper. Separate them with a tone step and a 1px rule, never a shadow or blur.

## Shapes

Square-ish. Controls (buttons, inputs, segmented toggles) have a 2px corner; segmented groups square off their inner corners and overlap their borders by 1px. Pills are the only round shape: fully rounded at half their height (11px at 22px tall). Panels, tooltips, the limits list and the record itself have square corners. Borders are 1px throughout; a dashed pill border means a tag that is no longer current (stale). Icons are inline SVG strokes at 1.75px with square caps, 14px (carets 10px, tag kinds 12px).

## Components

### Buttons
Outlined, compact, ink on paper.
- **Shape:** 2px corner, 28px tall, 11px side padding; icon-only toolbar buttons are 32px square.
- **Default:** light paper fill, rule-strong 1px border, label type.
- **Hover:** border turns to trace ink (0.12s ease-out border and background when motion is allowed).
- **On / current:** ink fill with paper text (the active scale, Last 24 h when live). A zoomed view inside the live window gets an ink double border instead of a fill.
- **Disabled:** transparent, hairline border, muted text.
- **Toggle (Domains):** 20px tall, 6px padding, caret after the label; ink-filled while its panel is open.

### Chips
- **Style:** tag pills, 22px tall (20px inside a row), fully rounded, rule-strong border on light paper; the kind is a 12px icon (Wi-Fi arcs, two people for a group, a location pin for the Deco, whose names are rooms) named for screen readers, and it and the count are in muted ink. A name that comes from whiterose's settings rather than the Deco (group names, Isolated) is set in italics.
- **State:** selected pills fill with ink; stale pills use a dashed border; the flag pills and facets ("N local" with a magnifier, "Unusual hours", "N retries" with a circling arrow; the facets read "local" and "retries") are drawn in red pen, 600 weight on the card (outline at rest, pen fill when a facet is selected). The card's "Unusual hours" pill links to the device's domains in the first unusual span. Its retries pill zooms from the earliest retry burst to the latest, and its local pill from its first lookup of a home device to its last (whole minutes); both add the span's length again on each side (at least 30 minutes, sliding inward at the base's edges) and open the domains for that span. Filtering on a flag is the facet's job.
- **Learning:** a device whose usual hours are still being learned says "Learning its hours" in 12px muted ink, unframed, at the end of its pills, so it never reads as a mark; its hint says how many days of history it has.
- **New:** first sightings (a device, a domain or company first looked up, the Domains button holding them) carry a bold 10px Archivo "NEW" in teal, never pen: they are news, not picks. In the light theme it is a filled chip (`--new` #00737f, surface text, 2px corner), since teal text alone reads muted on paper; in the dark theme it is plain cyan text (#2fd4dc). The "you" mark on the viewing device's card is the same mark.

### Cards / Containers
There are no cards. The one container is the **domains panel**: square, light paper, hairline top and ink bottom, 14px 24px 18px padding, spanning the full row. Inside it two lists (blocked and allowed) sit side by side, one column on narrow screens. A window's whole days list their domains from the daily counts, kept forever; only the hours around them come from the raw log, and a note says when those are past its retention. A selected bar reads as its day ("Bar Dec 2 only") or as its times and length ("(1 h)"). The first sightings ("First looked up", "Companies first reached") give each row its first time and its lookups in the window ("Dec 2 10:50 · 12×"), a company counting all its TrackerDB domains.

### Domain list order
A 24px icon button (three lines shortening downward) sits left of the panel's close button; the panel's content keeps clear of both. It opens a small popover under it, right-aligned: light paper, a rule-strong 1px border, 2px corner, no shadow. Inside, an "Order" row of radios (As listed · Busiest · A–Z · Site · Company) and a search field ("Domain or company"). One choice orders and filters the four lists at once: Blocked, Allowed, First looked up and Companies first reached.
- **Orders:** As listed is the server's order (busiest for the verdict lists, first time for the first sightings). A–Z sorts domains by their labels reversed (`com.example.a`), so a site's subdomains sit together, and companies by name. Site (the registrable domain) and Company (TrackerDB's; "Not in TrackerDB" last) fold the domains into closed groups drawn like the reverse-lookups line, their summary in ink with the group's domains and lookups, busiest group first; a site's name is set in mono, a company's in Archivo. Companies are not grouped: under Site or Company they list busiest first. The reverse-lookups line stays folded at the end, its rows in the chosen order.
- **Filter:** a substring of the domain, its company, or a company's "via" domain, ignoring case. It hides what does not match, opens the groups and the reverse-lookups line that do, and says "No match." under a list it empties.
- **Cut lists:** the lists hold their first 100 rows. When one is cut, choosing an order or typing a filter fetches every row of the four lists (`GET /domain-lists`, the same view query) and orders and filters those instead, hiding the "and N more" lines; back to As listed and unfiltered, the cut lists return. While the rows load, the popover says "Loading every row…" in ink-secondary, and if they cannot be loaded, that only the rows listed are ordered and filtered. They are fetched again when the window or the data moves on.
- **Page only:** the one exception to the URL holding the view. Without JavaScript the button is hidden and the lists stay as listed. Opening another device starts again as listed and unfiltered; a navigation patch or the live refresh redraws the choice, the popover open if it was. Esc closes the popover and leaves the panel open; a click outside closes it.

### Inputs / Fields
- **Style:** same frame as buttons (2px corner, rule-strong border, light paper, 28px), 400 weight, 8px padding; the date input uses mono. Placeholders use muted ink.
- **Focus:** a 2px focus-blue outline offset 2px, on keyboard focus only.

### Navigation
A segmented Day / Week / Month switch (links, the current one ink-filled; borders overlap by 1px) picks the range: a day of minute bars, a week from Monday of hourly bars, a calendar month of daily bars. Then prev/next icon buttons ("Previous week", …) around a native date input in a GET form (a date shows its week or month), then Last 24 h. A switch lands on the zoom's day, or today in a range that holds it (the current week or month, or the last 24 h), else the range's first day; the current week or month shows its future hatched as not fetched and, unlike the last 24 h, is not refetched every minute. Every control is a link or a GET form and works without JavaScript; the URL holds the whole view, except the order and filter of the open domain lists (see Domain list order). Without JavaScript (`@media (scripting: none)`) the scale toggle, Fetch now and the drag hint are hidden, and each trace shows its figures as mono text. While a view is on its way, `#view` is `aria-busy` and the record dims to 55% after 300ms, so a quick patch never flickers.

### Trace (`<wr-chart>`)
The signature component: a canvas per device, drawn on whole device pixels. Hairlines at each axis tick run the full row height; a dashed hairline marks the y maximum. Picks are placed first; the y-maximum label then takes the top-left corner, moves to the top-right when a pick's tick or label occupies the left, and hides when picks hold both corners. Bars stack by verdict from the baseline; unfetched periods are hatched. Ticks fall on the local clock: hours within a day, midnights over a week, Mondays over a month. Under the baseline, a 2px red-pen underline marks the hours the device was busy when it is usually quiet (see Unusual hours), at their true times whatever the bar width (never under 2px, so an hour still shows under a month's day bar); the baseline sits 4px above the row's bottom to leave it room, with 2px of paper between them so the underline reads as a mark rather than a thicker axis, and it never covers a bar. In the same strip, a dashed pen underline (3px on, 2px off) marks the minutes the device kept asking again (see No answer?), never under one dash; over an unusual hour it clears the solid line first, so the two still read apart. Behind the bars, the plot is washed (`--quiet`) over the hours the device is usually quiet, at their true times, once it has a baseline; under a month's day bars the wash is left out, as an hour there is a sliver of a bar and the wash would only stripe it. The hover tooltip and the keyboard readout say "usually quiet 01:00–06:00" over those hours, unless an unusual span there already says it. Hover draws one ink line at the same instant on every trace and reads the time on the axis (with the weekday over a week; the day itself for a day bar); dragging washes the range in 8% ink and zooms all traces (to whole bars: a month zooms to whole days, and a zoom of a day or less has minute bars); a plain drag moves the range by whole minutes, hours or days; a click lists that bar's domains and outlines the bar in focus blue on every trace. Keyboard: arrows move a cursor, Shift extends, Enter zooms or opens, Escape clears. Styling lives in a constructable stylesheet in the shadow root (the CSP allows no inline styles); colours are read from the page tokens.

In the code, `js/chart.js` keeps the elements, their layout and the redraw; `js/chart/draw.js` draws each mark, one function apiece (`drawQuiet`, `drawHatch`, `drawGrid`, `drawBars`, `drawBaseline`, `drawUnusual`, `drawRetries`, `drawListed` for the listed bar's outline, `drawRange`, `drawHover`, `drawPicks`, `drawYMax`, and `drawAxis` for `<wr-axis>`); `js/chart/input.js` handles the pointer, the keyboard and the tooltip; `js/chart/marks.js` reads the marks' `data-*` attributes (written by `whiterose.view.trace-marks`); `js/chart/format.js` formats the numbers and times.

### Share bar
Along the bottom edge of each card's lead (the column of its name, addresses and pills, not under the trace), in the lead's bottom padding, a 3px bar splits the window's lookups by verdict: blocked, allowed, then other, from the left, so the blocked share is always read from the same edge (the Baseline Rule laid on its side). It is the same counts as the trace, so every filter applies (names only, merged MACs, the zoomed window). It is an SVG whose rects are sized by attribute (no inline styles); a segment under 0.5% also gets a one-pixel mark drawn last, so a few blocked lookups among thousands still show. Its hint (see Tooltips) says each share in whole percent, a verdict with no lookup left out: "Blocked 3% · Allowed 91% · Other 6%" ("<1%" for a share that rounds to 0% but is not zero, as the bar still draws it). The hint's wrapper fills the lead's bottom padding, so the pointer has more than 3px to land on. A device idle in the window has no bar.

### Source lights
At the start of the freshness line, one per source: a 13px icon (a shield for Pi-hole, a squat cylinder for the Deco) and a 6px dot. Reached in the last run: a filled ink-secondary dot. Not reached: the icon in ink and a hollow ink ring. Not configured: a muted icon and a dashed ring. Each light is named by its source and state ("Deco unreachable"); the words ("Deco: unreachable since Dec 3 19:56 (timed out)", the time being the last success) are its hint (see Tooltips), never on the line. When no run has happened for three ingest intervals, "no ingest since …" follows in 600-weight ink. Shape carries the state, never colour: the lights are not pen.

### Presence dot
Before each device's name (trace cards and silent devices), the source lights' 6px marks for the device itself: online now, a filled ink-secondary dot; offline (the Deco read and did not list it), a hollow ink-secondary ring; unknown (the Deco not read, no snapshot, or no recent run), a dashed muted ring. It follows the name in the markup, so screen readers reach the name first. It is named by its state ("Offline"); the words ("Offline: not seen by the Deco in the last run, last seen online Dec 4 13:40") are its hint.

### Pivot
`?domain=` or `?company=` turns the record to one target: only the devices that looked it up, each trace counting that target's lookups only, in the usual verdict colours. A line between a hairline and the axis says what it shows: a 600-weight title ("Devices that looked up" with the domain in mono, or "Devices that reached" with the company's name in Archivo), the device count in ink-secondary, an "All devices" clear button, and 12px ink-secondary notes on what the traces count and, when the window predates the raw log, that those minutes are hatched (the daily counts still list the devices). Each lead column gains a 12px line under the address line, "First … Last …", the times in mono ink (the date only once the raw log no longer has that day; "since records began" for a first sighting in the records' first 24 hours, the time in its hint). Home-network lookups, first-sighting pills, unusual hours (and "Learning its hours") and silent devices are left out: they are about all of a device's lookups, and a usual hour of all lookups says nothing of one domain's.
- **Into it:** a domain in the domain lists is a link (ink, no underline at rest, a rule-strong underline on hover) that keeps the window and filters; it still opens the domain explainer on hover or focus, and on touch the first tap opens the explainer and the second follows the link. A company in "Companies first reached" links to its company pivot, and the explainer links to both.

### Query types
A segmented pair of links in the filter row, "All lookups" and "Names only" (`?qtype=-PTR`), the current one ink-filled, as the range switch. Names only leaves PTR lookups (reverse lookups, service discovery) out of every count: bars, totals, peaks, unusual hours (baseline and window alike), domain lists, first sightings and pivots. A device left with nothing has no card and is not silent. Each trace's figures add what it hides: "312 PTR lookups hidden". PTR lookups are told apart from when their counts began (migration 008, from the raw log then kept): before that, the record is hatched and a note beside the switch, in 12px ink-secondary, says "PTR lookups told apart from Dec 3 00:00 on", never counted with them. Home-network lookups and their probe picks are PTR lookups by nature and stay.

### Merged addresses
A card whose device has other MACs merged into it (`whiterose merge`) gains a 12px ink-secondary line under the address line: "Also" then each MAC and its period ("since Dec 3 12:00", "Dec 3 12:00–Dec 4 00:00", "always"), both in mono ink, like the pivot's reach line. "Also" carries a hint saying the addresses were merged by hand. The " · private" marker after the address line (which the ellipsis never cuts) carries the merge command in its hint; it is a hint, never pen.

### Red-pen pick
A 1px pen tick from the top of the plot down to the bar, capped with a 6px crossbar, labelled in mono wholly beside it, never across the tick (right by default, left when the right has no room). A label that would collide moves to the other side, then down a line onto a paper backing; a label too long for either side is cut with an ellipsis that keeps its trailing " · HH:MM" (" · Dec 2 HH:MM" over a week or month, whose labels carry the day), so a cut label still says when. Two kinds only:
- **Probe:** the first lookup of another home device in the window, labelled with how many home devices were looked up and when.
- **Peak:** the device's busiest minute, picked only when it is an outlier for that device (at least 30 busy minutes, peak at least 20/min and at least 5x its 90th-percentile busy minute), or, for a short burst (fewer than 120 busy minutes), when the peak is at least 20/min and at least 2x the page's median peak.

Drawn by `drawPicks`, in `js/chart/draw.js`.

### Unusual hours
A device's usual level per local hour of the day is learned from its hourly counts over the four weeks before the range (never from the range itself, so a zoom never changes it): the 90th-percentile day of each hour. An hour of the day is usually quiet at 10% or less of the device's busiest usual hour; an hour in the window is unusual when it is usually quiet and the device made at least 25% of that busiest hour (and at least 20 lookups). Consecutive unusual hours in one quiet span merge. Each reads "unusual 03:00–05:00 · 1,234 lookups · usually quiet 01:00–06:00" (dated over a week or month). Until a device has seven whole days of history (its own and whiterose's), it is learning and nothing is marked. Hours of the day are local; a daylight-saving hour that repeats adds to its hour. Weekdays are not told apart: four weeks give only four samples of each. The trace's figures (its accessible label and its text without JavaScript) list the usually quiet hours of the day whenever they are shaded: "usually quiet 01:00–06:00, 22:00–24:00". The underline is `drawUnusual` and the wash `drawQuiet`, in `js/chart/draw.js`.

### No answer?
A resolver that gets no answer asks the same name again, waiting longer each time; Pi-hole logs every ask and the answer it sent, but not whether the answer arrived. A lookup is a retry when the device asked the same name and type twice before it, the first wait 0.8–12 s and the second 0.8–20 s and at least 1.5 times the first (iOS waits about 1, 2, 4, 8 s; an app polling a name keeps a steady rhythm, and closer asks are one query seen twice). Retries are counted per device and minute at ingest. A minute is a retry minute with at least 5 retries making at least 25% of its lookups; retry minutes with at most 2 minutes between them are one burst. Each reads "no answer? 08:20–08:26 · 227 retried lookups" (dated over a week or month). It is a guess, worded as a question: an app that backs off on its own looks the same, and a resolver that retries at a fixed rhythm (Linux's default) is not seen. The dashed underline is `drawRetries`, in `js/chart/draw.js`.

### Tooltips
**The One Frame Rule.** Every floating box (static hints, the trace readout `#tip`, the domain explainer `#dtip`) shares one frame: light paper, a 1px trace-ink border (`--float-border`), 6px 10px padding (`--float-pad`), Archivo 400 12px/1.4 (`--float-type`), square corners, no shadow. Each keeps its own behaviour.

- **Static hints:** the one pattern for the words behind an icon, a mark or a control (pages.clj's `hint`): the trigger, then a sibling `role="tooltip"` element with a page-unique id that the trigger names with `aria-describedby`, in a `.hint` wrapper it is placed against. CSS shows it while the trigger is hovered (on hover-capable pointers) or has keyboard focus, and while the hint itself is hovered (a bridge covers the 4px gap), so it works without JavaScript. A trigger that is not a control (a legend key, a dot, a "new" mark, "private", "Also", "Learning its hours", "since records began", "never") is focusable and shows its hint on any focus, so a tap shows it; words with a hint carry a dotted rule-strong underline, marks a help cursor. `js/hint.js` adds WCAG 1.4.13: Esc hides the hint on show without moving focus (and does nothing else, except that open domains collapse on the same press), a second click or tap on a mark toggles it, and it stays until then. A hint opens under its trigger from its start edge; regions at the right edge (the freshness line, the legend, the header controls at 1100px and below) open from the end, the scrolling tag row at 720px and below opens under the filter row, and `js/hint.js` moves a hint to the end edge or above when it would leave the viewport or a scrolling list (classes, never style attributes). `title` is left only on device names, whose text it repeats when the ellipsis cuts it; plain icon controls are named by `aria-label` alone.
- **Trace tooltip:** above the pointer, or under the trace for the keyboard cursor; the shared frame; time in mono (the day, for whole days), the span's totals by verdict, "busiest minute N" (hour, day) when the span covers several bars, picks and the unusual spans it overlaps (three at most, then "and N more unusual") in pen mono, hints in muted ink.
- **Domain explainer:** the shared frame, up to 420px wide; category as a small outlined round tag, links in allowed blue, among them "Devices: that looked it up · that reached <company>" (the pivots).

## Do's and Don'ts

### Do:
- **Do** align every new row or chart to the shared lead column (320px) and the shared time axis.
- **Do** stack verdicts blocked, allowed, other from the baseline, in the tokens' colours.
- **Do** hatch any period that was not fetched; never draw it as an empty or zero bar.
- **Do** set addresses, times and domains in JetBrains Mono and names in Archivo.
- **Do** measure every new colour pair: 4.5:1 for text, 3:1 for series and control borders, in both themes.
- **Do** keep every control a link or a GET form that works without JavaScript, and keep styles in `app.css` or a shadow-root constructable stylesheet.
- **Do** put a chart's figures in its accessible label, not in a visible stats line.

### Don't:
- **Don't** use red pen for anything but picks, unusual hours and their flags and facets.
- **Don't** add drop shadows, blurs or rounded panels; separate surfaces with a tone step and a 1px rule.
- **Don't** turn the record into tiles, cards or stat rows; the page totals line and the per-row stats line were removed as not useful.
- **Don't** let bars narrower than 2 device pixels overlap; share them in columns drawn at the busiest minute's height.
- **Don't** use inline styles or inline scripts.
