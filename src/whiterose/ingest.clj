(ns whiterose.ingest
  "One ingest run: record who holds which IP now, then fetch the lookups
  Pi-hole logged since the last run and store them, each attributed to the
  device that held its client IP at the time.

  Attribution, in order:
  1. our own leases (exact for every moment since whiterose started observing);
  2. for older moments, Pi-hole's network table: the device whose last sighting
     of that IP is the earliest one at or after the lookup (approximate);
  3. else the lookup is kept under `ip:<address>`."
  (:require [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [whiterose.deco.client :as deco]
            [whiterose.mac :as mac]
            [whiterose.pihole.client :as pihole]
            [whiterose.pihole.lookup :as lookup]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.store.devices :as devices]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]
            [whiterose.trackerdb :as trackerdb]))

(def pihole-memory-seconds
  "Pi-hole keeps about a day of queries in memory; older ranges are read from
  its database with `disk=true`."
  (* 23 3600))

(def overlap-seconds
  "Each run re-reads this much before the last fetched time: Pi-hole writes
  queries to its database with a delay. Duplicates are skipped by id."
  120)

(def pihole-fresh-seconds
  "A Pi-hole (MAC, IP) sighting newer than this counts as an observation."
  300)

(def loopback-ips #{"127.0.0.1" "::1"})

;; ---------------------------------------------------------------------------
;; Snapshot
;; ---------------------------------------------------------------------------

(defn- deco-clients
  "The Deco's online clients (`whiterose.deco.client/snapshot`), or [] when
  the Deco is not configured or fails (the run goes on with Pi-hole's view)."
  [deco-config]
  (if (:base-url deco-config)
    (try (deco/snapshot deco-config)
         (catch Exception e
           (log/warn "Deco read failed, continuing without it:" (ex-message e))
           []))
    []))

(defn snapshot!
  "Record the devices, names and leases seen now. Returns Pi-hole's sightings
  as {ip [[last-seen mac] ...]} for attributing lookups older than our leases."
  [{:keys [ds pihole deco]} now]
  (let [deco-seen (deco-clients deco)
        ph-devs   (pihole/network-devices pihole)
        deco-ips  (into #{} (keep :ip) deco-seen)]
    (jdbc/with-transaction [tx ds]
      (doseq [{:keys [mac ip name network ssid group deco]} deco-seen]
        (devices/seen! tx {:mac mac :vendor nil :at now})
        (when name (devices/named! tx {:mac mac :name name :source :deco :at now}))
        (when ip (leases/observe! tx {:ip ip :mac mac :source :deco :at now}))
        ;; The network by its SSID when known; a group is unset when the
        ;; device leaves it; the unit is kept when the Deco did not say.
        (when-let [n (or ssid network)] (attrs/observe! tx {:mac mac :attr :network :value n :at now}))
        (attrs/observe! tx {:mac mac :attr :group :value group :at now})
        (when deco (attrs/observe! tx {:mac mac :attr :deco :value deco :at now})))
      (doseq [{:keys [hwaddr macVendor ips]} ph-devs
              :let [m (mac/normalize hwaddr)]
              :when (and m (not= m mac/null-mac))]
        (devices/seen! tx {:mac m :vendor macVendor :at now})
        (doseq [{:keys [ip lastSeen]} ips
                :when (and lastSeen (< (- now lastSeen) pihole-fresh-seconds)
                           (not (deco-ips ip)) (not (loopback-ips ip)))]
          (leases/observe! tx {:ip ip :mac m :source :pihole :at now}))))
    (log/info "Snapshot:" (count deco-seen) "Deco clients," (count ph-devs) "Pi-hole devices")
    (reduce (fn [acc {:keys [hwaddr ips]}]
              (if-let [m (mac/normalize hwaddr)]
                (reduce (fn [a {:keys [ip lastSeen]}] (update a ip (fnil conj []) [(or lastSeen 0) m])) acc ips)
                acc))
            {}
            ph-devs)))

;; ---------------------------------------------------------------------------
;; Attribution
;; ---------------------------------------------------------------------------

(defn sighting-owner
  "From Pi-hole sightings `owners` ([[last-seen mac] ...]) of one IP, the MAC
  that most likely held it at `at`: the earliest sighting at or after `at`,
  else the latest. Pure."
  [owners at]
  (when (seq owners)
    (let [after (filter #(>= (first %) at) owners)]
      (second (if (seq after) (apply min-key first after) (apply max-key first owners))))))

(defn device-resolver
  "A function (ip, at) -> device key, caching per IP and minute."
  [ds sightings]
  (let [cache (java.util.HashMap.)]
    (fn [ip at]
      (let [k [ip (quot (long at) 60)]]
        (or (.get cache k)
            (let [d (cond
                      (loopback-ips ip) mac/null-mac
                      :else (or (leases/owner-at ds ip at)
                                (sighting-owner (get sightings ip) at)
                                (str "ip:" ip)))]
              (.put cache k d)
              d))))))

;; ---------------------------------------------------------------------------
;; Fetch
;; ---------------------------------------------------------------------------

(defn fetch-range!
  "Fetch and store every lookup in [from, until). Returns {:read :inserted}."
  [{:keys [ds pihole zone]} resolve-device now from until]
  (let [store-page (fn [{:keys [read inserted]} page]
                     (let [ls (into [] (comp (keep lookup/->lookup)
                                             (map #(assoc % :device (resolve-device (:client-ip %) (:at %)))))
                                    page)]
                       {:read     (+ read (count page))
                        :inserted (+ inserted (jdbc/with-transaction [tx ds]
                                                (lookups/insert! tx zone ls)))}))
        result     (pihole/reduce-queries pihole
                                          {:from from :until until :disk? (< from (- now pihole-memory-seconds))}
                                          store-page
                                          {:read 0 :inserted 0})]
    (log/infof "Fetched %d..%d: %d read, %d new" (long from) (long until) (:read result) (:inserted result))
    result))

(def day-seconds 86400)

(defn ingest!
  "One ingest run at time `now` (epoch seconds). On an empty database it also
  reads `first-run-backfill-days` past days; `backfill-days` extends history
  further back on demand. Prunes raw lookups older than `raw-retention-days`
  once a day, and refreshes the TrackerDB once a month. Returns a summary map."
  [{:keys [ds raw-retention-days first-run-backfill-days trackerdb-url] :as ctx} now & {:keys [backfill-days]}]
  (let [sightings (snapshot! ctx now)
        resolve   (device-resolver ds sightings)
        until     (state/get-number ds :fetched-until)
        first-run? (nil? until)
        start     (if first-run? (- now day-seconds) (- until overlap-seconds))
        recent    (fetch-range! ctx resolve now (max start (- now (* 91 day-seconds))) now)
        _         (state/put! ds :fetched-until now)
        _         (when first-run? (state/put! ds :fetched-from (- now day-seconds)))
        target    (some->> (or backfill-days (when first-run? first-run-backfill-days))
                           (* day-seconds) (- now))
        backfill  (loop [earliest (state/get-number ds :fetched-from) acc 0]
                    (if (and target earliest (> earliest target))
                      (let [from (max target (- earliest day-seconds))
                            {:keys [inserted]} (fetch-range! ctx resolve now from earliest)]
                        (state/put! ds :fetched-from from)
                        (recur from (+ acc inserted)))
                      acc))
        pruned    (let [last-prune (state/get-number ds :pruned-at)]
                    (when (or (nil? last-prune) (> (- now last-prune) day-seconds))
                      (state/put! ds :pruned-at now)
                      (lookups/prune! ds (- now (* raw-retention-days day-seconds)))))
        trackers  (trackerdb/refresh-if-due! ds trackerdb-url now)]
    (cond-> {:at now :inserted (:inserted recent) :backfilled backfill :pruned pruned}
      trackers (assoc :trackerdb trackers))))
