(ns whiterose.web.handlers
  "Ring handlers: the page, the `#view` patch stream, on-demand ingest, health."
  (:require [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [starfederation.datastar.clojure.api :as d*]
            [whiterose.device.presence :as presence]
            [whiterose.device.series :as device-series]
            [whiterose.device.tags :as device-tags]
            [whiterose.domain.info :as domain-info]
            [whiterose.domain.pivot :as domain-devices]
            [whiterose.domain.summary :as domain-summary]
            [whiterose.ingest.schedule :as schedule]
            [whiterose.signal.first-seen :as first-seen]
            [whiterose.signal.lan-lookups :as lan-lookups]
            [whiterose.signal.picks :as device-picks]
            [whiterose.signal.silent-devices :as silent-devices]
            [whiterose.source.status :as source-status]
            [whiterose.store.counts :as counts]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.ingest-state :as ingest-state]
            [whiterose.store.lookups :as lookups]
            [whiterose.time :as time]
            [whiterose.time.period :as period]
            [whiterose.view.card-order :as card-order]
            [whiterose.view.range :as vr]
            [whiterose.view.read-context :as read-context]
            [whiterose.web.card-features :as card-features]
            [whiterose.web.pages :as pages]
            [whiterose.web.response :as response]))

(defn- sources
  "The status lights of Pi-hole and the Deco at `now`
  (`whiterose.source.status`): {:lights {source light} :stale-since
  :presence}, `:presence` being what device presence needs
  (`whiterose.device.presence/context`)."
  [ds ingest now]
  (let [records (into {} (keep (fn [src] (some->> (ingest-state/source-record ds src) (vector src))))
                      source-status/sources)
        stale   (source-status/stale-since records now (schedule/interval-seconds ingest))]
    {:lights      (into {} (map (juxt identity #(source-status/light (get records %)))) source-status/sources)
     :stale-since stale
     :presence    (presence/context records (ingest-state/get-number ds :snapshot-at) stale)}))

(defn- view-context
  "What the `#view` region needs besides the series."
  [{:keys [ds ingest zone]} now]
  {:zone     zone
   :ingest   (schedule/status ingest)
   :sources  (sources ds ingest now)
   :coverage {:fetched-from  (ingest-state/get-number ds :fetched-from)
              :fetched-until (ingest-state/get-number ds :fetched-until)}})

(def domain-list-limit
  "Domains listed per verdict in a device's breakdown."
  100)

(defn- domain-lists
  "The four lists of the open device `open` in window [f t] (`split` by
  `whiterose.time.period/split-days`), read in read context `rc`: its
  blocked and allowed `:domains` (each cut to `limit`, nil for every
  domain) and its first sightings `:firsts`, each with its `:count` of
  lookups in the window; `:company-names` names the TrackerDB companies of
  the domains listed, for ordering and filtering the lists in the page."
  [{:keys [ds] :as rc} open f t split limit]
  (let [rows    (counts/domain-rows rc open split)
        domains (domain-summary/summarize rows limit)
        firsts  (domain-summary/count-firsts (first-seen/for-device rc open f t) (domain-summary/totals rows))]
    {:domains       domains
     :firsts        firsts
     :company-names (domain-companies/names ds (keep :company (concat (:domains (:blocked domains))
                                                                      (:domains (:allowed domains))
                                                                      (:domains firsts))))}))

(defn- breakdown
  "The open device of view `v`: its domains and home-network lookups in the
  selected bar (or the whole window), what it did there for the first time,
  and since when the raw log is complete (older lookups were pruned). The
  window's whole days list their domains from the daily counts, kept
  forever; only the hours around them come from the raw log, so `:lost?`
  when some of those are older than it. Read in read context `rc`
  (`whiterose.view.read-context`): a merged device's MACs are one device. Under
  its query-type filter, the domains and first sightings leave out PTR
  lookups, and `:untyped?` when the window has days before they are told
  apart (left out); home-network lookups are PTR lookups and are listed
  whatever the filter. The lists are those of `domain-lists`, cut to
  `domain-list-limit`; `:lists-key` changes when their whole rows
  (`GET /domain-lists`) may have, so the page knows when to fetch them
  again."
  [{:keys [ds zone qt] :as rc} {:keys [open from to sel]} view-keys]
  (when open
    (let [[f t]    (or sel [from to])
          es       (lan-lookups/labeled-edges rc f t view-keys)
          split    (period/split-days zone f t)
          log-from (lookups/oldest-at ds)
          since    (:since-day qt)]
      (merge (domain-lists rc open f t split domain-list-limit)
             {:key          open
              :from         f
              :to           t
              :lists-key    (str f "-" t "-" (some-> (ingest-state/get-number ds :fetched-until) long))
              :looked-up    (filterv #(= open (:from %)) es)
              :looked-up-by (filterv #(= open (:to %)) es)
              :log-from     log-from
              :daily?       (boolean (seq (:days split)))
              :lost?        (boolean (and log-from (some (fn [[a _]] (< a log-from)) (:spans split))))
              :untyped?     (boolean (and since (some #(neg? (compare % since)) (:days split))))
              :since        (:since qt)}))))

(defn- render-view
  "{:view hiccup :status hiccup}: the `#view` region and the freshness line
  in the header for the view in `query-params`. A pivot (`?domain=`,
  `?company=`) lists only the devices that reach its target, their traces
  counting its lookups only, with no home-network lookups, first sightings,
  unusual hours, retry bursts or silent devices: those are about all of a device's
  lookups. The read context (`whiterose.view.read-context`) is built once,
  here: every read below takes it, so the merges in force make a merged
  device's MACs one card throughout, and the query-type filter
  (`?qtype=-PTR`, `whiterose.view.query-types`) leaves out what it hides from
  every count below, except the home-network lookups (PTR lookups by
  nature) and the silent devices (any lookup reached Pi-hole). The cards,
  and the silent devices, get what the card features add
  (`whiterose.web.card-features`), each list the features that run on it;
  the device that holds `viewer-ip` is marked `:you`."
  [{:keys [ds zone] :as deps} query-params viewer-ip]
  (let [now      (time/now-whole-seconds)
        v        (vr/view query-params zone now)
        ctx      (view-context deps now)
        rc       (read-context/build ds zone now (:qtype v))
        pivot    (domain-devices/for-view rc v)
        features card-features/features
        req      (card-features/request features {:rc         rc
                                                  :v          v
                                                  :pivot      pivot
                                                  :tag-config (select-keys deps [:group-names :isolated])
                                                  :presence   (get-in ctx [:sources :presence])
                                                  :viewer-ip  viewer-ip})
        all      (->> (device-series/series rc v (:counts pivot))
                      (card-features/run features (if pivot :pivot :cards) req)
                      (card-order/arrange (:sort v)))
        found    (filterv #(device-series/matches-query? (:q v) %) all)
        ;; Silent means no lookup at all reached Pi-hole, hidden ones included.
        active   (cond-> (map :key all)
                   (:qt rc) (concat (keys (counts/device-totals (assoc rc :qt nil) :tables
                                                                (first (:base v)) (second (:base v))))))
        silent   (if pivot
                   []
                   (->> (silent-devices/for-view rc v active (:pihole-ips deps))
                        (filterv (partial device-series/matches-query? (:q v)))
                        (card-features/run features :silent req)))
        tagged?  #(device-tags/matches? (:tags v) (:tags %))]
    {:view   (pages/view-region v
                                (filterv tagged? found)
                                (assoc ctx
                                       :now       now
                                       :features  features
                                       :peak-median (device-picks/page-median (map :minutes all))
                                       :facets    (device-tags/facets (into found silent) (:tags v)
                                                                      (card-features/flag-tags features))
                                       :silent    (filterv tagged? silent)
                                       :pivot     (some-> pivot (dissoc :counts :reach :daily))
                                       :hidden    (some-> (card-features/read-of req :hidden) (dissoc :by-device))
                                       :breakdown (breakdown rc v (map :key all))))
     :status (pages/status-line ctx zone)}))

(defn page
  "GET / : the full page for the view in the query string."
  [deps]
  (fn [request]
    (let [{:keys [view status]} (render-view deps (:query-params request) (:remote-addr request))]
      (response/html 200 (pages/page view {:nonce (:csp-nonce request) :status status
                                           :sign-out? (some? (:ui-password deps))})))))

(defn view
  "GET /view : Datastar patches of `#view` and the header's `#status` for
  the view in the query string."
  [deps]
  (fn [request]
    (response/sse
     (fn [gen]
       (let [{:keys [view status]} (render-view deps (:query-params request) (:remote-addr request))]
         (d*/patch-elements! gen (pages/fragment view))
         (d*/patch-elements! gen (pages/fragment status)))))))

(defn domain-lists-rows
  "GET /domain-lists : the open device's four lists in the view in the query
  string, every row of them (the page lists the first 100), as HTML for
  `js/domain-lists.js` to order and filter. 404 when no device is open."
  [{:keys [ds zone]}]
  (fn [{:keys [query-params]}]
    (let [now (time/now-whole-seconds)
          v   (vr/view query-params zone now)]
      (if-let [open (:open v)]
        (let [rc    (read-context/build ds zone now (:qtype v))
              [f t] (or (:sel v) [(:from v) (:to v)])]
          (response/html 200 (pages/fragment (pages/domain-lists
                                              (domain-lists rc open f t (period/split-days zone f t) nil)
                                              v zone))))
        (response/html 404 "")))))

(defn ingest-now
  "POST /ingest : queue an ingest run. 202 when queued, 409 when one runs."
  [{:keys [ingest]}]
  (fn [_]
    (let [queued? (schedule/request-run! ingest)]
      (response/json (if queued? 202 409) {:queued queued?}))))

(defn ingest-status
  "GET /ingest : the ingest status as JSON (the client polls it after a Fetch now)."
  [{:keys [ingest]}]
  (fn [_]
    (response/json 200 (select-keys (schedule/status ingest) [:running? :last-run :last-error]))))

(defn domain-info
  "GET /domain-info?d=DOMAIN : what the domain is for, as JSON (see
  `whiterose.domain.info/info`). 400 for a malformed name."
  [{:keys [ds]}]
  (fn [{:keys [query-params]}]
    (let [d (get query-params :d (get query-params "d"))]
      (if (domain-info/domain? d)
        (response/json 200 (domain-info/info ds d))
        (response/json 400 {:error "Not a domain name."})))))

(defn healthz
  "GET /healthz : 200 when the database answers, with the last ingest times."
  [{:keys [ds ingest]}]
  (fn [_]
    (let [db-ok? (try (= 1 (:one (jdbc/execute-one! ds ["SELECT 1 AS one"]))) (catch Exception e (log/warn e "health check") false))
          status (schedule/status ingest)]
      (response/json (if db-ok? 200 503) {:db         (if db-ok? "ok" "down")
                                          :last-run   (:last-run status)
                                          :last-error (:last-error status)}))))
