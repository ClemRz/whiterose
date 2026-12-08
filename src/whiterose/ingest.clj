(ns whiterose.ingest
  "One ingest run: record who holds which IP now, then fetch the lookups
  Pi-hole logged since the last run and store them, each attributed to the
  device that held its client IP at the time.

  Attribution, in order:
  1. our own leases (exact for every moment since whiterose started observing,
     except right after an IP changes hands: see `whiterose.store.leases`;
     when it does, the lookups since the old owner's last sighting are
     re-attributed), and leases entered by hand (`record-lease!`);
  2. for a moment no lease covers but a later one does, the holder of the
     IP's next lease, as long as the IP's lookups run on to that lease with
     no silence longer than `run-gap-seconds` (before such a silence, as
     before a network renumbering, the IP may have had another holder), and
     as long as the IP's previous lease, if any, has the same holder (between
     two holders, as while whiterose was not running, either may have
     sent them);
  3. for a moment no lease covers or follows, Pi-hole's network table: the
     device whose last sighting of that IP is the earliest one at or after
     the lookup (approximate: the table only knows the current holders);
  4. else the lookup is kept under `ip:<address>`."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [whiterose.device.mac :as mac]
            [whiterose.ingest.device-names :as device-names]
            [whiterose.source.deco.client :as deco]
            [whiterose.source.pihole.client :as pihole]
            [whiterose.source.pihole.lookup :as lookup]
            [whiterose.source.status :as source-status]
            [whiterose.source.trackerdb :as trackerdb]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.store.devices :as devices]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]))

(def pihole-memory-seconds
  "Pi-hole keeps about a day of queries in memory; older ranges are read from
  its database with `disk=true`."
  (* 23 3600))

(def overlap-seconds
  "Each run re-reads this much before the last fetched time: Pi-hole writes
  queries to its database with a delay. Duplicates are skipped by id."
  120)

(def pending-hold-seconds
  "How long a lookup Pi-hole has not resolved yet (`IN_PROGRESS`) is waited
  for. Younger, it is not stored and the run's fetched time stops at it, so
  the next run re-reads it with its final status (the lookup log is
  append-only: a stored status is never corrected). Older, Pi-hole is taken
  to have given up on it (no upstream answer): it is stored as it is, with
  verdict :other, and the window moves on. So the fetched time is never held
  more than this far behind the run. Three runs at the default interval."
  900)

(def pihole-fresh-seconds
  "A Pi-hole (MAC, IP) sighting newer than this counts as an observation."
  300)

(def loopback-ips #{"127.0.0.1" "::1"})

;; ---------------------------------------------------------------------------
;; Reaching the sources
;; ---------------------------------------------------------------------------

(defn- failed!
  "Record that the run at `now` failed to reach `source` because of `e`."
  [ds source now e]
  (state/record-source! ds source {:at now :outcome "failed" :error (source-status/error-kind e)}))

(defn- reaching-pihole!
  "Call `f`, which reads Pi-hole; when it throws, record that the run at
  `now` failed to reach Pi-hole, then rethrow. A failure to store what was
  read (marked `::storing`) is not Pi-hole's."
  [ds now f]
  (try (f)
       (catch Exception e
         (when-not (::storing (ex-data e)) (failed! ds :pihole now e))
         (throw e))))

;; ---------------------------------------------------------------------------
;; Snapshot
;; ---------------------------------------------------------------------------

(defn- deco-clients
  "The Deco's online clients (`whiterose.source.deco.client/snapshot`), or [] when
  the Deco is not configured or fails (the run goes on with Pi-hole's view).
  Records the outcome for the page's status light."
  [ds deco-config now]
  (if (:base-url deco-config)
    (try (let [clients (deco/snapshot deco-config)]
           (state/record-source! ds :deco {:at now :outcome "ok"})
           clients)
         (catch Exception e
           (log/warn "Deco read failed, continuing without it:" (ex-message e))
           (failed! ds :deco now e)
           []))
    (do (state/record-source! ds :deco {:at now :outcome "not-configured"})
        [])))

(def recheck-seconds
  "How far back lookups are re-attributed after an IP changes hands."
  86400)

(defn- observe-lease!
  "Observe a lease and, when the IP changed hands, add the span whose lookups
  may now belong to another device to the volatile `recheck`."
  [tx recheck {:keys [ip mac at] :as o}]
  (let [prev (leases/latest-lease tx ip)]
    (when (and (#{:opened :replaced} (leases/observe! tx o))
               prev (not= mac (:mac prev)))
      (vswap! recheck conj {:ip ip :from (max (:last_seen prev) (- at recheck-seconds))}))))

(defn snapshot!
  "Record the devices, names and leases seen now, and the names in the file
  `device-names-file` (`whiterose.ingest.device-names`), read now so an edit applies
  without a restart; while it has a problem, the names it set are left as
  they are. Returns {:sightings
  :recheck}: Pi-hole's sightings as {ip [[last-seen mac] ...]} for
  attributing lookups older than our leases, and the spans [{:ip :from}]
  whose lookups to re-attribute because the IP changed hands."
  [{:keys [ds pihole deco device-names-file]} now]
  (let [{names :names name-problems :problems} (device-names/read-file device-names-file)
        _         (when (seq name-problems)
                    (log/warn "Device names file left unapplied:" (str/join "; " name-problems)))
        deco-seen (deco-clients ds deco now)
        ph-devs   (reaching-pihole! ds now #(pihole/network-devices pihole))
        deco-ips  (into #{} (keep :ip) deco-seen)
        recheck   (volatile! [])]
    (jdbc/with-transaction [tx ds]
      ;; Configured names first: they win over the Deco's, and a name no
      ;; longer configured is closed so the Deco's applies again below.
      (when (empty? name-problems)
        (devices/unname-users-except! tx (keys names) now)
        (doseq [[mac name] names]
          (devices/named! tx {:mac mac :name name :source :user :at now})))
      (doseq [{:keys [mac ip name network ssid group deco]} deco-seen]
        (devices/seen! tx {:mac mac :vendor nil :at now})
        (when name (devices/named! tx {:mac mac :name name :source :deco :at now}))
        (when ip
          (observe-lease! tx recheck {:ip ip :mac mac :source :deco :at now})
          (doseq [{l-ip :ip last-seen :last_seen} (leases/close-other-ips! tx mac ip now)]
            (vswap! recheck conj {:ip l-ip :from (max last-seen (- now recheck-seconds))})))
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
          (observe-lease! tx recheck {:ip ip :mac m :source :pihole :at now})))
      ;; Sightings are only complete from here: device presence counts from it.
      (state/put! tx :snapshot-at now))
    (log/info "Snapshot:" (count deco-seen) "Deco clients," (count ph-devs) "Pi-hole devices")
    {:sightings (reduce (fn [acc {:keys [hwaddr ips]}]
                          (if-let [m (mac/normalize hwaddr)]
                            (reduce (fn [a {:keys [ip lastSeen]}] (update a ip (fnil conj []) [(or lastSeen 0) m])) acc ips)
                            acc))
                        {}
                        ph-devs)
     :recheck   @recheck}))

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

(def run-gap-seconds
  "A silence longer than this from an IP cuts its earlier lookups off from
  the lease that follows: they are not credited to that lease's holder."
  (* 2 86400))

(defn device-resolver
  "A function (ip, at) -> device key, caching per IP and minute. The silences
  are read from the lookups stored when first needed (see `cut-off-runs!`)."
  [ds sightings]
  (let [cache  (java.util.HashMap.)
        breaks (java.util.HashMap.)
        cut-at (fn [ip to]
                 (let [k [ip to]]
                   (if (.containsKey breaks k)
                     (.get breaks k)
                     (let [b (lookups/last-before-gap ds ip 0 to run-gap-seconds)]
                       (.put breaks k b)
                       b))))]
    (fn [ip at]
      (let [k [ip (quot (long at) 60)]]
        (or (.get cache k)
            (let [d (cond
                      (loopback-ips ip) mac/null-mac
                      :else (or (leases/owner-at ds ip at)
                                (if-let [{:keys [mac valid_from]} (leases/next-lease ds ip at)]
                                  (let [prev (leases/previous-lease ds ip at)
                                        cut  (cut-at ip valid_from)]
                                    (when-not (or (and prev (not= mac (:mac prev)))
                                                  (and cut (<= at cut)))
                                      mac))
                                  (sighting-owner (get sightings ip) at))
                                (str "ip:" ip)))]
              (.put cache k d)
              d))))))

;; ---------------------------------------------------------------------------
;; Fetch
;; ---------------------------------------------------------------------------

(defn fetch-range!
  "Fetch and store every lookup in [from, until) but the ones still waiting
  for their final status at `now` (`lookup/pending?`). Returns {:read
  :inserted :held :held-from}: `:held` lookups were left for a later run,
  the oldest at `:held-from` (nil when none). A failure to read Pi-hole is
  recorded (`reaching-pihole!`) and rethrown."
  [{:keys [ds pihole zone]} resolve-device now from until]
  (let [store-page (fn [{:keys [read inserted held held-from]} page]
                     (try
                       (let [{waiting true ls false}
                             (group-by #(lookup/pending? % now pending-hold-seconds)
                                       (into [] (comp (keep lookup/->lookup)
                                                      (map #(assoc % :device (resolve-device (:client-ip %) (:at %)))))
                                             page))]
                         {:read      (+ read (count page))
                          :inserted  (+ inserted (jdbc/with-transaction [tx ds]
                                                   (lookups/insert! tx zone (or ls []))))
                          :held      (+ held (count waiting))
                          :held-from (reduce (fnil min ##Inf) held-from (map :at waiting))})
                       (catch Exception e
                         (throw (ex-info "Storing lookups failed" {::storing true} e)))))
        result     (reaching-pihole! ds now
                                     #(pihole/reduce-queries pihole
                                                             {:from from :until until :disk? (< from (- now pihole-memory-seconds))}
                                                             store-page
                                                             {:read 0 :inserted 0 :held 0 :held-from nil}))]
    (log/infof "Fetched %d..%d: %d read, %d new, %d unresolved left for later"
               (long from) (long until) (:read result) (:inserted result) (:held result))
    result))

(def day-seconds 86400)

(defn- repair-leases!
  "Once per database: bring leases recorded before the end-at-last-sighting
  rule in line with it (`leases/repair-history!`). Returns the spans to
  re-attribute."
  [ds now]
  (when-not (state/get-number ds :leases-repaired-at)
    (let [spans (jdbc/with-transaction [tx ds]
                  (let [spans (leases/repair-history! tx)]
                    (state/put! tx :leases-repaired-at now)
                    (doall spans)))]
      (log/info "Lease history repaired:" (count spans) "spans to re-attribute")
      spans)))

(defn- reattribute!
  "Re-attribute the lookups in `spans` ([{:ip :from :to}], :to nil for now).
  Returns the number of lookups moved to another device."
  [{:keys [ds zone]} resolve now spans]
  (let [moved (if (seq spans)
                (jdbc/with-transaction [tx ds]
                  (reduce + 0 (for [{:keys [ip from to]} spans]
                                (lookups/reattribute! tx zone ip from (or to now) resolve))))
                0)]
    (when (pos? moved) (log/info "Re-attributed" moved "lookups after IP changes"))
    moved))

(defn- cut-off-runs!
  "Move to `ip:<address>` the stored lookups that no lease covers and that a
  silence longer than `run-gap-seconds` separates from the IP's next lease.
  Needed after reading the past: while reading it, the silences are not all
  known yet. Returns the number moved."
  [{:keys [ds] :as ctx} sightings now]
  (let [spans (keep (fn [{:keys [ip from to]}]
                      (when-let [cut (lookups/last-before-gap ds ip from to run-gap-seconds)]
                        {:ip ip :from from :to cut}))
                    (leases/uncovered-before-leases ds))]
    (reattribute! ctx (device-resolver ds sightings) now spans)))

(defn record-lease!
  "Record by hand that `ip` belonged to `mac` in [from, to) (see
  `whiterose.store.leases/record!`) and re-attribute the lookups from `ip`
  in that span. Returns the number of lookups moved."
  [{:keys [ds zone]} {:keys [ip from to] :as lease}]
  (jdbc/with-transaction [tx ds]
    (leases/record! tx lease)
    (lookups/reattribute! tx zone ip from (Math/nextDown (double to)) (device-resolver tx {}))))

;; ---------------------------------------------------------------------------
;; The run, step by step
;; ---------------------------------------------------------------------------
;;
;; A run is the ingest context plus `:now` and `:backfill-days`. Each step
;; takes the run so far and returns a map of what it adds, merged into the
;; run before the next step: a step reads what earlier steps added and
;; decides on its own whether it is due.

(defn prune-due?
  "Whether to prune now: never pruned, or last pruned more than a day before
  `now`. Pure."
  [pruned-at now]
  (or (nil? pruned-at) (> (- now pruned-at) day-seconds)))

(defn cut-off-due?
  "Whether to cut off runs now (`cut-off-runs!`): after the first run or a
  backfill read the past, or when it was never done (`runs-cut-at` nil).
  Pure."
  [first-run? backfilled runs-cut-at]
  (boolean (or first-run? (pos? backfilled) (nil? runs-cut-at))))

(s/fdef prune-due?
  :args (s/cat :pruned-at (s/nilable number?) :now number?)
  :ret  boolean?)
(s/fdef cut-off-due?
  :args (s/cat :first-run? boolean? :backfilled nat-int? :runs-cut-at (s/nilable number?))
  :ret  boolean?)

(defn repair-leases-step
  "Once per database, repair the lease history (`repair-leases!`). Adds
  `:repairs`, the spans to re-attribute."
  [{:keys [ds now]}]
  {:repairs (repair-leases! ds now)})

(defn snapshot-step
  "Record the devices, names and leases seen now (`snapshot!`). Adds
  `:sightings`, `:recheck` and `:resolve-device`, the device resolver the
  later steps attribute lookups with."
  [{:keys [ds now] :as run}]
  (let [{:keys [sightings recheck]} (snapshot! run now)]
    {:sightings sightings :recheck recheck :resolve-device (device-resolver ds sightings)}))

(defn reattribute-step
  "Re-attribute the lookups of the repaired spans and of the IPs that changed
  hands. Adds `:reattributed`, the number moved."
  [{:keys [now resolve-device repairs recheck] :as run}]
  {:reattributed (reattribute! run resolve-device now (concat repairs recheck))})

(defn fetch-recent-step
  "Fetch the lookups since the last run (a day back on the first run, at
  most 91 days back). Adds `:first-run?`, `:inserted`, `:unresolved` and
  `:held-from`, the oldest lookup left unresolved."
  [{:keys [ds now resolve-device] :as run}]
  (let [until      (state/get-number ds :fetched-until)
        first-run? (nil? until)
        start      (if first-run? (- now day-seconds) (- until overlap-seconds))
        {:keys [inserted held held-from]}
        (fetch-range! run resolve-device now (max start (- now (* 91 day-seconds))) now)]
    {:first-run? first-run? :inserted inserted :unresolved held :held-from held-from}))

(defn record-fetched-step
  "Record how far the lookups are complete: up to the oldest lookup left
  unresolved, if any, so the next run re-reads from there
  (`pending-hold-seconds`); on the first run, from a day back. Adds nothing."
  [{:keys [ds now first-run? held-from]}]
  (state/put! ds :fetched-until (min now (or held-from now)))
  (when first-run? (state/put! ds :fetched-from (- now day-seconds)))
  {})

(defn backfill-step
  "Read past days, a day at a time and newest first, back to `backfill-days`
  ago, or `first-run-backfill-days` on the first run. Adds `:backfilled`,
  the number of lookups stored."
  [{:keys [ds now resolve-device first-run? backfill-days first-run-backfill-days] :as run}]
  (let [target (some->> (or backfill-days (when first-run? first-run-backfill-days))
                        (* day-seconds) (- now))]
    {:backfilled (loop [earliest (state/get-number ds :fetched-from) acc 0]
                   (if (and target earliest (> earliest target))
                     (let [from (max target (- earliest day-seconds))
                           {:keys [inserted]} (fetch-range! run resolve-device now from earliest)]
                       (state/put! ds :fetched-from from)
                       (recur from (+ acc inserted)))
                     acc))}))

(defn record-pihole-reached-step
  "Record that the run reached Pi-hole. Adds nothing."
  [{:keys [ds now]}]
  (state/record-source! ds :pihole {:at now :outcome "ok"})
  {})

(defn cut-off-runs-step
  "When due (`cut-off-due?`), move the lookups a long silence cuts off from
  the next lease to `ip:<address>` (`cut-off-runs!`). Adds their number to
  `:reattributed`."
  [{:keys [ds now sightings first-run? backfilled reattributed] :as run}]
  (if (cut-off-due? first-run? backfilled (state/get-number ds :runs-cut-at))
    (let [n (cut-off-runs! run sightings now)]
      (state/put! ds :runs-cut-at now)
      {:reattributed (+ reattributed n)})
    {}))

(defn prune-step
  "When due (`prune-due?`), delete the raw lookups older than
  `raw-retention-days`. Adds `:pruned`, their number, nil when not due."
  [{:keys [ds now raw-retention-days]}]
  {:pruned (when (prune-due? (state/get-number ds :pruned-at) now)
             (state/put! ds :pruned-at now)
             (lookups/prune! ds (- now (* raw-retention-days day-seconds))))})

(defn trackerdb-step
  "Refresh the TrackerDB when due (`whiterose.source.trackerdb/refresh-if-due!`).
  Adds `:trackerdb`, the number of domains imported, only when it did."
  [{:keys [ds now trackerdb-url]}]
  (if-let [n (trackerdb/refresh-if-due! ds trackerdb-url now)]
    {:trackerdb n}
    {}))

(defn domain-companies-step
  "Map the new domains to their TrackerDB company. Adds nothing."
  [{:keys [ds]}]
  (domain-companies/refresh! ds)
  {})

(def steps
  "The steps of a run, in order, by name."
  [[:repair-leases repair-leases-step]
   [:snapshot snapshot-step]
   [:reattribute reattribute-step]
   [:fetch-recent fetch-recent-step]
   [:record-fetched record-fetched-step]
   [:backfill backfill-step]
   [:record-pihole-reached record-pihole-reached-step]
   [:cut-off-runs cut-off-runs-step]
   [:prune prune-step]
   [:trackerdb trackerdb-step]
   [:domain-companies domain-companies-step]])

(def summary-keys
  "What a run's summary keeps of the run, besides `:at`."
  [:inserted :unresolved :backfilled :pruned :reattributed :trackerdb])

(defn run-steps
  "Run `steps` ([[name f] ...]) in order over `run`, each merging what it
  adds. Returns the run."
  [run steps]
  (reduce (fn [run [step-name f]]
            (log/debug "Ingest step" step-name)
            (merge run (f run)))
          run
          steps))

(defn ingest!
  "One ingest run at time `now` (epoch seconds), the `steps` in order. On an
  empty database it also reads `first-run-backfill-days` past days;
  `backfill-days` extends history further back on demand; after reading the
  past (and once per database) the lookups a long silence cuts off from the
  next lease go to `ip:<address>` (`cut-off-runs!`). Prunes raw lookups
  older than `raw-retention-days` once a day, refreshes the TrackerDB once a
  month and maps the new domains to their TrackerDB company. Lookups Pi-hole
  has not resolved yet are left for a later run (`pending-hold-seconds`;
  past days hold none). Records whether it reached Pi-hole and the Deco
  (`whiterose.source.status`). Returns a summary map: `:at` and the
  `summary-keys` the steps added."
  [ctx now & {:keys [backfill-days]}]
  (-> (run-steps (assoc ctx :now now :backfill-days backfill-days) steps)
      (select-keys summary-keys)
      (assoc :at now)))
