(ns whiterose.web.pages
  "Hiccup for the page and the `#view` region that navigation patches.

  The page works without JavaScript (every control is a link or a GET form);
  with it, `js/navigate.js` turns those into Datastar requests that patch
  `#view` in place and keep the browser history in step."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [jsonista.core :as json]
            [whiterose.device-tags :as device-tags]
            [whiterose.view-range :as vr])
  (:import (java.time Instant ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(def navigate-bridge
  "The `<body>` Datastar expression: fetch `/view` for the query string in the
  event detail and patch what it sends. The client modules dispatch
  `wr-navigate` after writing the address bar."
  "@get('/view'+evt.detail.q,{retryMaxCount:0})")

(defn- fmt-num [n] (format "%,d" (long n)))

(def ^:private short-dt (DateTimeFormatter/ofPattern "MMM d HH:mm"))

(defn- fmt-time [^ZoneId zone epoch]
  (when epoch
    (.format short-dt (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long epoch)) zone))))

(defn- nav-link
  "An `<a>` to `/` + `query`, disabled-looking when `query` is nil."
  [query label attrs]
  (if query
    [:a.btn (merge {:href (str "/" query) :data-nav ""} attrs) label]
    [:span.btn.disabled (merge {:aria-disabled "true"} attrs) label]))

(defn- toolbar
  [{:keys [mode day today zoomed?] :as v} zone]
  (let [links (vr/links v)]
    [:nav.toolbar {:aria-label "Time range"}
     (nav-link (:prev-day links) "◀" {:title "Previous day" :aria-label "Previous day"})
     [:form.day {:method "get" :action "/"}
      [:input {:type "date" :name "day" :value (str day) :max (str today) :aria-label "Day"}]
      (when (:open v) [:input {:type "hidden" :name "open" :value (:open v)}])
      [:noscript [:button.btn {:type "submit"} "Go"]]]
     (nav-link (:next-day links) "▶" {:title "Next day" :aria-label "Next day"})
     [:a.btn (cond-> {:href (str "/" (:last-24h links)) :data-nav ""} (= :last24 mode) (assoc :aria-current "true")) "Last 24 h"]
     [:span.range (vr/range-label zone (:from v) (:to v))]
     (when zoomed?
       (list (nav-link (:zoom-out links) "Zoom out" {:title "Zoom out (or double-click a chart)"})
             (nav-link (:reset links) "Reset zoom" {:title "Back to the whole range"})))
     [:span.hint "Drag on a chart to zoom · double-click to zoom out"]]))

(defn- status-line
  [{:keys [coverage ingest]} zone]
  (let [{:keys [fetched-from fetched-until]} coverage
        {:keys [running? last-error]} ingest]
    [:span#status.status
     (str/join " · "
               (cond-> []
                 fetched-from  (conj (str "history since " (fmt-time zone fetched-from)))
                 fetched-until (conj (str "fetched up to " (fmt-time zone fetched-until)))
                 (nil? fetched-until) (conj "nothing fetched yet")
                 running?      (conj "fetching…")
                 last-error    (conj (str "last fetch failed: " last-error))))]))

(defn- blocked-share
  "\"12 blocked (3.4%)\", or nil when nothing was blocked."
  [blocked total]
  (when (pos? blocked)
    (format "%s blocked (%.1f%%)" (fmt-num blocked) (* 100.0 (/ blocked total)))))

(defn- legend []
  [:span.legend {:aria-label "Bar colors"}
   [:span.key [:i.swatch.allowed] "allowed"]
   [:span.key [:i.swatch.blocked] "blocked"]
   [:span.key [:i.swatch.other] "other (errors, no answer)"]])

(defn- plural [n word] (str (fmt-num n) " " word (when-not (= 1 n) "s")))

(defn- domain-list
  "One verdict's column of a breakdown."
  [verdict title {:keys [domains requests] n-domains :count}]
  (let [listed (count domains)]
    [:div.domains
     [:h3 [:i {:class (str "swatch " verdict)}] title
      [:span.count (str " · " (plural n-domains "domain") " · " (plural requests "request"))]]
     (if (seq domains)
       [:ol (for [{:keys [domain] n :count} domains]
              [:li [:span.domain {:tabindex "0"} domain] [:span.n (fmt-num n)]])]
       [:p.none "None."])
     (when (> n-domains listed)
       [:p.more (str "and " (plural (- n-domains listed) "more domain") ", "
                     (plural (- requests (reduce + (map :count domains))) "request"))])]))

(def ^:private hm (DateTimeFormatter/ofPattern "HH:mm"))

(defn- when-text
  "\"Dec 2 10:50\", or \"Dec 2 10:50–11:05\" for a span."
  [zone first-at last-at]
  (let [z #(ZonedDateTime/ofInstant (Instant/ofEpochSecond (long %)) zone)]
    (if (< (- last-at first-at) 60)
      (fmt-time zone first-at)
      (str (fmt-time zone first-at) "–"
           (if (= (.toLocalDate ^ZonedDateTime (z first-at)) (.toLocalDate ^ZonedDateTime (z last-at)))
             (.format hm (z last-at))
             (fmt-time zone last-at))))))

(defn- lan-list
  "One direction of a device's home-network lookups: `side` is :to (devices it
  looked up) or :from (devices that looked it up)."
  [title edges side zone]
  [:div.domains
   [:h3 title [:span.count (str " · " (plural (count edges) "device"))]]
   (if (seq edges)
     [:ol (for [{:keys [ip count first last] :as e} edges
                :let [who (get e (if (= side :to) :to-name :from-name))]]
            [:li [:span.who (or who "Unknown device")
                  (when (and who (:approximate? e))
                    [:span.ip {:title "No IP history covers that moment: the device that used this address closest in time"}
                     " (probably)"])
                  [:span.ip (str " " ip)]]
             [:span.n {:title (str (plural count "lookup") " · " (when-text zone first last))}
              (str (when-text zone first last) " · " (fmt-num count) "×")]])]
     [:p.none "None."])])

(defn- breakdown-panel
  [{:keys [domains log-from from to looked-up looked-up-by]} v zone]
  [:div.breakdown
   (when (:sel v)
     [:p.selection
      [:span (str "Bar " (when-text zone from (- to 60)) (when (> (- to from) 60) (str " (" (quot (- to from) 60) " min)"))
                  " only")]
      [:a.btn.clear {:href (str "/" (:unsel (vr/links v))) :data-nav ""} "Whole window"]])
   (when (and log-from (< from log-from))
     [:p.note (str "Domains are kept for the configured retention; lookups before "
                   (fmt-time zone log-from) " are no longer listed.")])
   [:div.lists
    (domain-list "blocked" "Blocked" (:blocked domains))
    (domain-list "allowed" "Allowed" (:allowed domains))]
   [:div.lists.lan
    (lan-list "Home devices it looked up" looked-up :to zone)
    (lan-list "Looked up by" looked-up-by :from zone)]
   [:p.note "Reverse lookups of home addresses (who is 192.168.x.y?) other than its own: a device reaching
            for another one, or mapping the network. Intent, not traffic."]])

(def ^:private stale-seconds
  "A Deco unit last seen longer ago than this is shown as the last one."
  900)

(defn- pill
  "A tag as a link that adds it to the filter, or removes it when selected.
  With `n`, the number of devices that have it."
  [v {:keys [id kind label last-seen]} {:keys [now zone n]}]
  (let [on?    (contains? (:tags v) id)
        stale? (and last-seen now (> (- now last-seen) stale-seconds))
        prefix (device-tags/kind-label kind)]
    [:a {:class    (cond-> (str "pill " (name kind)) on? (str " on") stale? (str " stale"))
         :href     (str "/" (vr/tag-query v id))
         :data-nav ""
         :title    (str (if on? "Stop filtering on " "Show only devices with ")
                        (if prefix (str prefix " " label) label)
                        (when stale? (str " (last connected " (fmt-time zone last-seen) ")")))}
     (when prefix [:span.kind prefix])
     label
     (when stale? [:span.kind "last"])
     (when n [:span.n (fmt-num n)])]))

(defn- tag-bar
  "Every tag of the view's devices, to filter on, and a way to clear the filter."
  [v facets]
  (when (seq facets)
    [:nav.tagbar {:aria-label "Filter by tag"}
     (for [f facets] (pill v f {:n (:count f)}))
     (when (seq (:tags v))
       [:a.btn.clear {:href (str "/" (vr/untagged-query v)) :data-nav ""} "Clear tags"])]))

(defn- device-card
  [{:keys [key name named? mac vendor ips total blocked peak bars tags looked-up]} per v
   {:keys [breakdown zone now]}]
  (let [share (blocked-share blocked total)
        open? (= key (:key breakdown))
        panel (str "domains-" (str/replace key #"[^0-9A-Za-z]" "-"))]
    [:section.card {:data-filter (str/lower-case (str/join " " (remove nil? (concat [name mac vendor] ips (map :label tags)))))}
     [:div.head
      [:div.name name (when-not named? [:span.tag "no nickname"])
       [:a.btn.toggle {:href          (str "/" (if open? (:close (vr/links v)) (vr/open-query v key)))
                       :data-nav      ""
                       :aria-expanded (str open?)
                       :aria-controls panel
                       :title         "Blocked and allowed domains in this time window"}
        (if open? "Domains ▴" "Domains ▾")]]
      [:div.stats (str/join " · " (remove nil? [(str (fmt-num total) " requests") share
                                               (str "peak " (fmt-num peak) per)]))]]
     [:div.sub (str/join " · " (remove str/blank? (concat [mac vendor] [(str/join ", " ips)])))]
     (when (or (seq tags) (seq looked-up))
       [:div.pills
        (for [t tags] (pill v t {:now now :zone zone}))
        (when (seq looked-up)
          [:a.pill.lan {:href     (str "/" (vr/open-query v key))
                        :data-nav ""
                        :title    "It asked for the names of other home devices' addresses in this window"}
           [:span.kind "Looked up"] (plural (count looked-up) "home device")])])
     [:wr-chart {:data-device  key
                 :data-blocked (str/join "," (:blocked bars))
                 :data-allowed (str/join "," (:allowed bars))
                 :data-other   (str/join "," (:other bars))
                 :data-peak    peak
                 :role         "img"
                 :aria-label   (str name ": " total " requests" (when share (str ", " share))
                                    ", peak " peak per)}]
     (when open?
       [:div {:id panel} (breakdown-panel breakdown v zone)])]))

(defn view-region
  "The `#view` region for view `v` and its `devices` (from
  `whiterose.device-series/series`), with ingest `status` and `coverage`."
  [{:keys [from to bucket zoomed?] :as v} devices {:keys [zone] :as ctx}]
  (let [per        (if (= 60 bucket) "/min" (str "/" (quot bucket 60) " min"))
        total      (reduce + (map :total devices))
        blocked    (reduce + (map :blocked devices))
        {:keys [fetched-from fetched-until]} (:coverage ctx)]
    [:div#view {:data-from    from
                :data-to      to
                :data-bucket  bucket
                :data-zone    (str zone)
                :data-zoomed  (str zoomed?)
                :data-self    (:self (vr/links v))
                :data-zoom-base (vr/zoom-prefix v)
                :data-pick-base (vr/pick-prefix v)
                :data-sel-from  (first (:sel v))
                :data-sel-to    (second (:sel v))
                :data-covered-from  (some-> fetched-from long)
                :data-covered-until (some-> fetched-until long)
                :data-ticks   (json/write-value-as-string (vr/ticks zone from to))}
     (toolbar v zone)
     [:p.meta
      [:span (str/join " · " (remove nil? [(str (fmt-num total) " requests") (blocked-share blocked total)
                                            (str (count devices) " devices")
                                            (str "one bar per " (if (= 60 bucket) "minute" (str (quot bucket 60) " minutes")))]))]
      (legend)
      (status-line ctx zone)]
     (tag-bar v (:facets ctx))
     (if (seq devices)
       (into [:div#devices] (map #(device-card % per v ctx)) devices)
       [:p.empty (cond
                   (seq (:tags v)) "No device has these tags in this period."
                   (and fetched-from (< from fetched-until) (> to fetched-from)) "No requests in this period."
                   :else "No history fetched for this period.")])]))

(defn- module [src nonce]
  [:script {:type "module" :src src :nonce nonce}])

(defn page
  "The full HTML document around the `#view` region."
  [view-hiccup {:keys [nonce]}]
  (str "<!DOCTYPE html>\n"
       (h/html
        [:html {:lang "en"}
         [:head
          [:meta {:charset "utf-8"}]
          [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
          [:meta {:name "color-scheme" :content "light dark"}]
          [:title "whiterose · DNS by device"]
          [:link {:rel "icon" :href "/favicon.svg" :type "image/svg+xml"}]
          [:link {:rel "stylesheet" :href "/app.css"}]
          (module "/datastar.js" nonce)
          (module "/js/main.js" nonce)]
         [:body {"data-on:wr-navigate" navigate-bridge}
          [:main
           [:header.top
            [:div
             [:h1 "whiterose"]
             [:p.tagline "DNS requests per device, per minute"]]
            [:div.controls
             [:input#filter {:type "search" :placeholder "Filter by name, MAC or IP" :aria-label "Filter devices"}]
             [:div.seg {:role "group" :aria-label "Y scale"}
              [:button {:type "button" :data-scale "own" :aria-pressed "true"} "Scale per device"]
              [:button {:type "button" :data-scale "shared" :aria-pressed "false"} "Shared scale"]]
             [:button#fetch-now.btn {:type "button" :title "Fetch new lookups from Pi-hole now"} "Fetch now"]]]
           view-hiccup]
          [:div#tip {:role "tooltip"}]]])))

(defn fragment
  "HTML of `hiccup`, for an SSE patch."
  [hiccup]
  (str (h/html hiccup)))
