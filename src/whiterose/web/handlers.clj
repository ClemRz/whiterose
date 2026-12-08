(ns whiterose.web.handlers
  "Ring handlers: the page, the `#view` patch stream, on-demand ingest, health."
  (:require [clojure.tools.logging :as log]
            [jsonista.core :as json]
            [next.jdbc :as jdbc]
            [starfederation.datastar.clojure.api :as d*]
            [starfederation.datastar.clojure.api.sse :as sse]
            [starfederation.datastar.clojure.protocols :as d*-protocols]
            [whiterose.card-order :as card-order]
            [whiterose.device-merges :as device-merges]
            [whiterose.device-picks :as device-picks]
            [whiterose.device-series :as device-series]
            [whiterose.device-tags :as device-tags]
            [whiterose.domain-devices :as domain-devices]
            [whiterose.domain-info :as domain-info]
            [whiterose.first-seen :as first-seen]
            [whiterose.lan-lookups :as lan-lookups]
            [whiterose.mac :as mac]
            [whiterose.presence :as presence]
            [whiterose.query-types :as query-types]
            [whiterose.retry-bursts :as retry-bursts]
            [whiterose.silent-devices :as silent-devices]
            [whiterose.source-status :as source-status]
            [whiterose.store.devices :as devices]
            [whiterose.store.device-attrs :as device-attrs]
            [whiterose.ingest-schedule :as schedule]
            [whiterose.store.ingest-state :as ingest-state]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.merges :as merges]
            [whiterose.unusual-hours :as unusual-hours]
            [whiterose.view-range :as vr]
            [whiterose.web.pages :as pages])
  (:import (java.util.concurrent.locks ReentrantLock)))

(defn- now-seconds [] (quot (System/currentTimeMillis) 1000))

(defn- sources
  "The status lights of Pi-hole and the Deco at `now`
  (`whiterose.source-status`): {:lights {source light} :stale-since
  :presence}, `:presence` being what device presence needs
  (`whiterose.presence/context`)."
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

(declare labeled-edges)

(defn- breakdown
  "The open device of view `v`: its domains and home-network lookups in the
  selected bar (or the whole window), what it did there for the first time,
  and since when the raw log is complete (older lookups were pruned). The
  window's whole days list their domains from the daily counts, kept
  forever; only the hours around them come from the raw log, so `:lost?`
  when some of those are older than it. A merged device's MACs are one
  device (`intervals`). Under query-type filter `qt`, the domains and first
  sightings leave out PTR lookups, and `:untyped?` when the window has days
  before they are told apart (left out); home-network lookups are PTR
  lookups and are listed whatever the filter."
  [ds zone {:keys [open from to sel]} view-keys records intervals qt]
  (when open
    (let [[f t]    (or sel [from to])
          es       (labeled-edges ds f t view-keys intervals)
          split    (vr/split-days zone f t)
          log-from (lookups/oldest-at ds)
          since    (:since-day qt)]
      {:key          open
       :from         f
       :to           t
       :domains      (lookups/domain-counts ds open split domain-list-limit intervals qt)
       :firsts       (first-seen/for-device ds zone open f t records intervals qt)
       :looked-up    (filterv #(= open (:from %)) es)
       :looked-up-by (filterv #(= open (:to %)) es)
       :log-from     log-from
       :daily?       (boolean (seq (:days split)))
       :lost?        (boolean (and log-from (some (fn [[a _]] (< a log-from)) (:spans split))))
       :untyped?     (boolean (and since (some #(neg? (compare % since)) (:days split))))
       :since        (:since qt)})))

(defn- with-tags
  "`devices` with their `:tags`: a merged device's are the newest of the
  MACs it is `now` (`whiterose.device-merges/current-macs`)."
  [ds devices tag-config intervals now]
  (let [macs  (into {} (keep (fn [{:keys [mac]}] (when mac [mac (device-merges/current-macs intervals mac now)])))
                    devices)
        attrs (device-attrs/current ds (vec (into #{} cat (vals macs))))]
    (mapv (fn [{:keys [mac] :as d}]
            (assoc d :tags (if mac
                             (device-tags/tags mac (device-merges/newest-attrs attrs (get macs mac)) tag-config)
                             [])))
          devices)))

(defn- labeled-edges
  "`whiterose.lan-lookups/edges` in [from, to), each with `:from-name` and
  `:to-name`, named as the cards of the view's devices (`view-keys`) are, so
  shared nicknames carry the same short MAC."
  [ds from to view-keys intervals]
  (let [es     (lan-lookups/edges ds from to intervals)
        keys   (into (set view-keys) (comp (mapcat (juxt :from :to)) (remove nil?)) es)
        labels (device-series/device-labels keys (devices/labels ds (filterv mac/normalize keys) nil))
        label  #(:name (get labels %))]
    (mapv #(cond-> (assoc % :from-name (label (:from %)))
             (:to %) (assoc :to-name (label (:to %))))
          es)))

(defn- with-lan-lookups
  "`devices` with `:looked-up` (home devices each one looked up in the window)
  and `:looked-up-by`."
  [ds devices {:keys [from to]} intervals]
  (let [es     (labeled-edges ds from to (map :key devices) intervals)
        out    (group-by :from es)
        in     (group-by :to es)]
    (mapv #(assoc % :looked-up (get out (:key %) []) :looked-up-by (get in (:key %) [])) devices)))

(defn- with-firsts
  "`devices` with `:new` {:domains n :companies n :device first-seen}: what
  each one did for the first time in the window (`whiterose.first-seen`)."
  [devices {:keys [counts] new-devices :devices}]
  (mapv (fn [{:keys [key] :as d}]
          (assoc d :new (cond-> (merge {:domains 0 :companies 0} (get counts key))
                          (get new-devices key) (assoc :device (get new-devices key)))))
        devices))

(defn- with-presence
  "`devices` with `:presence`, whether each is online now
  (`whiterose.presence/state`); nil for a card that is not a device's MAC. A
  merged device was last seen when the latest of the MACs it is `now` was."
  [ds devices ctx intervals now]
  (let [macs (into {} (keep (fn [{:keys [mac]}] (when mac [mac (device-merges/current-macs intervals mac now)])))
                   devices)
        seen (leases/last-seen ds (vec (into #{} cat (vals macs))))]
    (mapv #(assoc % :presence (when-let [m (:mac %)]
                                (presence/state (some->> (seq (keep seen (get macs m))) (reduce max)) ctx)))
          devices)))

(defn- with-unusual-hours
  "`devices` with `:hours`, the baseline of their usual hours, and
  `:unusual`, the window's spans at hours each one is usually quiet
  (`whiterose.unusual-hours`)."
  [ds zone devices v fetched-from intervals qt]
  (let [by-device (unusual-hours/for-view ds zone v (mapv :key devices) fetched-from intervals qt)]
    (mapv (fn [{:keys [key] :as d}]
            (let [{:keys [baseline spans]} (get by-device key)]
              (assoc d :hours baseline :unusual spans)))
          devices)))

(defn- with-retry-bursts
  "`devices` with `:retries`, the window's bursts of asking again
  (`whiterose.retry-bursts`)."
  [ds devices v intervals qt]
  (let [by-device (retry-bursts/for-view ds v (mapv :key devices) intervals qt)]
    (mapv #(assoc % :retries (get by-device (:key %) [])) devices)))

(defn- with-flags
  "`devices` with their window's flag tags (`whiterose.device-tags/flags`)."
  [devices]
  (mapv #(update % :tags into (device-tags/flags %)) devices))

(defn- with-reach
  "`devices` with the pivot's `:reach` (first and last sighting of its target)
  and `:daily` (its lookups on days only the daily counts hold)."
  [devices {:keys [reach daily]}]
  (mapv #(assoc % :reach (get reach (:key %)) :daily (get daily (:key %))) devices))

(defn- viewer
  "The device viewing the page, {:key :ip}: the device whose MAC holds an
  open lease on `ip`, the address the request came from, named through the
  merges in force `now`. Nil when no open lease answers for `ip` (a request
  from loopback, through a proxy, or from an address the last runs did not
  see)."
  [ds intervals ip now]
  (when-let [m (some->> ip (leases/open-lease ds) :mac)]
    {:key (device-merges/device-at intervals m now) :ip ip}))

(defn- with-you
  "`devices` with `:you`, the viewer's address, on the viewer's device
  (`viewer`)."
  [devices {:keys [key ip]}]
  (mapv #(cond-> % (and key (= key (:key %))) (assoc :you ip)) devices))

(defn- hidden
  "What query-type filter `qt` hides in view `v`'s window, nil without one:
  {:by-device {device n} :lookups n :since}, the PTR lookups of each
  device (of the pivot's target, under one) and in all, and since when PTR
  lookups are told apart."
  [ds {:keys [from to]} qt pivot intervals]
  (when qt
    (let [h  (query-types/hidden-filter qt)
          by (if pivot
               (lookups/target-device-totals ds (:target pivot) from to intervals h)
               (lookups/device-totals ds from to intervals h))]
      {:by-device by
       :lookups   (reduce + 0 (vals by))
       :since     (:since qt)})))

(defn- with-hidden
  "`devices` with `:hidden`, their lookups the query-type filter hides."
  [devices hidden]
  (cond->> devices
    hidden (mapv #(assoc % :hidden (get-in hidden [:by-device (:key %)])))))

(defn- render-view
  "{:view hiccup :status hiccup}: the `#view` region and the freshness line
  in the header for the view in `query-params`. A pivot (`?domain=`,
  `?company=`) lists only the devices that reach its target, their traces
  counting its lookups only, with no home-network lookups, first sightings,
  unusual hours, retry bursts or silent devices: those are about all of a device's
  lookups. The merges in force are read once, here: every read below takes
  them, so a merged device's MACs are one card throughout. So is the
  query-type filter (`?qtype=-PTR`, `whiterose.query-types`): every count
  below leaves out what it hides, except the home-network lookups (PTR
  lookups by nature) and the silent devices (any lookup reached Pi-hole).
  The device that holds `viewer-ip` is marked `:you` (`viewer`)."
  [{:keys [ds zone] :as deps} query-params viewer-ip]
  (let [now     (now-seconds)
        v       (vr/view query-params zone now)
        ctx     (view-context deps now)
        records {:lookups-from (get-in ctx [:coverage :fetched-from])
                 :devices-from (devices/records-from ds)}
        merged  (merges/intervals ds zone)
        qt      (query-types/lookup-filter zone (:qtype v)
                                           (query-types/counted-from zone (ingest-state/get-number ds :ptr-counted-from)))
        you     (viewer ds merged viewer-ip now)
        tagged  #(with-tags ds % (select-keys deps [:group-names :isolated]) merged now)
        present #(with-presence ds % (get-in ctx [:sources :presence]) merged now)
        pivot   (domain-devices/for-view ds zone v records merged qt)
        firsts  (if pivot {} (first-seen/for-view ds zone v records merged qt))
        all     (if pivot
                  (-> (device-series/series ds v merged (:counts pivot))
                      tagged
                      (with-reach pivot)
                      present)
                  (-> (device-series/series ds v merged nil qt)
                      tagged
                      (#(with-lan-lookups ds % v merged))
                      (with-firsts firsts)
                      (#(with-unusual-hours ds zone % v (get-in ctx [:coverage :fetched-from]) merged qt))
                      (#(with-retry-bursts ds % v merged qt))
                      with-flags
                      present))
        hides   (hidden ds v qt pivot merged)
        all     (card-order/arrange (:sort v) (with-you (with-hidden all hides) you))
        found   (filterv #(device-series/matches-query? (:q v) %) all)
        ;; Silent means no lookup at all reached Pi-hole, hidden ones included.
        active  (cond-> (map :key all)
                  qt (concat (keys (lookups/device-totals ds (first (:base v)) (second (:base v)) merged))))
        silent  (if pivot
                  []
                  (-> (silent-devices/for-view ds v active (:pihole-ips deps) merged)
                      tagged
                      (#(filterv (partial device-series/matches-query? (:q v)) %))
                      (with-firsts firsts)
                      present
                      (with-you you)))
        tagged? #(device-tags/matches? (:tags v) (:tags %))]
    {:view   (pages/view-region v
                                (filterv tagged? found)
                                (assoc ctx
                                       :now       now
                                       :peak-median (device-picks/page-median (map :minutes all))
                                       :facets    (device-tags/facets (into found silent) (:tags v))
                                       :silent    (filterv tagged? silent)
                                       :pivot     (some-> pivot (dissoc :counts :reach :daily))
                                       :hidden    (some-> hides (dissoc :by-device))
                                       :breakdown (breakdown ds zone v (map :key all) records merged qt)))
     :status (pages/status-line ctx zone)}))

(defn page
  "GET / : the full page for the view in the query string."
  [deps]
  (fn [request]
    (let [{:keys [view status]} (render-view deps (:query-params request) (:remote-addr request))]
      {:status  200
       :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"}
       :body    (pages/page view {:nonce (:csp-nonce request) :status status
                                  :sign-out? (some? (:ui-password deps))})})))

(defn- event-buffer
  "An SSE generator writing events, in wire format, into `sb`."
  [^StringBuilder sb]
  (let [lock (ReentrantLock.)]
    (reify d*-protocols/SSEGenerator
      (send-event! [_ event-type data-lines opts]
        (sse/write-event! sb event-type data-lines opts)
        true)
      (get-lock [_] lock)
      (close-sse! [_] true)
      (sse-gen? [_] true))))

(defn sse-response
  "A complete SSE response whose events `write!` sends to the generator."
  [write!]
  (let [sb (StringBuilder.)]
    (write! (event-buffer sb))
    {:status  200
     :headers {"Content-Type" "text/event-stream" "Cache-Control" "no-store"}
     :body    (str sb)}))

(defn view
  "GET /view : Datastar patches of `#view` and the header's `#status` for
  the view in the query string."
  [deps]
  (fn [request]
    (sse-response
     (fn [gen]
       (let [{:keys [view status]} (render-view deps (:query-params request) (:remote-addr request))]
         (d*/patch-elements! gen (pages/fragment view))
         (d*/patch-elements! gen (pages/fragment status)))))))

(defn ingest-now
  "POST /ingest : queue an ingest run. 202 when queued, 409 when one runs."
  [{:keys [ingest]}]
  (fn [_]
    (let [queued? (schedule/request-run! ingest)]
      {:status  (if queued? 202 409)
       :headers {"Content-Type" "application/json"}
       :body    (json/write-value-as-string {:queued queued?})})))

(defn ingest-status
  "GET /ingest : the ingest status as JSON (the client polls it after a Fetch now)."
  [{:keys [ingest]}]
  (fn [_]
    {:status  200
     :headers {"Content-Type" "application/json" "Cache-Control" "no-store"}
     :body    (json/write-value-as-string (select-keys (schedule/status ingest) [:running? :last-run :last-error]))}))

(defn- json-response [status body]
  {:status  status
   :headers {"Content-Type" "application/json" "Cache-Control" "no-store"}
   :body    (json/write-value-as-string body)})

(defn domain-info
  "GET /domain-info?d=DOMAIN : what the domain is for, as JSON (see
  `whiterose.domain-info/info`). 400 for a malformed name."
  [{:keys [ds]}]
  (fn [{:keys [query-params]}]
    (let [d (get query-params :d (get query-params "d"))]
      (if (domain-info/domain? d)
        (json-response 200 (domain-info/info ds d))
        (json-response 400 {:error "Not a domain name."})))))

(defn healthz
  "GET /healthz : 200 when the database answers, with the last ingest times."
  [{:keys [ds ingest]}]
  (fn [_]
    (let [db-ok? (try (= 1 (:one (jdbc/execute-one! ds ["SELECT 1 AS one"]))) (catch Exception e (log/warn e "health check") false))
          status (schedule/status ingest)]
      {:status  (if db-ok? 200 503)
       :headers {"Content-Type" "application/json" "Cache-Control" "no-store"}
       :body    (json/write-value-as-string {:db         (if db-ok? "ok" "down")
                                             :last-run   (:last-run status)
                                             :last-error (:last-error status)})})))
