# whiterose

**DNS requests per device, over time, for a home network running [Pi-hole](https://pi-hole.net).**

Pi-hole shows queries by IP address. whiterose shows them by device, using
the nicknames you gave your devices in a TP-Link Deco mesh, and keeps the
history so you can go back to any day, week or month and zoom in on any minute.

- One bar chart per device, each bar split into blocked and allowed:
  requests per minute over a day, per hour over a week, per day over a month.
- Per device, the blocked and allowed domains of the window on screen,
  busiest first. Hover a domain to see what it is: the service, company and
  category from [Ghostery's TrackerDB](https://github.com/ghostery/trackerdb),
  and search links.
- Which devices looked up your other devices' addresses (reverse DNS of
  home addresses): a device reaching for another one, or scanning the network.
- What is new: the domains a device looked up and the TrackerDB companies it
  reached for the first time, and the devices that joined the network, in
  the window on screen.
- From a domain or a TrackerDB company to the devices that reach it: click
  its name to see only their traces, with when each device first and last
  looked it up.
- Unusual hours: activity at hours when a device is usually quiet, learned
  from its last four weeks, is underlined in red and the card is flagged
  (after a week of history; until then it is "learning").
- Whether each device is online now: seen in the last run, missed by the
  Deco, or unknown when the Deco was not read.
- Names only: hide PTR lookups (reverse lookups and service discovery,
  which one laptop can make by the thousand) from the bars, totals, domain
  lists and first sightings, with a count of what is hidden.
- Tags from the Deco on each device (Wi-Fi network, parental-control group,
  the Deco unit it is connected to, Device Isolation); click one to filter.
- Move day by day, week by week or month by month, or watch the rolling
  last 24 hours.
- Drag across any chart to zoom all of them; Back and Forward work, and every
  view has its own URL.
- Runs on the Raspberry Pi that runs Pi-hole (tested for a 1 GB Pi 4).

whiterose only reads: it never changes Pi-hole or the Deco.

## How it works

```
every 5 min:  Deco client list ─┐   (MAC → nickname, IP)
              Pi-hole network  ─┼─► who held which IP, when  ─┐
              Pi-hole queries  ─┘   (time, IP, domain, status) ├─► SQLite ─► web UI
                                     each lookup attributed to ┘
                                     the device holding its IP then
```

**Time is a first-class dimension.** The lookup log is append-only. Which
device held an IP address, and what each device was called, are stored as
intervals (`valid_from`, `valid_to`), so every lookup is attributed to the
device that held its IP *at that moment*, even after addresses change hands.
Per-minute, per-hour and per-day counts are kept forever; raw lookups (with their
domains) for a configurable number of days.

| Table | Holds |
|---|---|
| `lookup` | every DNS lookup: time, client IP, device, domain, status, verdict |
| `ip_lease` | device ↔ IP intervals |
| `device_name` | device ↔ nickname intervals (user names win over Deco names) |
| `device_attr` | device ↔ Wi-Fi network, group, Deco unit intervals |
| `device_merge` | MAC ↔ the device it is, entered by hand (`whiterose merge`), as intervals |
| `minute_count` | requests per device per minute (allowed / blocked / other), kept forever |
| `hour_count` | the same per hour, kept forever: what week and month views read |
| `minute_ptr_count`, `hour_ptr_count`, `daily_domain_ptr_count` | the same counts of PTR lookups only, kept forever: what *Names only* subtracts |
| `daily_domain_count` | requests per device per domain per day, kept forever |
| `tracker_*` | Ghostery's TrackerDB (domain → service, company, category), replaced monthly |
| `domain_company` | each stored domain's TrackerDB company, rebuilt with each TrackerDB release |

**Stack:** Clojure, Integrant, Aero, Pedestal on http-kit, server-rendered
Hiccup with [Datastar](https://data-star.dev) patches, SQLite (`next.jdbc`).
One JVM process, about 270 MB resident.

## Requirements

- Pi-hole **v6** (the REST API at `/api`).
- Java **17+** where whiterose runs.
- Optional: a TP-Link **Deco** mesh in router mode, for device nicknames.
  Without it, devices are named by vendor and MAC.
- To build: the [Clojure CLI](https://clojure.org/guides/install_clojure).

## Quick start (on your computer)

```sh
cp .env.example .env     # then edit: Pi-hole URL, optional passwords
make check-config        # validates the settings, never prints secrets
make ingest              # first run: reads the last 7 days from Pi-hole
make run                 # http://127.0.0.1:8053
```

`make test` runs the test suite offline; `make lint` runs clj-kondo.

## Credentials

whiterose needs up to two secrets: a Pi-hole password (only if your Pi-hole
has one) and the Deco owner password (only for nicknames).

- They are read **only from environment variables**: `.env` for development
  (gitignored; `.env.example` is the template) and
  `/etc/whiterose/whiterose.env` on the Pi (mode `0640`, root and the service
  group only).
- Any secret can come from a file instead: set `NAME_FILE=/path` rather than
  `NAME=value` (systemd credentials, Docker secrets, a password manager's
  export).
- Inside the app a secret is a type that prints as
  `#whiterose/secret[redacted]`: it never appears in logs, errors or REPL output.
- Prefer a Pi-hole **app password** (Settings › Web interface / API) to your
  admin password.

**The UI shows every device's DNS history.** On a shared network set
`WHITEROSE_UI_PASSWORD`: the UI then asks for it on a sign-in page and keeps
you signed in for 30 days (Sign out is in the footer). Changing it signs every
browser out.

**The Deco allows one admin session at a time.** Each ingest signs in for a
moment, which can sign the Deco app or web console out.

## Install on the Raspberry Pi

whiterose runs as a hardened systemd service next to Pi-hole.

1. On the Pi, install Java: `sudo apt install openjdk-17-jre-headless`.
2. From your computer: `make deploy PI=pi@raspberrypi.local`.
   This builds `target/whiterose.jar`, copies it with `deploy/` to the Pi and
   runs `deploy/install.sh`, which creates the `whiterose` user, installs the
   jar in `/opt/whiterose` and the unit, and creates
   `/etc/whiterose/whiterose.env` from the template.
3. On the Pi, edit `/etc/whiterose/whiterose.env`, then
   `sudo systemctl enable --now whiterose`.
4. Open `http://<pi-address>:8053`. Logs: `journalctl -u whiterose -f`.

Upgrades: run `make deploy PI=...` again. Settings and data are kept.

The jar is the same on every platform: it carries SQLite's native libraries
for 64-bit and 32-bit Raspberry Pi OS, and compiles on the JVM that runs it.
Data lives in `/var/lib/whiterose/whiterose.db`; back it up by copying it
while the service is stopped (or with `sqlite3 .backup`).

## Configuration

Every setting is an environment variable; see [`.env.example`](.env.example).

| Variable | Default | |
|---|---|---|
| `WHITEROSE_PIHOLE_URL` | `http://pi.hole` | Pi-hole web server |
| `WHITEROSE_PIHOLE_PASSWORD` | none | Pi-hole (app) password |
| `WHITEROSE_DECO_URL` / `WHITEROSE_DECO_PASSWORD` | none | Deco nicknames (both or neither) |
| `WHITEROSE_DECO_GROUPS` | none | names for parental-control groups: `616891162=IoT, 42=Kids` |
| `WHITEROSE_ISOLATED_DEVICES` | none | MACs with the Deco's Device Isolation on |
| `WHITEROSE_DEVICE_NAMES_FILE` | none (`/etc/whiterose/device-names.txt` from the installer) | names by MAC, over Deco nicknames, one per line: `c0:06:c3:51:a8:54  Main Deco` ([example](deploy/device-names.example.txt)); re-read every run |
| `WHITEROSE_TRACKERDB_URL` | the latest GitHub release | domain info, refreshed monthly; `off` to disable |
| `WHITEROSE_UI_PASSWORD` | none | Password for the UI (sign-in page, 30-day session) |
| `WHITEROSE_HTTP_HOST` / `_PORT` | `127.0.0.1` dev, `0.0.0.0` prod / `8053` | |
| `WHITEROSE_DB_PATH` | `data/whiterose.db` dev, `/var/lib/whiterose/whiterose.db` prod | |
| `WHITEROSE_INGEST_INTERVAL_SECONDS` | `300` | |
| `WHITEROSE_RAW_RETENTION_DAYS` | `180` | raw lookups; counts are kept forever |
| `WHITEROSE_FIRST_RUN_BACKFILL_DAYS` | `7` | days read on the first run (Pi-hole keeps up to 91) |
| `WHITEROSE_TIMEZONE` | `TZ`, else UTC | day boundaries and labels |

## Commands

```
java -jar whiterose.jar serve                      # web UI + scheduled ingest (default)
java -jar whiterose.jar ingest [--backfill-days N] # one run; N extends history back
java -jar whiterose.jar merge MAC INTO [FROM]      # MAC's lookups are INTO's from FROM (default: always)
java -jar whiterose.jar unmerge MAC [AT]           # undo MAC's merge from AT (default: whole)
java -jar whiterose.jar merges                     # list the merges
java -jar whiterose.jar migrate                    # apply database migrations
java -jar whiterose.jar check-config               # validate the environment
```

## Known limits

- Pi-hole sees **domains, not pages**: with HTTPS, `youtube.com` is visible,
  the video is not.
- Devices with a hard-coded DNS server (some smart speakers, cameras, air
  conditioners) bypass Pi-hole and have no trace. Those the Deco or Pi-hole
  sees online are listed under *Silent devices*, with when they last looked
  anything up.
- Phones and computers using rotating private Wi-Fi addresses appear as a new
  device after each rotation. Set the address to *Fixed* for your home network,
  or merge the new address into the device it was (below).
- "Offline" needs the Deco: Pi-hole sees only the devices that talk to the
  Pi, so without the Deco a device it misses is shown as unknown. Presence
  is as fresh as the last run (5 minutes by default).
- The Deco's local API lists online clients only, so a device's nickname is
  learned the first time it is seen online.
- The Deco's local API gives parental-control groups by id and does not
  report Device Isolation (the app reads both over another protocol), so
  their names and the isolated devices are settings.
- Tags are each device's current (or last known) values, whatever day is
  shown.
- Device-to-device lookups show intent, not traffic: two devices can talk
  without any DNS (by address, or via mDNS), and scanners can skip reverse
  lookups.
- *Names only* tells PTR lookups apart from when their counts began: on an
  install upgraded after raw lookups were pruned, earlier periods are left
  out (hatched) under it, never shown with their PTR lookups in.
- Lookups older than whiterose's first run are attributed from Pi-hole's
  network table, which is approximate when IPs changed hands.
- "New" means new since whiterose's records began: nothing first seen in
  their first 24 hours is marked, as it was most likely there before. Once
  raw lookups are pruned, a first sighting is known to the day only.

## Merging rotated addresses

A card with a locally administered MAC is marked *private*; its tooltip says
how to merge it. To say that a new address is an earlier device:

```sh
java -jar whiterose.jar merge 9a:00:00:00:00:02 9a:00:00:00:00:01 2026-12-03T12:00:00-06:00
```

From that time (epoch seconds or ISO-8601 with an offset; without one, all of
its lookups), the first MAC's lookups are the second device's: one card, its
traces, totals, domain lists, first sightings, unusual hours and pivots count
both, and the card lists the merged address and since when. Merges chain
(C into B into A) and are refused when they would make a device part of
itself or overlap another merge of the same MAC. Nothing is rewritten: the
merge is an interval applied when reading, written to whiterose's database
only. `unmerge MAC` undoes it whole; `unmerge MAC AT` ends it at AT. Counts
kept by the hour or the day go whole to the merged device on the hour or day
a merge starts or ends.

## License

[MIT](LICENSE). The vendored Datastar runtime (`resources/public/datastar.js`)
is MIT-licensed by its authors. Ghostery's TrackerDB is not part of this
repository: whiterose downloads it, under its own license
([CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)),
which allows non-commercial use with attribution.
