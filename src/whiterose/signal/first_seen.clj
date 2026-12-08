(ns whiterose.signal.first-seen
  "What happened for the first time in a view's window: the domains a device
  looked up and the TrackerDB companies it reached for the first time, and
  the devices that first joined the network.

  Derived on read, never stored: the first day from the daily counts (kept
  forever), the first moment from the raw log while it is kept (the start of
  the day once pruned). A backfill or a re-attribution moves a first
  sighting with the lookups.

  History starts with whiterose's records: what is first seen in their first
  `grace-seconds` was most likely there before, so it is not new (\"since
  records began\"). Lookups' records start with the oldest time fetched from
  Pi-hole, devices' with the first device whiterose saw.

  A merged device's MACs are one device (the merges in force of the read
  context, `whiterose.view.read-context`): a domain is new when none of them
  looked it up before, and a MAC merged into a device is not a new device."
  (:require [clojure.spec.alpha :as s]
            [whiterose.device.merges :as device-merges]
            [whiterose.store.counts :as counts]
            [whiterose.store.devices :as devices]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.time :as time]))

(def grace-seconds
  "The first stretch of records whose first sightings are not new."
  86400)

(defn new?
  "Whether a first sighting at `at` is new in [from, to): inside it, and not
  in the first `grace-seconds` of records starting at `records-from` (nil:
  no records). Pure."
  [at from to records-from]
  (boolean (and at records-from (<= from at) (< at to) (>= at (+ records-from grace-seconds)))))

(defn records-began-in?
  "Whether [from, to) overlaps the first `grace-seconds` of records starting
  at `records-from`, where first sightings are not marked new. Pure."
  [from to records-from]
  (boolean (and records-from (< from (+ records-from grace-seconds)) (> to records-from))))

(defn first-verdict
  "The verdict of a first sighting `row`: that of its first lookup, or once
  pruned, from its first day's counts: :blocked or :allowed when all of them
  were, :partly-blocked when some were, :other when none was either. Pure."
  [{:keys [first_verdict day_allowed day_blocked]}]
  (let [a (or day_allowed 0) b (or day_blocked 0)]
    (cond
      first_verdict      (keyword first_verdict)
      (and (pos? b) (pos? a)) :partly-blocked
      (pos? b)           :blocked
      (pos? a)           :allowed
      :else              :other)))

(defn sighting
  "`row` (`whiterose.store.counts/first-domains`) with `:at`, its first
  lookup, `:exact?`: false when the raw log no longer has it and `:at` is the
  start of its first day, and its `:verdict` (`first-verdict`). Pure."
  [zone {:keys [first_at first_day] :as row}]
  (assoc row
         :at      (if first_at (double first_at) (double (time/day-start zone first_day)))
         :exact?  (some? first_at)
         :verdict (first-verdict row)))

(defn new-domains
  "The `rows` (`first-domains`, as `sighting`s) new in [from, to), oldest
  first. Pure."
  [rows from to records-from]
  (->> rows
       (filter #(new? (:at %) from to records-from))
       (sort-by (juxt :at :domain))
       vec))

(defn new-companies
  "The companies first reached in [from, to): for each [device company] of
  `rows` (`first-domains`, as `sighting`s) not in `before` (reached on an
  earlier day), its first domain, if new. [{:device :company :domain :at
  :exact?}], oldest first. Pure."
  [rows before from to records-from]
  (->> rows
       (filter :company)
       (group-by (juxt :device :company))
       (keep (fn [[k rs]]
               (when-not (contains? before k)
                 (let [first-row (first (sort-by (juxt :at :domain) rs))]
                   (when (new? (:at first-row) from to records-from)
                     (select-keys first-row [:device :company :domain :at :exact? :verdict]))))))
       (sort-by (juxt :at :domain))
       vec))

(defn- firsts
  "{:domains :companies} first seen in [from, to), for `device` or every
  device (nil), under the query-type filter of read context `rc`."
  [{:keys [zone] {:keys [lookups-from]} :records :as rc} from to device]
  (if (or (nil? lookups-from) (<= to (+ lookups-from grace-seconds)))
    {:domains [] :companies []}
    (let [day-from (time/local-day zone from)
          rows     (->> (counts/first-domains rc {:day-from day-from
                                                   :day-to   (time/local-day zone (dec to))
                                                   :since    (time/day-start zone day-from)
                                                   :device   device})
                        (mapv (partial sighting zone)))
          before   (domain-companies/reached-before rc (into #{} (comp (filter :company) (map (juxt :device :company))) rows)
                                                    day-from)]
      {:domains   (new-domains rows from to lookups-from)
       :companies (new-companies rows before from to lookups-from)})))

(defn- first-seen-between
  "{device first-seen} for the devices first seen in [from, to), a merged
  device first seen at the first sighting of any of its MACs."
  [{:keys [ds intervals]} from to]
  (let [seen (devices/first-seen-between ds from to)]
    (if (empty? intervals)
      seen
      (->> (merge seen (devices/first-seen-of ds (vec (device-merges/involved intervals))))
           (device-merges/first-seen intervals)
           (into {} (filter (fn [[_ at]] (and (<= from at) (< at to)))))))))

(defn for-view
  "First sightings in view `v`'s window, for the cards: {:counts {device
  {:domains n :companies n}} :devices {mac first-seen}}, in read context
  `rc` (`whiterose.view.read-context`): its `:records` say when the history
  begins, its merges in force which MACs are one device, and its
  query-type filter (`whiterose.view.query-types`) which lookups count: a domain
  looked up by PTR lookups only is not a first sighting under it."
  [{{:keys [devices-from]} :records :as rc} {:keys [from to]}]
  (let [{:keys [domains companies]} (firsts rc from to nil)
        tally (fn [k rows] (reduce (fn [acc {:keys [device]}] (update-in acc [device k] (fnil inc 0))) {} rows))]
    {:counts  (merge-with merge (tally :domains domains) (tally :companies companies))
     :devices (into {}
                    (filter (fn [[_ at]] (new? at from to devices-from)))
                    (first-seen-between rc from to))}))

(defn for-device
  "What `device` did for the first time in [from, to): {:domains [{:domain
  :company :at :exact? :verdict}] :companies [{:company :name :domain :at
  :exact? :verdict}] (a company's verdict is its first domain's)
  :device first-seen-or-nil :records-began? bool}; `:records-began?` when
  the window overlaps the first records, whose first sightings are not
  marked. Read in read context `rc`, as `for-view`."
  [{:keys [ds] {:keys [lookups-from devices-from]} :records :as rc} device from to]
  (let [{:keys [domains companies]} (firsts rc from to device)
        names (domain-companies/names ds (map :company companies))
        seen  (get (first-seen-between rc from to) device)]
    {:domains        (mapv #(select-keys % [:domain :company :at :exact? :verdict]) domains)
     :companies      (mapv #(assoc (select-keys % [:company :domain :at :exact? :verdict])
                                   :name (get names (:company %) (:company %)))
                           companies)
     :device         (when (new? seen from to devices-from) seen)
     :records-began? (records-began-in? from to lookups-from)}))

(s/def ::at number?)
(s/def ::exact? boolean?)
(s/def ::domain string?)
(s/def ::device string?)
(s/def ::company (s/nilable string?))
(s/def ::verdict #{:allowed :blocked :other :partly-blocked})
(s/def ::sighting (s/keys :req-un [::at ::exact? ::device ::domain ::verdict]))

(s/fdef first-verdict
  :args (s/cat :row map?)
  :ret  ::verdict)

(s/fdef new?
  :args (s/cat :at (s/nilable number?) :from number? :to number? :records-from (s/nilable number?))
  :ret  boolean?)

(s/fdef records-began-in?
  :args (s/cat :from number? :to number? :records-from (s/nilable number?))
  :ret  boolean?)

(s/fdef new-domains
  :args (s/cat :rows (s/coll-of ::sighting) :from number? :to number? :records-from (s/nilable number?))
  :ret  (s/coll-of ::sighting :kind vector?))

(s/fdef new-companies
  :args (s/cat :rows (s/coll-of ::sighting) :before set? :from number? :to number?
               :records-from (s/nilable number?))
  :ret  (s/coll-of (s/keys :req-un [::device ::company ::domain ::at ::exact? ::verdict]) :kind vector?))
