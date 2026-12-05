# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Users

- **Primary: the owner of a home network** running Pi-hole (and, optionally, a TP-Link Deco mesh), technically comfortable: they installed Pi-hole on a Raspberry Pi and edit an `.env` file. whiterose is built for the author's own network first.
- **Secondary: open-source self-hosters** with the same setup, who install it from GitHub on their own Pi.
- Household members are not a target audience.

## Product Purpose

whiterose shows a home network's DNS requests per device, by the nickname the owner gave each device, and keeps the history. Pi-hole alone shows queries by IP address and keeps roughly a day in memory; whiterose attributes every lookup to the device that held the IP at that moment and lets the owner go back to any day.

People open it to:

1. **Watch what each device does**: which domains it reaches, how much is blocked, which trackers and companies are behind the domains, and whether a device looks up other home devices (probing or scanning).
2. **Investigate a moment**: go to a day, zoom into a spike, and see the domains behind it.

Success: the owner can answer "what is this device doing, and since when?" in a few clicks, without opening Pi-hole or the Deco app.

## Positioning

whiterose joins Pi-hole's query log with the Deco's device nicknames over time: every lookup is attributed to the device that held the IP at that moment, and the history stays queryable, per device, at minute resolution. It runs on the same 1 GB Raspberry Pi as Pi-hole and only reads from Pi-hole and the Deco.

## Operating Context

- Opened in a desktop browser on the home network most of the time; sometimes on a phone. Both must work; desktop is primary.
- The service runs on a Raspberry Pi 4 (1 GB) beside Pi-hole, as a systemd service, about 270 MB of memory.
- Data refreshes every 5 minutes from Pi-hole's API and the Deco's local API; a "Fetch now" control triggers a refresh.
- The URL holds the whole view (day, zoom, open device, tag filter), so views are bookmarked and shared as links, and browser Back/Forward work.

## Capabilities and Constraints

- One card per device with a per-minute bar chart, each bar split into blocked, allowed and other; day navigation, rolling last 24 h, week (hourly bars) and month (daily bars) views over the kept history, drag-to-zoom on any chart.
- Per device: blocked and allowed domains for the window on screen, busiest first; hovering a domain explains it from Ghostery's TrackerDB (service, company, category) with search links.
- Several MACs as one device: the owner merges a rotated private address into the device it was, from a given time (`whiterose merge`, undone with `whiterose unmerge`); the card lists the merged addresses and when.
- Whether each device is online now (seen in the last run), offline (missed by the Deco) or unknown (the Deco not read, or no recent run).
- Names only (`?qtype=-PTR`): PTR lookups (reverse lookups, service discovery) hidden from the bars, totals, picks, unusual hours, domain lists, first sightings and pivots, from PTR counts kept beside the others; the page says how many are hidden. Home-network lookups are PTR lookups and stay listed.
- Tags from the Deco: Wi-Fi network (SSID), parental-control group, the Deco unit a device is connected to, Device Isolation; filtering on them.
- Flags devices that look up other home devices' addresses, and lists who looked up whom.
- Marks hours a device was busy when it is usually quiet, learned per local hour of the day from its previous four weeks; a device with less than a week of history is "learning" and is not marked.
- Marks what is new in the window: domains a device looked up and TrackerDB companies it reached for the first time (with when), and devices that joined the network; a count on each card leads to them. The first 24 hours of records mark nothing ("since records began").
- Server-rendered HTML (Clojure, Hiccup) with Datastar patches; no build step; the page works without JavaScript (controls are links and GET forms).
- Strict Content Security Policy: no inline scripts or styles; scripts carry a nonce; styles live in `resources/public/app.css` (or a constructable stylesheet inside a shadow root).
- Light and dark themes from the OS setting.
- Read-only toward Pi-hole and the Deco: it never changes their settings.
- Limits the UI must not hide: devices with hard-coded DNS bypass Pi-hole and have no trace (those seen online are listed as silent devices); rotating private MAC addresses look like new devices until the owner merges them (`whiterose merge`, an interval applied when reading); Deco group names and isolation are settings, because the Deco's local API does not report them; "looked up" shows intent, not traffic.
- Terminology: "device" (a MAC address, or an unknown IP), "nickname" (the Deco's name for it), "lookup" (one DNS query), "blocked/allowed/other" (Pi-hole's verdict), "tag".

## Brand Commitments

- Name: **whiterose**, lowercase, from the TV series *Mr. Robot*. No logo or other brand assets yet.
- MIT-licensed, open source on GitHub.

## Evidence on Hand

- Real data from the author's network (in `data/whiterose.db`, not committed); the UI is verified against it.
- No screenshots, testimonials, users or benchmarks exist; do not invent them.

## Product Principles

1. **Per device, over time.** Every view answers "which device, when"; nicknames before addresses, history before snapshots.
2. **Honest about what it cannot see.** Unfetched periods, bypassing devices, approximate attributions and inferred facts are marked, never shown as zero or as certainty.
3. **The URL is the state.** Every view can be linked, reloaded and reached with Back and Forward.
4. **Light on the Pi.** Features fit the memory and CPU of a 1 GB Raspberry Pi running beside Pi-hole.
5. **Private by default.** Nothing about the network leaves it unless the owner clicks a link out.
