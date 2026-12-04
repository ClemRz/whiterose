(ns whiterose.silent-devices
  "Devices seen online in a view's window that sent Pi-hole no lookup in it:
  most likely they use hard-coded DNS servers, or send DNS somewhere other
  than Pi-hole. whiterose cannot draw their traffic, so it lists them rather
  than leave them out."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.device-series :as device-series]
            [whiterose.mac :as mac]
            [whiterose.store.devices :as devices]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]))

(defn silent
  "The devices of `online` ([{:mac :ips :last-seen}]) that are not in
  `active` (the device keys with lookups in the window) and held none of
  `pihole-ips` (the Pi-hole host: its own lookups are the Pi-hole card's),
  as [{:key :mac :name :named? :vendor :ips :last-seen :last-lookup}] by
  name, then MAC. `labels` are the stored {mac {:name :vendor}},
  `last-lookups` {mac epoch-seconds} the latest lookup ever (nil: none).
  Pure."
  [online active pihole-ips labels last-lookups]
  (let [active (set active)
        quiet  (->> online
                    (remove #(or (active (:mac %)) (= mac/null-mac (:mac %))
                                 (some (set pihole-ips) (:ips %)))))
        names  (device-series/device-labels (map :mac quiet) labels)]
    (->> quiet
         (map (fn [{m :mac :as d}]
                (merge d
                       (get names m)
                       {:key         m
                        :vendor      (:vendor (get labels m))
                        :last-lookup (get last-lookups m)})))
         (sort-by (juxt (comp str/lower-case :name) :mac))
         vec)))

(defn for-view
  "The silent devices of view `v` over its whole base window (the day, or the
  last 24 h), so zooming does not change them: `silent` of the devices
  online in it, `active` being the device keys with lookups in it."
  [ds {:keys [from to base]} active pihole-ips]
  (let [[bf bt] (or base [from to])
        online  (leases/online ds bf bt)
        macs    (mapv :mac online)]
    (silent online active pihole-ips (devices/labels ds macs nil) (lookups/last-lookup-at ds macs))))

(s/def ::mac string?)
(s/def ::ips (s/coll-of string?))
(s/def ::last-seen (s/nilable number?))
(s/def ::last-lookup (s/nilable int?))
(s/def ::online (s/keys :req-un [::mac ::ips ::last-seen]))

(s/fdef silent
  :args (s/cat :online (s/coll-of ::online) :active (s/coll-of string?)
               :pihole-ips (s/nilable (s/coll-of string?)) :labels (s/nilable map?)
               :last-lookups (s/nilable map?))
  :ret  (s/coll-of (s/keys :req-un [::mac ::ips ::last-seen ::last-lookup
                                    :whiterose.device-series/name
                                    :whiterose.device-series/named?])
                   :kind vector?))
