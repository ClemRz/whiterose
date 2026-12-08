(ns whiterose.web.card-features
  "What a device's card shows besides its trace, as a list of features:
  `whiterose.web.handlers/render-view` runs them on the devices, and the
  card (`whiterose.web.pages.card`), the silent devices and the tag bar
  draw from the same list.

  A feature is a map:
  - `:id` its name;
  - `:lists` the device lists it runs on: `:cards` (the main view's),
    `:pivot` (a pivot's cards) and `:silent` (the silent devices);
  - `:read` (fn [req]), optional: what it reads once per request, shared by
    the lists it runs on (only read when one of them runs);
  - `:enrich` (fn [req read devices]): `devices` with what it adds to each,
    `read` being its `:read` (nil without);
  - `:flag`, a filter tag (`whiterose.device.tags`, its `:icon` drawn
    before its label), and `:flag?` (fn [device]), optional: a device gets
    the flag when `:flag?` holds;
  - `:mark`, `:line`, `:pill`, `:note`, `:trace-text` and `:trace-attrs`
    (fn [device env]), optional: what the card draws for it after the
    name, under the addresses, in the pills, after the pills, in the
    trace's words and as the trace's `data-*` attributes; nil when the
    device has nothing of it (see `whiterose.web.pages.card/device-row`).

  `req` is the request: {:rc the read context (`whiterose.view.read-context`),
  :v the view, :pivot its pivot (nil outside one), :tag-config, :presence
  (what presence needs, `whiterose.device.presence/context`), :viewer-ip, :reads
  (each feature's `:read`, delayed: `request`), :current-macs (the MACs
  each merged device of the list is now, `run`)}.

  The order of `features` is the order the card draws them in. A new
  feature is one namespace for what it computes, its CSS, its test, and
  one entry here."
  (:require [clojure.spec.alpha :as s]
            [whiterose.device.merges :as device-merges]
            [whiterose.device.presence :as presence]
            [whiterose.device.tags :as device-tags]
            [whiterose.signal.first-seen :as first-seen]
            [whiterose.signal.lan-lookups :as lan-lookups]
            [whiterose.signal.retry-bursts :as retry-bursts]
            [whiterose.signal.unusual-hours :as unusual-hours]
            [whiterose.store.counts :as counts]
            [whiterose.store.device-attrs :as device-attrs]
            [whiterose.store.leases :as leases]
            [whiterose.view.query-types :as query-types]
            [whiterose.web.pages.card :as card]
            [whiterose.web.ui :as ui]))

;; ---------------------------------------------------------------------------
;; What each feature adds to the devices
;; ---------------------------------------------------------------------------

(defn- with-presence
  "`devices` with `:presence`, whether each is online now
  (`whiterose.device.presence/state`); nil for a card that is not a device's MAC. A
  merged device was last seen when the latest of the MACs it is now was."
  [{:keys [current-macs presence] {:keys [ds]} :rc} _ devices]
  (let [seen (leases/last-seen ds (vec (into #{} cat (vals current-macs))))]
    (mapv #(assoc % :presence (when-let [m (:mac %)]
                                (presence/state (some->> (seq (keep seen (get current-macs m))) (reduce max))
                                                presence)))
          devices)))

(defn- viewer
  "The device viewing the page, {:key :ip}: the device whose MAC holds an
  open lease on `:viewer-ip`, the address the request came from, named
  through the merges in force now. Nil when no open lease answers for it (a
  request from loopback, through a proxy, or from an address the last runs
  did not see)."
  [{ip :viewer-ip {:keys [ds intervals now]} :rc}]
  (when-let [m (some->> ip (leases/open-lease ds) :mac)]
    {:key (device-merges/device-at intervals m now) :ip ip}))

(defn- with-you
  "`devices` with `:you`, the viewer's address, on the viewer's device
  (`viewer`)."
  [_ {:keys [key ip]} devices]
  (mapv #(cond-> % (and key (= key (:key %))) (assoc :you ip)) devices))

(defn- with-firsts
  "`devices` with `:new` {:domains n :companies n :device first-seen}: what
  each one did for the first time in the window (`whiterose.signal.first-seen`)."
  [_ {:keys [counts] new-devices :devices} devices]
  (mapv (fn [{:keys [key] :as d}]
          (assoc d :new (cond-> (merge {:domains 0 :companies 0} (get counts key))
                          (get new-devices key) (assoc :device (get new-devices key)))))
        devices))

(defn- with-unusual-hours
  "`devices` with `:hours`, the baseline of their usual hours, and
  `:unusual`, the window's spans at hours each one is usually quiet
  (`whiterose.signal.unusual-hours`)."
  [{:keys [rc v]} _ devices]
  (let [by-device (unusual-hours/for-view rc v (mapv :key devices))]
    (mapv (fn [{:keys [key] :as d}]
            (let [{:keys [baseline spans]} (get by-device key)]
              (assoc d :hours baseline :unusual spans)))
          devices)))

(defn- with-retry-bursts
  "`devices` with `:retries`, the window's bursts of asking again
  (`whiterose.signal.retry-bursts`)."
  [{:keys [rc v]} _ devices]
  (let [by-device (retry-bursts/for-view rc v (mapv :key devices))]
    (mapv #(assoc % :retries (get by-device (:key %) [])) devices)))

(defn- with-lan-lookups
  "`devices` with `:looked-up` (home devices each one looked up in the window)
  and `:looked-up-by` (`whiterose.signal.lan-lookups`)."
  [{:keys [rc] {:keys [from to]} :v} _ devices]
  (let [es  (lan-lookups/labeled-edges rc from to (map :key devices))
        out (group-by :from es)
        in  (group-by :to es)]
    (mapv #(assoc % :looked-up (get out (:key %) []) :looked-up-by (get in (:key %) [])) devices)))

(defn- with-tags
  "`devices` with their `:tags` (`whiterose.device.tags/tags`): a merged
  device's are the newest of the MACs it is now."
  [{:keys [current-macs tag-config] {:keys [ds]} :rc} _ devices]
  (let [attrs (device-attrs/current ds (vec (into #{} cat (vals current-macs))))]
    (mapv (fn [{:keys [mac] :as d}]
            (assoc d :tags (if mac
                             (device-tags/tags mac (device-merges/newest-attrs attrs (get current-macs mac)) tag-config)
                             [])))
          devices)))

(defn- with-reach
  "`devices` with the pivot's `:reach` (first and last sighting of its target)
  and `:daily` (its lookups on days only the daily counts hold)."
  [{{:keys [reach daily]} :pivot} _ devices]
  (mapv #(assoc % :reach (get reach (:key %)) :daily (get daily (:key %))) devices))

(defn- hidden
  "What the query-type filter hides in the view's window, nil without one:
  {:by-device {device n} :lookups n :since}, the PTR lookups of each
  device (of the pivot's target, under one) and in all, and since when PTR
  lookups are told apart."
  [{:keys [pivot] {:keys [qt] :as rc} :rc {:keys [from to]} :v}]
  (when qt
    (let [by (counts/device-totals (update rc :qt query-types/hidden-filter)
                                   (if pivot (:target pivot) :tables) from to)]
      {:by-device by
       :lookups   (reduce + 0 (vals by))
       :since     (:since qt)})))

(defn- with-hidden
  "`devices` with `:hidden`, their lookups the query-type filter hides."
  [_ hidden devices]
  (cond->> devices
    hidden (mapv #(assoc % :hidden (get-in hidden [:by-device (:key %)])))))

;; ---------------------------------------------------------------------------
;; The features, in the order the card draws them
;; ---------------------------------------------------------------------------

(def features
  "Every card feature, in drawing order."
  [{:id     :presence
    :lists  #{:cards :pivot :silent}
    :enrich with-presence
    :mark   card/presence-dot}
   {:id     :you
    :lists  #{:cards :pivot :silent}
    :read   viewer
    :enrich with-you
    :mark   card/you-mark}
   {:id     :firsts
    :lists  #{:cards :silent}
    :read   (fn [{:keys [rc v]}] (first-seen/for-view rc v))
    :enrich with-firsts
    :mark   card/new-device-mark}
   {:id          :unusual-hours
    :lists       #{:cards}
    :enrich      with-unusual-hours
    :flag        {:id "flag:unusual-hours" :kind :flag :label "Unusual hours"}
    :flag?       (comp seq :unusual)
    :pill        card/unusual-pill
    :note        card/learning-mark
    :trace-text  card/unusual-hours-text
    :trace-attrs card/unusual-hours-attrs}
   {:id          :retry-bursts
    :lists       #{:cards}
    :enrich      with-retry-bursts
    :flag        {:id "flag:no-answer" :kind :flag :label "retries" :icon ui/retries-icon
                  :meaning "that kept asking again (answers probably not reaching them)"}
    :flag?       (comp seq :retries)
    :pill        card/retry-pill
    :trace-text  card/retry-text
    :trace-attrs card/retry-attrs}
   {:id     :lan-lookups
    :lists  #{:cards}
    :enrich with-lan-lookups
    :flag   {:id "flag:looked-up" :kind :flag :label "local" :icon ui/looked-up-icon
             :meaning "that looked up home devices"}
    :flag?  (comp seq :looked-up)
    :pill   card/looked-up-pill}
   {:id     :tags
    :lists  #{:cards :pivot :silent}
    :enrich with-tags
    :pill   card/tag-pills}
   {:id         :reach
    :lists      #{:pivot}
    :enrich     with-reach
    :line       card/reach-line
    :trace-text card/daily-text}
   {:id         :hidden
    :lists      #{:cards :pivot}
    :read       hidden
    :enrich     with-hidden
    :trace-text card/hidden-text}])

;; ---------------------------------------------------------------------------
;; Running them
;; ---------------------------------------------------------------------------

(defn request
  "`req` with `:reads`, the `:read` of each of `features`, delayed: read
  once, when a list it runs on first needs it."
  [features req]
  (assoc req :reads (into {} (keep (fn [{:keys [id read]}] (when read [id (delay (read req))]))) features)))

(defn read-of
  "What feature `id` read for request `req` (`request`), nil without."
  [req id]
  (some-> (get-in req [:reads id]) deref))

(defn- current-macs
  "{mac [mac ...]}: the MACs each of `devices` is now, a merged device's
  all of them (`whiterose.device.merges/current-macs`), shared by the
  features that read by MAC (tags, presence)."
  [{{:keys [intervals now]} :rc} devices]
  (into {} (keep (fn [{:keys [mac]}] (when mac [mac (device-merges/current-macs intervals mac now)])))
        devices))

(defn flags
  "The flag tags of `device`: the `:flag` of each of `features` whose
  `:flag?` holds for it, in their order. Pure."
  [features device]
  (into [] (keep (fn [{:keys [flag flag?]}] (when (and flag (flag? device)) flag))) features))

(defn flag-tags
  "Every flag of `features`, as the tag bar lists them. Pure."
  [features]
  (into [] (keep :flag) features))

(defn run
  "`devices` of `list` (`:cards`, `:pivot` or `:silent`) with what each of
  `features` that runs on it adds, in order, then their flags among their
  `:tags`. `req` is the request (`request`)."
  [features list req devices]
  (let [fs  (filterv #(contains? (:lists %) list) features)
        req (assoc req :current-macs (current-macs req devices))]
    (->> fs
         (reduce (fn [ds {:keys [id enrich]}] (enrich req (read-of req id) ds)) devices)
         (mapv #(update % :tags into (flags fs %))))))

(s/fdef flags
  :args (s/cat :features (s/coll-of map?) :device map?)
  :ret  (s/coll-of :whiterose.device.tags/tag :kind vector?))

(s/fdef flag-tags
  :args (s/cat :features (s/coll-of map?))
  :ret  (s/coll-of :whiterose.device.tags/tag :kind vector?))
