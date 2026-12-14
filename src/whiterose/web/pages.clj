(ns whiterose.web.pages
  "Hiccup for the page and the `#view` region that navigation patches.

  The page reads as a drum record: one shared time axis, then one row per
  device, its name, addresses and tags in a fixed left column and its trace across
  the rest, with red-pen picks (`whiterose.signal.picks`) on the moments
  worth a look and a red-pen underline under the hours a device is usually
  quiet in and was busy (`whiterose.signal.unusual-hours`).

  The page works without JavaScript (every control is a link or a GET form);
  with it, `js/navigate.js` turns those into Datastar requests that patch
  `#view` (and the header's `#status`) in place and keep the browser history
  in step.

  Each section has its own namespace under `whiterose.web.pages`, built
  from the blocks in `whiterose.web.ui`; this one puts the view together
  and is what the handlers call."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [jsonista.core :as json]
            [whiterose.time :as time]
            [whiterose.time.period :as period]
            [whiterose.view.axis :as axis]
            [whiterose.view.card-groups :as card-groups]
            [whiterose.view.range :as vr]
            [whiterose.web.pages.breakdown :as breakdown]
            [whiterose.web.pages.card :as card]
            [whiterose.web.pages.layout :as layout]
            [whiterose.web.pages.pivot :as pivot]
            [whiterose.web.pages.silent :as silent]
            [whiterose.web.pages.status :as status]
            [whiterose.web.pages.tag-bar :as tag-bar]
            [whiterose.web.pages.toolbar :as toolbar]
            [whiterose.web.ui :as ui])
  (:import (java.time.format DateTimeFormatter)))

(def navigate-bridge
  "The `<body>` Datastar expression (`whiterose.web.pages.layout/navigate-bridge`)."
  layout/navigate-bridge)

(def ^{:arglists '([{:keys [coverage ingest sources]} zone])} status-line
  "The header's freshness line (`whiterose.web.pages.status/status-line`)."
  status/status-line)

(def ^{:arglists '([{:keys [domains firsts company-names]} v zone])} domain-lists
  "The open device's four lists, every row of them
  (`whiterose.web.pages.breakdown/domain-lists`)."
  breakdown/domain-lists)

(def ^{:arglists '([view-hiccup {:keys [nonce status sign-out?]}])} page
  "The full HTML document around the `#view` region
  (`whiterose.web.pages.layout/page`)."
  layout/page)

(def ^{:arglists '([{:keys [nonce next error?]}])} login-page
  "The sign-in document (`whiterose.web.pages.layout/login-page`)."
  layout/login-page)

(def ^{:arglists '([login-href])} signed-out-view
  "What replaces `#view` when the session ends while the page is open
  (`whiterose.web.pages.layout/signed-out-view`)."
  layout/signed-out-view)

(def ^:private shortcuts
  "A keyboard icon in the axis row whose hint lists the pointer and
  keyboard shortcuts. The hint only describes what JavaScript does, so it
  hides with the rest without it."
  (let [kbds (fn [& ks] (interpose " " (map (fn [k] [:kbd k]) ks)))]
    (ui/hint
     "hint-shortcuts"
     [:span.shortcuts {:role "img" :aria-label "Shortcuts"}
      (ui/icon "M1.5 4.5h13v7h-13ZM4 7h.01M6.67 7h.01M9.33 7h.01M12 7h.01M5 9.5h6")]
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

(defn- empty-message
  "Why the view has no device, and where to go when it is outside the
  history. With silent devices listed below, it speaks of devices with
  lookups only."
  [{:keys [from to q tags] :as v} {:keys [zone coverage silent pivot hidden]}]
  (let [{:keys [fetched-from fetched-until]} coverage
        start-day (when fetched-from (period/today zone fetched-from))
        none      (if (seq silent) "No device with lookups" "No device")]
    [:div.empty
     (cond
       (and q (seq tags)) [:p (str none (if (seq silent) " and these tags" " with these tags")
                                   " matches “" q "” in this period.")]
       q                  [:p (str none " matches “" q "” in this period.")]
       (seq tags)         [:p (str none " has these tags in this period.")]
       (and hidden (pos? (:lookups hidden)))
       [:p "Only PTR lookups in this period, hidden by Names only. "
        (ui/nav-a :a (vr/query v dissoc :qtype) "Show all lookups")]
       pivot              [:p (str "No device " (pivot/pivot-verb pivot) " in this period.")]
       (nil? fetched-from) [:p "No history fetched for this period: whiterose fetches from Pi-hole every 5 minutes, or now with Fetch now."]
       (<= to fetched-from)
       [:p (str "whiterose's history starts on " (time/fmt-time zone fetched-from) ". ")
        (ui/nav-a :a (vr/query-string (assoc (vr/day-form-params v) :day start-day))
                  (str "Go to " (.format ^DateTimeFormatter time/short-day start-day)))]
       (and fetched-until (>= from fetched-until))
       [:p (str "Nothing fetched after " (time/fmt-time zone fetched-until) " yet.")]
       :else [:p "No lookups in this period."])]))

(defn- cards
  "The device cards of view `v`, one after the other, or in groups
  (`whiterose.view.card-groups`) when the view has a `:group`: each a
  disclosure, open, headed by its name and how many devices it holds.
  `data-group` names it for `js/main.js`, which keeps the groups closed
  in the tab closed across navigation patches."
  [v devices ctx]
  (if-let [groups (card-groups/arrange (:group v) devices)]
    (for [{:keys [id label] ds :devices} groups]
      [:details.group {:open true :data-group (str (card-groups/param (:group v)) "/" id)}
       [:summary
        (ui/caret false)
        [:span.label label]
        [:span.count (str " · " (ui/plural (count ds) "device"))]]
       (map #(card/device-row % v ctx) ds)])
    (map #(card/device-row % v ctx) devices)))

(defn view-region
  "The `#view` region for view `v` and its `devices` (from
  `whiterose.device.series/series`, with tags and home-network lookups),
  then the `:silent` devices of `ctx` (`whiterose.signal.silent-devices`)."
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
        ticks (json/write-value-as-string (axis/ticks zone from to))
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
     (toolbar/toolbar v devices ctx)
     (tag-bar/tag-bar v ctx)
     (when pivot (pivot/pivot-bar v pivot devices ctx))
     (if (seq devices)
       [:div#devices.record
        [:div.axis-row
         [:div.axis-lead shortcuts]
         [:wr-axis (assoc axis :aria-hidden "true")]]
        (cards v devices ctx)]
       (empty-message v ctx))
     (silent/silent-section (:silent ctx) v ctx)]))

(defn fragment
  "HTML of `hiccup`, for an SSE patch."
  [hiccup]
  (str (h/html hiccup)))
