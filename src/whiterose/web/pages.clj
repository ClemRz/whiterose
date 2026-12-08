(ns whiterose.web.pages
  "Hiccup for the page and the `#view` region that navigation patches.

  The page reads as a drum record: one shared time axis, then one row per
  device, its name, addresses and tags in a fixed left column and its trace across
  the rest, with red-pen picks (`whiterose.device-picks`) on the moments
  worth a look and a red-pen underline under the hours a device is usually
  quiet in and was busy (`whiterose.unusual-hours`).

  The page works without JavaScript (every control is a link or a GET form);
  with it, `js/navigate.js` turns those into Datastar requests that patch
  `#view` (and the header's `#status`) in place and keep the browser history
  in step."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [jsonista.core :as json]
            [whiterose.card-order :as card-order]
            [whiterose.device-picks :as device-picks]
            [whiterose.device-series :as device-series]
            [whiterose.device-tags :as device-tags]
            [whiterose.domain-info :as domain-info]
            [whiterose.lan-lookups :as lan-lookups]
            [whiterose.mac :as mac]
            [whiterose.query-types :as query-types]
            [whiterose.source-status :as source-status]
            [whiterose.retry-bursts :as retry-bursts]
            [whiterose.unusual-hours :as unusual-hours]
            [whiterose.view-range :as vr])
  (:import (java.time Instant LocalDate ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(def navigate-bridge
  "The `<body>` Datastar expression: fetch `/view` for the query string in the
  event detail and patch what it sends. The client modules dispatch
  `wr-navigate` after writing the address bar."
  "@get('/view'+evt.detail.q,{retryMaxCount:0})")

(defn- fmt-num [n] (format "%,d" (long n)))

(def ^:private short-dt (DateTimeFormatter/ofPattern "MMM d HH:mm"))
(def ^:private short-day (DateTimeFormatter/ofPattern "MMM d"))

(defn- fmt-time [^ZoneId zone epoch]
  (when epoch
    (.format short-dt (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long epoch)) zone))))

(defn- plural
  ([n word] (plural n word (str word "s")))
  ([n word words] (str (fmt-num n) " " (if (= 1 n) word words))))

(defn- hidden-inputs
  "Hidden inputs carrying `params` (see `whiterose.view-range/query-pairs`)
  through a GET form."
  [params]
  (for [[k value] (vr/query-pairs params)]
    [:input {:type "hidden" :name k :value value}]))

(defn- nav-link
  "An `<a>` to `/` + `query`, or a disabled, non-link control when `query`
  is nil."
  [query label attrs]
  (if query
    [:a.btn (merge {:href (str "/" query) :data-nav ""} attrs) label]
    [:span.btn.disabled (merge {:aria-disabled "true"} attrs) label]))

(defn- with-attrs
  "Hiccup element `el` with `attrs` merged into its attribute map."
  [[tag & more] attrs]
  (let [[a body] (if (map? (first more)) [(first more) (rest more)] [{} more])]
    (into [tag (merge a attrs)] body)))

(def ^:private interactive-tags #{"a" "button" "input" "select" "summary" "textarea"})

(defn- hint
  "A trigger and its hint, the page's one pattern for static hints: the
  trigger (Hiccup), described (`aria-describedby`) by a sibling `content`
  with `id`, unique on the page. CSS shows the hint while the trigger is
  hovered or has keyboard focus, and while the hint itself is hovered; a
  trigger that is not a control is made focusable, and shows its hint on
  any focus (a tap), so it works without JavaScript. `js/hint.js` adds Esc
  to dismiss it and a second tap or click to toggle it, and moves it to
  whichever side of its trigger keeps it on screen. `:block?` for content
  that is not phrasing (a list); `:class` names the wrapper for its region."
  ([id trigger content] (hint id trigger content nil))
  ([id trigger content {:keys [block? class]}]
   (let [tag (first (str/split (name (first trigger)) #"[.#]"))]
     [(if block? :div.hint :span.hint) (when class {:class class})
      (with-attrs trigger (cond-> {:aria-describedby id}
                            (not (interactive-tags tag)) (assoc :tabindex "0")))
      [(if block? :div.hint-tip :span.hint-tip) {:id id :role "tooltip"} content]])))

(defn- hint-id
  "A hint's id: `parts` joined by `-`, anything but letters and digits turned
  to `-` (device keys are MACs and IPs)."
  [& parts]
  (str "hint-" (str/replace (str/join "-" (map #(if (keyword? %) (name %) (str %)) parts)) #"[^0-9A-Za-z]" "-")))

(def ^:private arrow-left
  [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"} [:path {:d "M10 3 5 8l5 5"}]])

(def ^:private arrow-right
  [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"} [:path {:d "m6 3 5 5-5 5"}]])

(def ^:private kind-icons
  "A tag kind's mark, drawn where its name would be: Wi-Fi arcs, two people
  for a Deco group, a location pin for the Deco a device is connected to
  (Decos are named for the room they sit in)."
  {:network "M1.5 6a9.5 9.5 0 0 1 13 0M4 8.75a6 6 0 0 1 8 0M8 12.5v.01"
   :group   "M6 7a2.25 2.25 0 1 0 0-4.5A2.25 2.25 0 0 0 6 7ZM1.5 13.5a4.5 4.5 0 0 1 9 0M10.5 2.6a2.25 2.25 0 0 1 0 4.3M12 9.2a4.5 4.5 0 0 1 2.5 4.3"
   :deco    "M8 14.5S3.25 10 3.25 6.25a4.75 4.75 0 0 1 9.5 0C12.75 10 8 14.5 8 14.5ZM8 8a1.75 1.75 0 1 0 0-3.5A1.75 1.75 0 0 0 8 8Z"})

(def ^:private looked-up-icon
  "A magnifier: the mark of the looked-up flag, on its filter tag and on a
  card."
  [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
   [:path {:d "M7 12A5 5 0 1 0 7 2a5 5 0 0 0 0 10ZM10.5 10.5 14 14"}]])

(def ^:private retries-icon
  "A circling arrow, asking again: the mark of the no-answer flag, on its
  filter tag and on a card."
  [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
   [:path {:d "M13.5 8a5.5 5.5 0 1 1-1.6-3.9M12.25 1.5v2.75H9.5"}]])

(def ^:private flag-icons
  "A flag's mark, drawn before its label."
  {(:id device-tags/looked-up-flag) looked-up-icon
   (:id device-tags/no-answer-flag) retries-icon})

(def ^:private shortcuts
  "A keyboard icon in the axis row whose hint lists the pointer and
  keyboard shortcuts. The hint only describes what JavaScript does, so it
  hides with the rest without it."
  (let [kbds (fn [& ks] (interpose " " (map (fn [k] [:kbd k]) ks)))]
    (hint
     "hint-shortcuts"
     [:span.shortcuts {:role "img" :aria-label "Shortcuts"}
      [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
       [:path {:d "M1.5 4.5h13v7h-13ZM4 7h.01M6.67 7h.01M9.33 7h.01M12 7h.01M5 9.5h6"}]]]
     [:div.keys
      [:dl
       [:dt "Drag a trace"] [:dd "move in time"]
       [:dt (kbds "⌘/Ctrl") "-drag"] [:dd "zoom to the range"]
       [:dt "Click a bar"] [:dd "its domains"]
       [:dt (kbds "-")] [:dd "zoom out"]
       [:dt (kbds "Esc")] [:dd "close the open domains"]
       [:dt (kbds "←" "→")] [:dd "previous / next day, week or month"]
       [:dt (kbds "↓" "↑")] [:dd "select the first / last trace"]]
      [:p.tip-section "On a focused trace"]
      [:dl
       [:dt (kbds "←" "→")] [:dd "move the cursor"]
       [:dt (kbds "↑" "↓")] [:dd "the trace above / below"]
       [:dt (kbds "Home" "End")] [:dd "first / last bar"]
       [:dt (kbds "Shift") "+" (kbds "←" "→")] [:dd "select a range"]
       [:dt (kbds "Enter")] [:dd "zoom to the range, or open the bar's domains"]
       [:dt (kbds "Shift") "+" (kbds "↓")] [:dd "open its domains, for the bar or range if any"]
       [:dt (kbds "Shift") "+" (kbds "↑")] [:dd "close its domains"]
       [:dt (kbds "Esc")] [:dd "drop the cursor"]]]
     {:block? true})))

(defn- caret
  "The disclosure caret, pointing down; `up?` points it up. A `<details>`
  summary uses it down and CSS turns it when open."
  [up?]
  [:svg.icon.caret {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
   [:path {:d (if up? "m4 10 4-4 4 4" "m4 6 4 4 4-4")}]])

(defn- legend []
  [:span.legend {:role "group" :aria-label "Bar colors"}
   [:span.key [:i.swatch.blocked] "blocked"]
   [:span.key [:i.swatch.allowed] "allowed"]
   (hint "hint-key-other" [:span.key [:i.swatch.other] "other" [:span.wide " (errors, no answer)"]]
         "Errors, and lookups Pi-hole had no answer for")
   (hint "hint-key-nodata" [:span.key [:i.swatch.nodata] "not fetched"]
         "Not fetched from Pi-hole yet, or before whiterose's history starts: never drawn as zero")])

(defn- blocked-share
  "\"12 blocked (3.4%)\", or nil when nothing was blocked."
  [blocked total]
  (when (pos? blocked)
    (format "%s blocked (%.1f%%)" (fmt-num blocked) (* 100.0 (/ blocked total)))))

(def ^:private range-names {:day "Day" :week "Week" :month "Month"})

(def ^:private range-titles
  {:day   "A day, minute by minute"
   :week  "A week, Monday to Sunday, hour by hour"
   :month "A month, day by day"})

(defn- range-switch
  "Day, Week, Month: the same view over another range, the current one
  pressed (a link back to its whole range)."
  [{:keys [range]} links]
  [:div.seg.ranges {:role "group" :aria-label "Range"}
   (for [r vr/ranges]
     (hint (hint-id "range" r)
           [:a {:class        "btn"
                :href         (str "/" (get-in links [:ranges r]))
                :data-nav     ""
                :aria-current (when (= r range) "true")}
            (range-names r)]
           (range-titles r)))])

(defn- toolbar
  [{:keys [range mode day today zoomed?] :as v} devices {:keys [zone coverage]}]
  (let [links (vr/links v)
        unit  (str/lower-case (range-names range))
        prev  (vr/previous-period range day)
        live? (= :last24 mode)]
    [:nav.toolbar {:aria-label "Time range"}
     [:div.when
      (range-switch v links)
      (nav-link (when-not (vr/before-history? range prev zone (:fetched-from coverage)) (:prev-day links))
                arrow-left {:aria-label (str "Previous " unit)})
      [:form.day {:method "get" :action "/"}
       [:input {:type "date" :name "day" :value (str day) :max (str today)
                :aria-label (case range :day "Day" :week "A day of the week to show" :month "A day of the month to show")}]
       (hidden-inputs (vr/day-form-params v))
       [:noscript [:button.btn {:type "submit"} "Go"]]]
      (nav-link (:next-day links) arrow-right {:aria-label (str "Next " unit)})
      (let [last-24h [:a {:class    (str "btn" (when live? (if zoomed? " within" " on")))
                          :href     (str "/" (:last-24h links))
                          :data-nav ""
                          :aria-current (when (and live? (not zoomed?)) "true")}
                      "Last 24 h"]]
        (if (and live? zoomed?)
          (hint "hint-last-24h" last-24h "Zoomed inside the last 24 h: back to all of it")
          last-24h))
      [:span.range (vr/range-label zone (:from v) (:to v))]
      (when zoomed?
        (list (hint "hint-zoom-out" (nav-link (:zoom-out links) "Zoom out" {:data-key "-"})
                    (list "Twice the time span, or press " [:kbd "-"]))
              (hint "hint-reset-zoom" (nav-link (:reset links) "Reset zoom" nil)
                    (if live? "Back to the whole last 24 h" (str "Back to the whole " unit)))))]
     (when (seq devices) (legend))]))

(defn- nbsp
  "`s` with no-break spaces, so a date and time never break apart."
  [s]
  (str/replace s " " " "))

(def ^:private source-names {:pihole "Pi-hole" :deco "Deco"})

(def ^:private source-icons
  "A source's mark in the freshness line: a shield for Pi-hole, the filter;
  a squat cylinder for the Deco, the shape of its units."
  {:pihole "M8 1.75 13.25 3.5v4c0 3.4-2.3 5.6-5.25 6.75C5.05 13.1 2.75 10.9 2.75 7.5v-4Z"
   :deco   "M2.75 5.5a5.25 2 0 0 1 10.5 0a5.25 2 0 0 1-10.5 0ZM2.75 5.5v5a5.25 2 0 0 0 10.5 0v-5"})

(defn- source-text
  "What one source's light says, in words: its hint."
  [zone src {:keys [state at since error]}]
  (case state
    :ok             (str src ": reached in the last run, " (fmt-time zone at))
    :failing        (str src ": unreachable "
                         (if since (str "since " (fmt-time zone since)) "so far")
                         " (" (source-status/error-label error) "), last tried " (fmt-time zone at))
    :not-configured (str src ": not configured, devices are named from Pi-hole only")))

(def ^:private source-states
  "A light's class and the state in its accessible name."
  {:ok             ["ok" "reached"]
   :failing        ["failing" "unreachable"]
   :not-configured ["off" "not configured"]})

(defn- source-light
  "One source's status light (`whiterose.source-status/light`): its icon and
  a dot (filled when reached, a ring when not, dashed when off), named by
  the source and its state, the words in its hint. Nil before the first run
  tried it."
  [zone source {:keys [state] :as light}]
  (when-let [[cls word] (source-states state)]
    (let [src (source-names source)]
      (hint (hint-id "source" source)
            [:span {:class (str "source " cls) :role "img" :aria-label (str src " " word)}
             [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
              [:path {:d (source-icons source)}]]
             [:i.light]]
            (source-text zone src light)))))

(defn status-line
  "The header's freshness line (`#status`), patched with every view: whether
  the last run reached Pi-hole and the Deco, how far the fetch goes, and
  whether runs have stopped."
  [{:keys [coverage ingest sources]} zone]
  (let [{:keys [fetched-from fetched-until]} coverage
        {:keys [running? last-error]} ingest
        {:keys [lights stale-since]} sources]
    [:p#status.status {:role "status"}
     (interpose " · "
                (cond-> (if-let [ls (seq (keep (fn [[src light]] (source-light zone src light)) lights))]
                          [(into [:span.sources] ls)]
                          [])
                  stale-since   (conj [:span.stale (str "no ingest since " (nbsp (fmt-time zone stale-since)))])
                  fetched-until (conj (list [:span.wide "fetched "] "up to " (nbsp (fmt-time zone fetched-until))))
                  fetched-from  (conj (list [:span.wide "history "] "since " (nbsp (fmt-time zone fetched-from))))
                  (nil? fetched-until) (conj "nothing fetched yet")
                  running?      (conj "fetching…")
                  last-error    (conj (str "last fetch failed: " last-error))))]))

(defn- limits
  "What whiterose cannot see, from PRODUCT.md's limits, behind a disclosure."
  []
  [:details.limits
   [:summary (caret false) "What whiterose can't see"]
   [:ul
    [:li "Devices with hard-coded DNS servers bypass Pi-hole: their lookups never reach it, so they have no trace. Those seen online are listed under Silent devices."]
    [:li "Phones and computers that use a private, rotating MAC address reappear as a new device each time the address changes, until their addresses are merged into one device (whiterose merge)."]
    [:li "Deco group names and Device Isolation come from whiterose's settings, not from the Deco: its local API does not report them."]
    [:li "\"Looked up\" means a device asked for another home device's name: intent, not traffic."]
    [:li "When no IP history covers a moment, the device behind an address is a best guess, marked \"(probably)\"."]
    [:li "Periods not fetched from Pi-hole are hatched on the traces, never drawn as zero."]
    [:li "Red marks are picks, not verdicts: the first lookup of another home device, a minute far busier than the device's usual one, a short burst far above the page's usual peak, and hours a device was busy when it is usually quiet (learned from its previous four weeks; until it has a week of history, it is still learning). Its usually quiet hours are shaded behind its bars, except under a month's day bars."]
    [:li "A dashed red underline marks minutes a device kept asking for the same names, waiting longer each time: what a device does when Pi-hole's answers do not reach it. Pi-hole cannot tell whether they did, so it is a guess."]
    [:li "\"New\" means first seen since whiterose's records began: what appears in their first 24 hours is not marked, as it was most likely there before."]]])

(defn- first-time
  "When a first sighting was: the minute, or only the day once the raw log
  no longer has it."
  [zone {:keys [at exact?]}]
  (if exact?
    (fmt-time zone at)
    (.format short-day (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long at)) zone))))

(defn- new-mark
  "The mark on a domain first looked up in the window, its hint `id`."
  [zone sighting id]
  (hint id [:span.new "NEW"] (str "First looked up by this device " (first-time zone sighting))
        {:class "new-hint"}))

(defn- domain-name
  "A domain in a list: a link to the devices that look it up (the pivot),
  which also opens its card (`js/domain-tip.js`). A name that is not a DNS
  name cannot be pivoted to, so it is only focusable, for its card."
  [v domain]
  (if (domain-info/domain? domain)
    [:a.domain {:href (str "/" (vr/pivot-query v {:domain domain})) :data-nav ""} domain]
    [:span.domain {:tabindex "0"} domain]))

(defn- domain-items
  "The `<li>`s of a verdict's domains; `firsts` ({domain sighting}) are
  marked new, their hints' ids starting with `id`."
  [v domains firsts zone id]
  (map-indexed (fn [i {:keys [domain] n :count}]
                 [:li (domain-name v domain)
                  (when-let [f (get firsts domain)] (new-mark zone f (hint-id id i)))
                  [:span.n (fmt-num n)]])
               domains))

(defn- domain-list
  "One verdict's column of a breakdown. Reverse lookups (address to name)
  fold into one expandable line."
  [v verdict title {:keys [domains requests] n-domains :count} firsts zone]
  (let [listed             (count domains)
        {rev true named false} (group-by #(lan-lookups/reverse-lookup? (:domain %)) domains)]
    [:div.domains
     [:h3 [:i {:class (str "swatch " verdict)}] title
      [:span.count (str " · " (plural n-domains "domain") " · " (plural requests "lookup"))]]
     (if (seq domains)
       [:ol (domain-items v named firsts zone (str "new-" verdict))
        (when (seq rev)
          [:li.reverse
           [:details
            [:summary [:span (caret false) (str "Reverse lookups (address → name) · " (fmt-num (count rev)))]
             [:span.n (fmt-num (reduce + (map :count rev)))]]
            [:ol (domain-items v rev firsts zone (str "new-" verdict "-reverse"))]]])]
       [:p.none "None."])
     (when (> n-domains listed)
       [:p.more (str "and " (plural (- n-domains listed) "more domain") ", "
                     (plural (- requests (reduce + (map :count domains))) "lookup"))])]))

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
  looked up) or :from (devices that looked it up). With `all-approximate?`,
  the rows leave out their own \"(probably)\": a note above says it once."
  [title edges side zone all-approximate?]
  [:div.domains
   [:h3 title [:span.count (str " · " (plural (count edges) "device"))]]
   (if (seq edges)
     [:ol (map-indexed
           (fn [i {:keys [ip count first last] :as e}]
             (let [who (get e (if (= side :to) :to-name :from-name))]
               [:li [:span.who (or who "Unknown device")
                     (when (and who (:approximate? e) (not all-approximate?))
                       (list " "
                             (hint (hint-id "probably" side i) [:span.ip "(probably)"]
                                   "No IP history covers that moment: the device that used this address closest in time")))
                     [:span.ip {:data-copy ip} (str " " ip)]]
                [:span.n (str (when-text zone first last) " · " (fmt-num count) "×")
                 [:span.vh (str " " (if (= 1 count) "lookup" "lookups"))]]]))
           edges)]
     [:p.none "None."])])

(defn- lan-section
  [looked-up looked-up-by zone]
  (let [edges   (concat looked-up looked-up-by)
        named   (filter #(or (:to-name %) (:from-name %)) edges)
        approx? (and (seq named) (every? :approximate? named))]
    (if (empty? edges)
      [:p.lan-none "No home devices looked up by or looking up this device in this window."]
      [:div.lan-lookups
       (when approx?
         [:p.note "(approximate) No IP history covers these moments: each name is the device that used the address closest in time."])
       [:div.lists
        (lan-list "Home devices it looked up" looked-up :to zone approx?)
        (lan-list "Looked up by" looked-up-by :from zone approx?)]
       [:p.note "Lookups of home addresses (who is 192.168.x.y?) other than its own: a device reaching
                for another one, or mapping the network. Intent, not traffic."]])))

(def ^:private firsts-limit
  "First sightings listed per kind in a breakdown."
  100)

(def ^:private verdict-words
  {:blocked        "blocked"
   :allowed        "allowed"
   :other          "other (error, no answer)"
   :partly-blocked "partly blocked"})

(defn- verdict-mark
  "A first sighting's verdict as a swatch, named for screen readers, its hint
  `id` saying whether it is its first lookup's, or its first day's once the
  raw log no longer has it."
  [{:keys [verdict exact?]} id]
  (let [words (verdict-words verdict)]
    (hint id [:i {:class (str "swatch " (name verdict)) :role "img" :aria-label words}]
          (str (if exact? "First lookup " "First day ") words))))

(defn- first-list
  "One kind of first sighting in a breakdown: [:li]s of `items` by `label`,
  each after its verdict, whose hint ids start with `id`."
  [title items label zone id]
  [:div.domains
   [:h3 title [:span.count (str " · " (fmt-num (count items)))]]
   [:ol (map-indexed (fn [i item]
                       [:li [:span.first (verdict-mark item (hint-id id i)) (label item)]
                        [:span.n (first-time zone item)]])
                     (take firsts-limit items))]
   (when (> (count items) firsts-limit)
     [:p.more (str "and " (fmt-num (- (count items) firsts-limit)) " more")])])

(defn- firsts-section
  "What the device did for the first time in the window: joined the network,
  looked up domains, reached TrackerDB companies."
  [{:keys [domains companies device records-began?]} v zone]
  (list
   (when records-began?
     [:p.note "whiterose's records begin in this window: what a device did in their first 24 hours
               is not marked new, as it was most likely there before."])
   (when device
     [:p.first-device [:span.new "NEW"] (str " First seen on the network " (fmt-time zone device))])
   (when (or (seq domains) (seq companies))
     [:div.firsts
      [:div.lists
       (first-list "First looked up" domains
                   (fn [{:keys [domain]}] (domain-name v domain)) zone "first-domain")
       (first-list "Companies first reached" companies
                   (fn [{:keys [name domain company]}]
                     [:span.who
                      (hint (hint-id "company" company)
                            [:a {:href (str "/" (vr/pivot-query v {:company company})) :data-nav ""} name]
                            (str "Devices that reached " name))
                      [:span.ip (str " via " domain)]])
                   zone "first-company")]])))

(defn- bar-text
  "A selected bar or range of bars: its days (\"Dec 2\", \"Dec 2–Dec 4\")
  when it is whole days, else its start and end and how long it lasts
  (\"Dec 2 10:00–11:00 (1 h)\")."
  [zone from to]
  (let [{:keys [days spans]} (vr/split-days zone from to)
        day   #(.format short-day (LocalDate/parse %))
        span  (- to from)]
    (if (and (seq days) (empty? spans))
      (if (= 1 (count days)) (day (first days)) (str (day (first days)) "–" (day (peek days))))
      (str (when-text zone from (if (> span 60) to from))
           (when (> span 60)
             (if (and (>= span 3600) (zero? (mod span 3600)))
               (str " (" (quot span 3600) " h)")
               (str " (" (quot span 60) " min)")))))))

(defn- breakdown-panel
  [{:keys [domains firsts log-from from to looked-up looked-up-by daily? lost? untyped? since]} v zone]
  [:div.breakdown
   (when (:sel v)
     [:p.selection
      [:span (str "Bar " (bar-text zone from to) " only")]
      [:a.btn.clear {:href (str "/" (:unsel (vr/links v))) :data-nav ""} "Whole window"]])
   (when lost?
     [:p.note (if daily?
                (str "Lookups before " (fmt-time zone log-from) " are kept as daily counts only: domains are"
                     " listed for this window's whole days, not for the hours around them.")
                (str "Domains are kept for the configured retention; lookups before "
                     (fmt-time zone log-from) " are no longer listed."))])
   (when untyped?
     [:p.note (str "PTR lookups are told apart from " (fmt-time zone since)
                   " on: domains of the days before it are not listed under Names only.")])
   (firsts-section firsts v zone)
   (let [by-domain (into {} (map (juxt :domain identity)) (:domains firsts))]
     [:div.lists
      (domain-list v "blocked" "Blocked" (:blocked domains) by-domain zone)
      (domain-list v "allowed" "Allowed" (:allowed domains) by-domain zone)])
   (lan-section looked-up looked-up-by zone)])

(def ^:private stale-seconds
  "A Deco unit last seen longer ago than this is shown as the last one."
  900)

(defn- pill
  "A tag as a link that adds it to the filter, or removes it when selected,
  with its hint `hint-id`. With `n`, the number of devices that have it."
  [v {:keys [id kind label meaning last-seen from-settings?]} {:keys [now zone n hint-id]}]
  (let [on?    (contains? (:tags v) id)
        stale? (and last-seen now (> (- now last-seen) stale-seconds))
        prefix (device-tags/kind-label kind)]
    (hint hint-id
          [:a {:class    (cond-> (str "pill " (name kind)) on? (str " on") stale? (str " stale"))
               :href     (str "/" (vr/tag-query v id))
               :data-nav ""}
           (when prefix
             [:span.kind
              (if-let [d (kind-icons kind)]
                (list [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"} [:path {:d d}]]
                      [:span.vh prefix])
                prefix)])
           (when-let [icon (flag-icons id)] [:span.kind icon])
           (if from-settings? [:span.configured label] label)
           (when stale? [:span.kind "last"])
           (when n [:span.n (fmt-num n)])]
          (str (if meaning
                 (str (if on? "Stop filtering on devices " "Show only devices ") meaning)
                 (str (if on? "Stop filtering on " "Show only devices with ")
                      (if prefix (str prefix " " label) label)))
               (when (= :flag kind) " in this window")
               (when stale? (str " (last connected " (fmt-time zone last-seen) ")"))
               (when from-settings?
                 (str ". " (if (= :isolated kind) "Isolation" "The group name")
                      " comes from whiterose's settings: the Deco's local API does not report it."))))))

(defn- text-filter
  "The text filter: a GET form for `q` that keeps the rest of the view. The
  input is left alone by navigation patches, so typing is never disturbed."
  [{:keys [q] :as v}]
  [:form.filter {:method "get" :action "/" :role "search" :data-nav ""}
   (hidden-inputs (vr/filter-form-params v))
   [:input#filter {:type "search" :name "q" :value q :maxlength vr/max-query-length
                   :placeholder "Filter by name, MAC or IP" :aria-label "Filter devices by name, MAC or IP"
                   :autocomplete "off" :data-ignore-morph ""}]
   [:noscript [:button.btn {:type "submit"} "Filter"]]
   (when q
     [:a.btn.clear {:href (str "/" (vr/unfiltered-query v)) :data-nav ""} "Clear filter"])])

(defn- hidden-text
  "Since when the query-type filter tells PTR lookups apart, when the range
  starts before; nil otherwise."
  [v {:keys [since]} zone]
  (when (and since (< (first (:base v)) since))
    (str "PTR lookups told apart from " (fmt-time zone since) " on: earlier lookups are left out")))

(defn- qtype-switch
  "All lookups or Names only (PTR lookups hidden): links in a segmented
  group, the current one pressed; with the filter on, since when it can
  tell PTR lookups apart if the range starts before."
  [v hidden zone]
  [:div.qtypes
   [:div.seg {:role "group" :aria-label "Lookups counted"}
    (for [{:keys [id label title]} query-types/presets]
      (hint (hint-id "qtype" (or id "all"))
            [:a {:class        "btn"
                 :href         (str "/" (vr/qtype-query v id))
                 :data-nav     ""
                 :aria-current (when (= id (:qtype v)) "true")}
             label]
            title))]
   (when-let [text (and hidden (hidden-text v hidden zone))]
     [:span.hidden text])])

(defn- sort-switch
  "The cards' order (`whiterose.card-order/presets`): links in a segmented
  group, the current one pressed."
  [v]
  [:div.sorts
   [:span.label "Sort"]
   [:div.seg {:role "group" :aria-label "Sort devices"}
    (for [{:keys [id label title]} card-order/presets]
      (hint (hint-id "sort" (or (some-> id name) "busiest"))
            [:a {:class        "btn"
                 :href         (str "/" (vr/sort-query v id))
                 :data-nav     ""
                 :aria-current (when (= id (:sort v)) "true")}
             label]
            title))]])

(defn- tag-bar
  "The text filter, the query types, then every tag of the view's devices
  to filter on (the window's flags first), a way to clear the tag filter,
  the cards' order and the limits."
  [v {:keys [facets hidden zone]}]
  [:div.tagbar
   (text-filter v)
   (qtype-switch v hidden zone)
   [:nav.tags {:aria-label "Filter by tag"}
    (map-indexed (fn [i f] (pill v f {:n (:count f) :hint-id (hint-id "tag" i)})) facets)
    (when (seq (:tags v))
      [:a.btn.clear {:href (str "/" (vr/untagged-query v)) :data-nav ""} "Clear tags"])]
   (sort-switch v)
   (limits)])

(defn- private-mac-note
  "What the private-address marker of `mac` says: why it may reappear as a
  new device, and how to merge it into the device it was, the command a
  click copies (copy.js)."
  [mac]
  (let [command (str "whiterose merge " mac " <its MAC> [FROM]")]
    (list (str "Private address: may reappear as a new device. This MAC address is locally administered "
               "(a private Wi-Fi address); phones and computers can rotate it. If it is another card's device "
               "under a new address, merge it into that one:")
          [:code.command {:data-copy command} command])))

(defn- sub-line
  "MAC · vendor · IPs in mono (a click copies a MAC or an IP: copy.js), the
  vendor left out when it is already the name, then the private-address
  marker, which hints at a merge; `id` is the card's."
  [{:keys [name mac vendor ips]} id]
  [:p.sub
   [:span.addresses
    (interpose " · "
               (remove nil? [(when mac [:span.mac {:data-copy mac} mac])
                             (when (and (not (str/blank? vendor)) (not (str/includes? name vendor)))
                               [:span.vendor vendor])
                             (when (seq ips)
                               [:span.ips (interpose ", " (for [ip ips] [:span {:data-copy ip} ip]))])]))]
   (when (and mac (mac/randomized? mac))
     (list [:span.sep " · "]
           (hint (hint-id id "private") [:span.private "private"] (private-mac-note mac))))])

(defn- merge-period
  "When a MAC was merged into a device: \"since Dec 2 14:05\", \"Dec 2
  14:05–Dec 3 10:00\", \"until Dec 3 10:00\" or \"always\" (from the start
  of its records)."
  [zone from to]
  (let [since? (pos? from)]
    (cond
      (and since? to) (str (nbsp (fmt-time zone from)) "–" (nbsp (fmt-time zone to)))
      since?          (str "since " (nbsp (fmt-time zone from)))
      to              (str "until " (nbsp (fmt-time zone to)))
      :else           "always")))

(defn- merged-line
  "The other MACs a device's lookups came from (`whiterose.device-merges/periods`),
  each with when: merged by hand, so its history is one card. Nil without."
  [{:keys [merged]} zone id]
  (when (seq merged)
    [:p.merged
     (hint (hint-id id "merged") [:span.also "Also"]
           "Merged into this device by hand (whiterose merge): these addresses' lookups are its own then")
     " "
     (interpose ", " (for [{:keys [mac from to]} merged]
                       [:span [:span.mac {:data-copy mac} mac] " " [:span.when (merge-period zone from to)]]))]))

(def ^:private presence-names
  {:online "Online" :offline "Offline" :unknown "Online status unknown"})

(defn- presence-text
  "What a device's presence dot says (`whiterose.presence/state`), in words:
  its hint."
  [zone {:keys [state last-seen why]} stale-since]
  (let [seen (if last-seen
               (str "last seen online " (fmt-time zone last-seen))
               "never seen online by whiterose")]
    (case state
      :online  (str "Online: seen in the last run, " (fmt-time zone last-seen))
      :offline (str "Offline: not seen by the Deco in the last run, " seen)
      :unknown (str "Online status unknown: "
                    (case why
                      :stale        (str "no ingest since " (fmt-time zone stale-since))
                      :no-snapshot  "the last run could not read Pi-hole's network table"
                      :deco-failing "the Deco was not reached in the last run"
                      :deco-off     "Pi-hole did not see it in the last run and the Deco is not configured")
                    ", " seen))))

(defn- presence-dot
  "A device's presence: a filled dot when online, a ring when offline, a
  dashed ring when unknown, as the source lights draw reached, unreachable
  and not configured, the words in its hint. Nil without a presence."
  [{:keys [presence]} {:keys [zone sources]} id]
  (when-let [state (:state presence)]
    (hint (hint-id id "presence")
          [:span {:class (str "presence " (name state)) :role "img" :aria-label (presence-names state)}]
          (presence-text zone presence (:stale-since sources))
          {:class "presence-hint"})))

(defn- new-device-mark
  "The NEW after a device's name when the device itself first joined the
  network in the window. Nil otherwise."
  [{{:keys [device]} :new} zone id]
  (when device
    (hint (hint-id id "new-device") [:span.new "NEW"]
          (str "First seen on the network " (fmt-time zone device))
          {:class "new-device-hint"})))

(defn- you-mark
  "The YOU after a device's name when it is the device viewing the page
  (`:you`, the address the page was requested from). Nil otherwise."
  [{:keys [you]} id]
  (when you
    (hint (hint-id id "you") [:span.you "YOU"]
          (str "The device viewing this page: it holds " you ", the address this page was requested from")
          {:class "you-hint"})))

(defn- new-domains
  "What the device looked up or reached for the first time in the window,
  in words (\"1 domain looked up, 2 companies reached\"). Nil without."
  [{{:keys [domains companies]} :new}]
  (let [domains (or domains 0) companies (or companies 0)]
    (when (or (pos? domains) (pos? companies))
      (str/join ", " (cond-> []
                       (pos? domains)   (conj (str (plural domains "domain") " looked up"))
                       (pos? companies) (conj (str (plural companies "company" "companies") " reached")))))))

(defn- reach-line
  "In a pivot, when the device first and last looked its target up, over all
  of whiterose's records (`whiterose.domain-devices`). Nil outside a pivot."
  [{:keys [reach]} zone id]
  (when-let [{first-at :first last-at :last :keys [since-records?]} reach]
    [:p.reach
     [:span "First "
      (if since-records?
        (hint (hint-id id "first") [:span.when "since records began"]
              (str "First looked up " (first-time zone first-at)
                   ", in whiterose's first 24 hours: most likely before"))
        [:span.when (nbsp (first-time zone first-at))])]
     [:span "Last " [:span.when (nbsp (first-time zone last-at))]]]))

(defn- unusual-pill
  "The card's mark when the device was busy at hours it is usually quiet in
  the window: a link to its domains in the first of those hours."
  [{:keys [key unusual]} {:keys [from to] :as v} zone dated? id]
  (when-let [{f :from t :to :as span} (first unusual)]
    (hint (hint-id id "unusual")
          [:a.pill.unusual {:href     (str "/" (vr/open-query (assoc v :sel [(max f from) (min t to)]) key))
                            :data-nav ""}
           "Unusual hours"]
          (str "Busy at hours it is usually quiet, in this window ("
               (str/join ", " (map #(unusual-hours/span-time zone % dated?) (take 3 unusual)))
               (when (> (count unusual) 3) ", …")
               "): open its domains for " (unusual-hours/span-time zone span dated?)))))

(defn- retry-pill
  "The card's mark when the device kept asking again in the window (answers
  probably not reaching it): a circling arrow and the retried lookups, a
  link zooming, in context, from its earliest burst to its latest (gaps
  between them included), with its domains open for that span
  (`whiterose.view-range/focus-query`)."
  [{:keys [key retries]} {:keys [from to] :as v} zone dated? id]
  (when (seq retries)
    (let [f    (max from (:from (first retries)))
          t    (min to (:to (peek retries)))
          span {:from f :to t}]
      (hint (hint-id id "retries")
            [:a.pill.retries {:href     (str "/" (vr/focus-query v key [f t]))
                              :data-nav ""}
             [:span.kind retries-icon]
             (str (fmt-num (transduce (map :retried) + 0 retries)) " retries")]
            (str "No answer? Asked for the same names again and again, waiting longer each time, in this window ("
                 (str/join ", " (map #(unusual-hours/span-time zone % dated?) (take 3 retries)))
                 (when (> (count retries) 3) ", …")
                 "): Pi-hole's answers probably did not reach it. Zoom to "
                 (unusual-hours/span-time zone span dated?) " and open its domains")))))

(defn- looked-up-pill
  "The card's mark when the device looked up other home devices in the
  window: a magnifier and how many, a link zooming, in context, from its
  first such lookup to its last (whole minutes), with its domains open for
  that span (`whiterose.view-range/focus-query`)."
  [{:keys [key looked-up]} {:keys [from to] :as v} zone dated? id]
  (when (seq looked-up)
    (let [n    (device-picks/home-devices looked-up)
          f    (max from (* 60 (quot (long (reduce min (map :first looked-up))) 60)))
          t    (min to (+ 60 (* 60 (quot (long (reduce max (map :last looked-up))) 60))))
          span {:from f :to t}]
      (hint (hint-id id "lan")
            [:a.pill.lan {:href     (str "/" (vr/focus-query v key [f t]))
                          :data-nav ""}
             [:span.kind looked-up-icon [:span.vh "Looked up"]]
             (str (fmt-num n) " local")]
            (str "Looked up the names of " (plural n "home device") " in this window. Zoom to "
                 (unusual-hours/span-time zone span dated?) " and open its domains")))))

(defn- learning-mark
  "Says the device's usual hours are still being learned, so none is marked
  unusual yet. Nil once it has a baseline, or outside one (a pivot)."
  [{{:keys [state days]} :hours} id]
  (when (= :learning state)
    (hint (hint-id id "learning") [:span.learning "Learning"]
          (if (< days unusual-hours/min-days)
            (str "Not enough history yet to know when this device is usually quiet ("
                 days " of " unusual-hours/min-days
                 " days). Unusual hours will be marked after that.")
            "Learning when this device is usually quiet: too few lookups in its last four weeks to tell."))))

(defn- unusual-text
  "The unusual spans in words, for the trace's accessible label and its
  text without JavaScript: the first three, then how many more."
  [unusual zone dated?]
  (when (seq unusual)
    (str "; " (str/join "; " (map #(unusual-hours/label zone % dated?) (take 3 unusual)))
         (when (> (count unusual) 3) (str "; and " (plural (- (count unusual) 3) "more unusual span"))))))

(defn- retry-text
  "The retry bursts in words, for the trace's accessible label and its text
  without JavaScript: the first three, then how many more."
  [retries zone dated?]
  (when (seq retries)
    (str "; " (str/join "; " (map #(retry-bursts/label zone % dated?) (take 3 retries)))
         (when (> (count retries) 3) (str "; and " (plural (- (count retries) 3) "more retry burst"))))))

(defn- dom-id [prefix key] (str prefix (str/replace key #"[^0-9A-Za-z]" "-")))

(defn- device-url
  "The device's own web page, `http://` its first IPv4 address (an IPv6 one
  in brackets when it has none); nil without an address."
  [ips]
  (when-let [ip (or (first (remove #(str/includes? % ":") ips)) (first ips))]
    (str "http://" (if (str/includes? ip ":") (str "[" ip "]") ip) "/")))

(defn- device-name
  "A card's name as a `tag` heading, its `title` the whole name when the
  ellipsis cuts it, linking to the device's address in a new tab; a name
  that is not a Deco nickname says so in a hint."
  [{:keys [name named? ips]} id tag]
  (let [url     (device-url ips)
        heading [tag {:title name}
                 (if url
                   [:a.name-link {:href url :target "_blank" :rel "noopener noreferrer"} name]
                   name)]]
    (if named?
      heading
      (hint (hint-id id "name") heading
            "No nickname in the Deco: named after its vendor or its address"
            {:class "name-hint"}))))

(defn- device-row
  [{:keys [key name named? total blocked bars tags looked-up minutes] :as device} v
   {:keys [breakdown zone now peak-median] :as ctx}]
  (let [share   (blocked-share blocked total)
        dated?  (> (- (:to v) (:from v)) vr/max-base-seconds)
        picks   (device-picks/picks device zone peak-median dated?)
        unusual (:unusual device)
        retries (:retries device)
        ;; Usually quiet hours shaded behind the bars, while a bar is less
        ;; than a day: under a month's day bars they would be stripes.
        quiet   (when-not (:edges v) (unusual-hours/quiet-windows (:hours device) zone (:from v) (:to v)))
        ;; The trace's figures: its accessible label, and its text without JavaScript.
        figures (str (plural total "lookup") (when share (str ", " share))
                     ;; A peak pick says the peak itself, with its time.
                     (when-not (some #(= :peak (:kind %)) picks)
                       (str ", peak " (fmt-num (:peak minutes 0)) "/min"))
                     (when (seq picks) (str "; " (str/join "; " (map :label picks))))
                     (when (seq quiet) (str "; " (unusual-hours/quiet-text (:hours device))))
                     (unusual-text unusual zone dated?)
                     (retry-text retries zone dated?)
                     (when-let [d (:daily device)]
                       (when (pos? d) (str "; " (plural d "more lookup") " on days kept as daily counts only")))
                     (when-let [h (:hidden device)]
                       (when (pos? h) (str "; " (plural h "PTR lookup") " hidden"))))
        open?   (= key (:key breakdown))
        id      (dom-id "device-" key)
        panel   (dom-id "domains-" key)
        deco    (remove #(= :flag (:kind %)) tags)
        firsts  (new-domains device)]
    [:section.row {:id id :data-filter (device-series/search-text device)
                   :class (when open? "open")}
     [:div.lead
      [:div.title
       (device-name device id :h2.name)
       (presence-dot device ctx id)
       (you-mark device id)
       (new-device-mark device zone id)
       (hint (hint-id id "domains")
             [:a.btn.toggle {:href          (str "/" (if open? (:close (vr/links v)) (vr/open-query v key)))
                             :data-nav      ""
                             :aria-expanded (str open?)
                             :aria-controls panel}
              "Domains" (when firsts [:span.toggle-new "NEW"]) (caret open?)]
             (str "Blocked and allowed domains in this time window"
                  (when firsts (str ". New to this device: " firsts))))]
      (sub-line device id)
      (merged-line device zone id)
      (reach-line device zone id)
      (when (or (seq deco) (seq looked-up) (seq unusual) (seq retries) (= :learning (:state (:hours device))))
        [:div.pills
         (unusual-pill device v zone dated? id)
         (retry-pill device v zone dated? id)
         (looked-up-pill device v zone dated? id)
         (map-indexed (fn [i t] (pill v t {:now now :zone zone :hint-id (hint-id id "tag" i)})) deco)
         (learning-mark device id)])]
     [:wr-chart (cond-> {:data-device  key
                         :data-blocked (str/join "," (:blocked bars))
                         :data-allowed (str/join "," (:allowed bars))
                         :data-other   (str/join "," (:other bars))
                         :data-peak    (:peak device)
                         :role         "group"
                         :tabindex     "0"
                         :aria-label   (str name ": " figures)}
                  (seq picks)   (assoc :data-picks (device-picks/encode picks))
                  (seq unusual) (assoc :data-unusual (unusual-hours/encode zone unusual dated?))
                  (seq quiet)   (assoc :data-quiet (unusual-hours/encode-quiet quiet))
                  (seq retries) (assoc :data-retries (retry-bursts/encode zone retries dated?)))
      [:span.trace-text figures]]
     (when open?
       [:div.panel {:id panel}
        ;; A second way to close, at the panel itself: a long list leaves its toggle far above.
        [:a.btn.close {:href (str "/" (:close (vr/links v))) :data-nav ""
                       :aria-label (str "Close the domains of " name)}
         [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
          [:path {:d "m4 4 8 8M12 4l-8 8"}]]]
        (breakdown-panel breakdown v zone)])]))

(defn- pivot-verb
  "\"looked up example.com\" or \"reached Google\"."
  [{:keys [target name]}]
  (str (if (:domain target) "looked up " "reached ") name))

(defn- pivot-bar
  "What a pivot shows: the devices that reach its target, how many, the way
  back to every device, and what its traces count."
  [v {:keys [target name known? log-from]} devices {:keys [zone]}]
  [:div.pivot
   [:h2.pivot-what
    (if (:domain target)
      (list "Devices that looked up " [:span.target name])
      (list "Devices that reached " name))
    [:span.count (str " · " (plural (count devices) "device"))]]
   [:a.btn.clear {:href (str "/" (vr/unpivot-query v)) :data-nav ""} "All devices"]
   (if known?
     [:p.note (str "Each trace counts only the lookups of "
                   (if (:domain target) "this domain" (str "the domains TrackerDB lists for " name))
                   ". First and last are since whiterose's records began.")]
     [:p.note (str "“" name "” is not a company in the loaded TrackerDB.")])
   (when (or (nil? log-from) (< (first (:base v)) log-from))
     [:p.note (if log-from
                (str "Lookups before " (fmt-time zone log-from)
                     " are kept as daily counts only: their minutes are hatched.")
                "No lookup is kept to the minute: the traces are hatched.")])])

(defn- empty-message
  "Why the view has no device, and where to go when it is outside the
  history. With silent devices listed below, it speaks of devices with
  lookups only."
  [{:keys [from to q tags] :as v} {:keys [zone coverage silent pivot hidden]}]
  (let [{:keys [fetched-from fetched-until]} coverage
        start-day (when fetched-from (vr/today zone fetched-from))
        none      (if (seq silent) "No device with lookups" "No device")]
    [:div.empty
     (cond
       (and q (seq tags)) [:p (str none (if (seq silent) " and these tags" " with these tags")
                                   " matches “" q "” in this period.")]
       q                  [:p (str none " matches “" q "” in this period.")]
       (seq tags)         [:p (str none " has these tags in this period.")]
       (and hidden (pos? (:lookups hidden)))
       [:p "Only PTR lookups in this period, hidden by Names only. "
        [:a {:href (str "/" (vr/qtype-query v nil)) :data-nav ""} "Show all lookups"]]
       pivot              [:p (str "No device " (pivot-verb pivot) " in this period.")]
       (nil? fetched-from) [:p "No history fetched for this period: whiterose fetches from Pi-hole every 5 minutes, or now with Fetch now."]
       (<= to fetched-from)
       [:p (str "whiterose's history starts on " (fmt-time zone fetched-from) ". ")
        [:a {:href (str "/" (vr/query-string (assoc (vr/day-form-params v) :day start-day))) :data-nav ""}
         (str "Go to " (.format short-day start-day))]]
       (and fetched-until (>= from fetched-until))
       [:p (str "Nothing fetched after " (fmt-time zone fetched-until) " yet.")]
       :else [:p "No lookups in this period."])]))

(defn- silent-row
  "A silent device: its name, addresses and tags, when it was last seen online
  and when it last looked anything up."
  [{:keys [key tags last-seen last-lookup] :as device} v {:keys [zone now] :as ctx}]
  (let [id (dom-id "silent-" key)]
    [:li {:id id :data-filter (device-series/search-text device)}
     [:div.lead
      [:div.title
       (device-name device id :h3.name)
       (presence-dot device ctx id)
       (you-mark device id)
       (new-device-mark device zone id)]
      (sub-line device id)
      (merged-line device zone id)
      (when (seq tags)
        [:div.pills
         (map-indexed (fn [i t] (pill v t {:now now :zone zone :hint-id (hint-id id "tag" i)})) tags)])]
     [:p.seen
      [:span "Last seen online " [:span.when (nbsp (fmt-time zone last-seen))]]
      [:span "Last lookup "
       (if last-lookup
         [:span.when (nbsp (fmt-time zone last-lookup))]
         (hint (hint-id id "never") [:span.when "never"] "No lookup from it in whiterose's history"))]]]))

(defn- silent-section
  "The devices seen online in the window that sent Pi-hole no lookup in it."
  [devices v ctx]
  (when (seq devices)
    [:section#silent.silent {:aria-labelledby "silent-title"}
     [:h2#silent-title "Silent devices" [:span.count (str " · " (fmt-num (count devices)))]]
     [:p.note "Seen online in this period, but no DNS lookup from them reached Pi-hole. They may use
               hard-coded DNS servers or send DNS somewhere other than Pi-hole, so whiterose cannot see
               what they reach; or they looked nothing up."]
     [:ul (map #(silent-row % v ctx) devices)]]))

(defn view-region
  "The `#view` region for view `v` and its `devices` (from
  `whiterose.device-series/series`, with tags and home-network lookups),
  then the `:silent` devices of `ctx` (`whiterose.silent-devices`)."
  [{:keys [from to bucket latest base] :as v} devices {:keys [zone] :as ctx}]
  (let [{:keys [fetched-from fetched-until]} (:coverage ctx)
        pivot (:pivot ctx)
        ;; A pivot's traces come from the raw log only: older minutes are not fetched.
        ;; Under Names only, minutes before PTR lookups are told apart are not counted.
        since        (:since (:hidden ctx))
        covered-from (cond
                       pivot (when (and fetched-from (:log-from pivot)) (max fetched-from (:log-from pivot)))
                       since (some-> fetched-from (max since))
                       :else fetched-from)
        ticks (json/write-value-as-string (vr/ticks zone from to))
        axis  {:data-from from :data-to to :data-bucket bucket :data-zone (str zone) :data-ticks ticks}]
    [:div#view (merge axis
                      {:data-base-from (first base)
                       :data-base-to   (second base)
                       :data-latest    latest
                       :data-pan-base  (vr/pan-prefix v)
                       :data-self    (:self (vr/links v))
                       :data-zoom-base (vr/zoom-prefix v)
                       :data-pick-base (vr/pick-prefix v)
                       :data-pivot-base (vr/pivot-prefix v)
                       :data-pan-step  (vr/pan-step v)
                       :data-edges     (some->> (:edges v) (str/join ","))
                       :data-sel-from  (first (:sel v))
                       :data-sel-to    (second (:sel v))
                       :data-covered-from  (some-> covered-from long)
                       :data-covered-until (some-> fetched-until long)})
     (toolbar v devices ctx)
     (tag-bar v ctx)
     (when pivot (pivot-bar v pivot devices ctx))
     (if (seq devices)
       [:div#devices.record
        [:div.axis-row
         [:div.axis-lead shortcuts]
         [:wr-axis (assoc axis :aria-hidden "true")]]
        (map #(device-row % v ctx) devices)]
       (empty-message v ctx))
     (silent-section (:silent ctx) v ctx)]))

(def ^:private sign-out
  "A muted Sign out at the footer's far end, when the UI has a password: a
  POST form, so it works without JavaScript."
  [:form.sign-out {:method "post" :action "/logout"}
   [:button {:type "submit"} "Sign out"]])

(defn- colophon
  "The page's footer: the GitHub mark and a muted line linking to the
  project's repository, out of the way below the view, and Sign out."
  [sign-out?]
  [:footer.colophon
   [:a.repo {:href "https://github.com/ClemRz/whiterose"}
   [:svg.icon.mark {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}
    [:path {:d "M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0 0 16 8c0-4.42-3.58-8-8-8Z"}]]
    [:span "whiterose on GitHub"]]
   (when sign-out? sign-out)])

(def ^:private logo
  "The hour rose before the wordmark: twelve two-hour petals sized like a
  day's lookups, midnight at the top, the same drawing as `favicon.svg`."
  [:svg.logo {:viewBox "0 0 32 32" :aria-hidden "true" :focusable "false"}
   [:path.allowed {:d "M16 16L16.24 9A7 7 0 0 1 19.29 9.82ZM16 16L18.91 11.34A5.5 5.5 0 0 1 20.66 13.09ZM16 16L20.41 13.65A5 5 0 0 1 21 15.83ZM16 16L22 16.21A6 6 0 0 1 21.3 18.82ZM16 16L23.63 20.77A9 9 0 0 1 20.77 23.63ZM16 16L15.55 28.99A13 13 0 0 1 9.9 27.48ZM16 16L10.17 25.33A11 11 0 0 1 6.67 21.83ZM16 16L4.96 21.87A12.5 12.5 0 0 1 3.51 16.44ZM16 16L4.98 9.11A13 13 0 0 1 9.11 4.98ZM16 16L12.01 8.49A8.5 8.5 0 0 1 15.7 7.51Z"}]
   [:path.blocked {:d "M16 16L21.63 26.6A12 12 0 0 1 16.42 27.99ZM16 16L6.01 15.65A10 10 0 0 1 7.17 11.31Z"}]
   [:circle {:cx "16" :cy "16" :r "1.6"}]
   [:rect.pen {:x "15.25" :y "0.5" :width "1.5" :height "4"}]])

(def ^:private theme-choices
  "The paper the page is drawn on: Auto follows the computer's light or dark
  setting (the default, and all the page does without JavaScript); Light and
  Dark hold one. `main.js` remembers the choice and `theme.js` applies it
  before the first paint. Each is an icon: a half-inked disc, a sun, a moon."
  [["auto"  "Auto"  "Follow this computer's light or dark setting"
    [[:path {:d "M8 14.5a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13Z"}]
     [:path.fill {:d "M8 1.5a6.5 6.5 0 0 1 0 13Z"}]]]
   ["light" "Light" "Light paper, whatever this computer's setting"
    [[:path {:d "M8 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6ZM8 1v1.5M8 13.5V15M1 8h1.5M13.5 8H15M3.05 3.05l1.06 1.06M11.89 11.89l1.06 1.06M3.05 12.95l1.06-1.06M11.89 4.11l1.06-1.06"}]]]
   ["dark"  "Dark"  "Dark paper, whatever this computer's setting"
    [[:path {:d "M13.5 9.5A6 6 0 1 1 6.5 2.5a4.75 4.75 0 0 0 7 7Z"}]]]])

(def ^:private theme-toggle
  [:div.seg.theme {:role "group" :aria-label "Theme"}
   (for [[id label tip paths] theme-choices]
     (hint (str "hint-theme-" id)
           [:button.btn {:type "button" :data-theme-choice id :aria-label label
                         :aria-pressed (str (= id "auto"))}
            (into [:svg.icon {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}] paths)]
           tip))])

(defn- module [src nonce]
  [:script {:type "module" :src src :nonce nonce}])

(defn- head
  "The `<head>` both documents share; the page adds its modules."
  [nonce]
  [:head
   [:meta {:charset "utf-8"}]
   [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
   [:meta {:name "color-scheme" :content "light dark"}]
   [:title "whiterose · DNS by device"]
   [:link {:rel "icon" :href "/favicon.svg" :type "image/svg+xml"}]
   [:link {:rel "preload" :href "/fonts/archivo-latin.woff2" :as "font" :type "font/woff2" :crossorigin ""}]
   ;; A classic script, so it runs before the first paint (modules wait).
   [:script {:src "/js/theme.js" :nonce nonce}]
   [:link {:rel "stylesheet" :href "/app.css"}]])

(defn login-page
  "The sign-in document: the password alone (the hidden user name only helps
  password managers file it), then back to `next`. `error?` after a wrong
  password."
  [{:keys [nonce next error?]}]
  (str "<!DOCTYPE html>\n"
       (h/html
        [:html {:lang "en"}
         (head nonce)
         [:body
          [:main.login
           [:div.brand logo [:h1 "whiterose"]]
           [:form {:method "post" :action "/login"}
            [:input {:type "text" :name "username" :value "whiterose" :autocomplete "username" :hidden true}]
            [:input {:type "hidden" :name "next" :value next}]
            [:label {:for "password"} "Password"]
            [:input#password {:type "password" :name "password" :autocomplete "current-password"
                              :required true :autofocus true
                              :aria-describedby (when error? "login-error")
                              :aria-invalid (when error? "true")}]
            (when error?
              [:p#login-error.login-error {:role "alert"} "Wrong password. Try again."])
            [:button.btn {:type "submit"} "Sign in"]]]]])))

(defn signed-out-view
  "What replaces `#view` when the session ends while the page is open."
  [login-href]
  [:div#view
   [:p.signed-out "Signed out. " [:a {:href login-href} "Sign in again"] " to see the view."]])

(defn page
  "The full HTML document around the `#view` region, with the header's
  freshness line `status`."
  [view-hiccup {:keys [nonce status sign-out?]}]
  (str "<!DOCTYPE html>\n"
       (h/html
        [:html {:lang "en"}
         (into (head nonce)
               [(module "/datastar.js" nonce)
                (module "/js/main.js" nonce)])
         [:body {"data-on:wr-navigate" navigate-bridge}
          [:main
           [:header.top
            [:div.brand
             logo
             [:h1 "whiterose"]]
            status
            [:div.controls.needs-js
             [:div.seg {:role "group" :aria-label "Y scale"}
              [:button {:type "button" :data-scale "own" :aria-pressed "true"} [:span.wide "Scale per device"] [:span.narrow "Own scale"]]
              [:button {:type "button" :data-scale "shared" :aria-pressed "false"} "Shared scale"]]
             (hint "hint-fetch-now" [:button#fetch-now.btn {:type "button"} "Fetch now"]
                   "Fetch new lookups from Pi-hole now, without waiting for the next run")
             theme-toggle]
            ;; The live view's countdown to its next refresh (navigate.js shows it).
            [:div#refresh.refresh.needs-js {:aria-hidden "true" :hidden true}]]
           view-hiccup
           (colophon sign-out?)]
          [:div#tip {:role "tooltip"}]]])))

(defn fragment
  "HTML of `hiccup`, for an SSE patch."
  [hiccup]
  (str (h/html hiccup)))
