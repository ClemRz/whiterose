(ns whiterose.view.read-context
  "What every read of a view takes, as one map built once per request
  (`build`) and passed along as `rc`:

  - `:ds` the database;
  - `:zone` the time zone of local days and hours of the day;
  - `:now` the request's time (epoch seconds, whole);
  - `:intervals` the merges in force (`whiterose.store.merges/intervals`),
    so a merged device's MACs read as one device;
  - `:qt` the query-type filter (`whiterose.view.query-types`; nil, every
    lookup), so every count leaves out what it hides;
  - `:records` when whiterose's records begin, {:lookups-from
    :devices-from} (epoch seconds, nil before any).

  A read takes the keys it needs from it and ignores the rest. A read that
  must count otherwise than the view (what the filter hides, every lookup
  whatever the filter) is given the map with its `:qt` changed. A new
  cross-cutting filter is one more key here, not one more argument
  everywhere. Reads outside a request (ingest, migrations) take plain
  arguments: they are writes and upkeep, not views."
  (:require [whiterose.store.devices :as devices]
            [whiterose.store.ingest-state :as ingest-state]
            [whiterose.store.merges :as merges]
            [whiterose.view.query-types :as query-types]))

(defn build
  "The read context of a request at `now` in `zone` for view query-type
  `qtype` (nil: every lookup), its merges, filter and records read once,
  here."
  [ds zone now qtype]
  {:ds        ds
   :zone      zone
   :now       now
   :intervals (merges/intervals ds zone)
   :qt        (query-types/lookup-filter zone qtype
                                         (query-types/counted-from zone (ingest-state/get-number ds :ptr-counted-from)))
   :records   {:lookups-from (ingest-state/get-number ds :fetched-from)
               :devices-from (devices/records-from ds)}})
