(ns whiterose.web.pages.card
  "A device's card, one row of the record: its name and marks, addresses,
  pills and trace, and its domains panel when open. The name, marks and
  address lines are shared with the silent devices
  (`whiterose.web.pages.silent`).

  What each card feature draws is here too, as fns of the device and the
  card's `env` (the page's context with :v, :id and :dated?), which the
  feature list (`whiterose.web.card-features`) names and the card draws in
  its order (`parts`)."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.device.mac :as mac]
            [whiterose.device.series :as device-series]
            [whiterose.signal.picks :as device-picks]
            [whiterose.signal.retry-bursts :as retry-bursts]
            [whiterose.signal.unusual-hours :as unusual-hours]
            [whiterose.time :as time]
            [whiterose.view.range :as vr]
            [whiterose.web.pages.breakdown :as breakdown]
            [whiterose.web.ui :as ui :refer [fmt-num hint plural]]))

(defn- blocked-share
  "\"12 blocked (3.4%)\", or nil when nothing was blocked."
  [blocked total]
  (when (pos? blocked)
    (format "%s blocked (%.1f%%)" (fmt-num blocked) (* 100.0 (/ blocked total)))))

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

(defn sub-line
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
           (hint (ui/hint-id id "private") [:span.private "private"] (private-mac-note mac))))])

(defn- merge-period
  "When a MAC was merged into a device: \"since Dec 2 14:05\", \"Dec 2
  14:05–Dec 3 10:00\", \"until Dec 3 10:00\" or \"always\" (from the start
  of its records)."
  [zone from to]
  (let [since? (pos? from)]
    (cond
      (and since? to) (str (ui/nbsp (time/fmt-time zone from)) "–" (ui/nbsp (time/fmt-time zone to)))
      since?          (str "since " (ui/nbsp (time/fmt-time zone from)))
      to              (str "until " (ui/nbsp (time/fmt-time zone to)))
      :else           "always")))

(defn merged-line
  "The other MACs a device's lookups came from (`whiterose.device.merges/periods`),
  each with when: merged by hand, so its history is one card. Nil without."
  [{:keys [merged]} zone id]
  (when (seq merged)
    [:p.merged
     (hint (ui/hint-id id "merged") [:span.also "Also"]
           "Merged into this device by hand (whiterose merge): these addresses' lookups are its own then")
     " "
     (interpose ", " (for [{:keys [mac from to]} merged]
                       [:span [:span.mac {:data-copy mac} mac] " " [:span.when (merge-period zone from to)]]))]))

(def ^:private presence-names
  {:online "Online" :offline "Offline" :unknown "Online status unknown"})

(defn- presence-text
  "What a device's presence dot says (`whiterose.device.presence/state`), in words:
  its hint."
  [zone {:keys [state last-seen why]} stale-since]
  (let [seen (if last-seen
               (str "last seen online " (time/fmt-time zone last-seen))
               "never seen online by whiterose")]
    (case state
      :online  (str "Online: seen in the last run, " (time/fmt-time zone last-seen))
      :offline (str "Offline: not seen by the Deco in the last run, " seen)
      :unknown (str "Online status unknown: "
                    (case why
                      :stale        (str "no ingest since " (time/fmt-time zone stale-since))
                      :no-snapshot  "the last run could not read Pi-hole's network table"
                      :deco-failing "the Deco was not reached in the last run"
                      :deco-off     "Pi-hole did not see it in the last run and the Deco is not configured")
                    ", " seen))))

(defn presence-dot
  "A device's presence: a filled dot when online, a ring when offline, a
  dashed ring when unknown, as the source lights draw reached, unreachable
  and not configured, the words in its hint. Nil without a presence."
  [{:keys [presence]} {:keys [zone sources id]}]
  (when-let [state (:state presence)]
    (hint (ui/hint-id id "presence")
          [:span {:class (str "presence " (name state)) :role "img" :aria-label (presence-names state)}]
          (presence-text zone presence (:stale-since sources))
          {:class "presence-hint"})))

(defn new-device-mark
  "The NEW after a device's name when the device itself first joined the
  network in the window. Nil otherwise."
  [{{:keys [device]} :new} {:keys [zone id]}]
  (when device
    (hint (ui/hint-id id "new-device") [:span.new "NEW"]
          (str "First seen on the network " (time/fmt-time zone device))
          {:class "new-device-hint"})))

(defn you-mark
  "The YOU after a device's name when it is the device viewing the page
  (`:you`, the address the page was requested from). Nil otherwise."
  [{:keys [you]} {:keys [id]}]
  (when you
    (hint (ui/hint-id id "you") [:span.you "YOU"]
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

(defn reach-line
  "In a pivot, when the device first and last looked its target up, over all
  of whiterose's records (`whiterose.domain.pivot`). Nil outside a pivot."
  [{:keys [reach]} {:keys [zone id]}]
  (when-let [{first-at :first last-at :last :keys [since-records?]} reach]
    [:p.reach
     [:span "First "
      (if since-records?
        (hint (ui/hint-id id "first") [:span.when "since records began"]
              (str "First looked up " (breakdown/first-time zone first-at)
                   ", in whiterose's first 24 hours: most likely before"))
        [:span.when (ui/nbsp (breakdown/first-time zone first-at))])]
     [:span "Last " [:span.when (ui/nbsp (breakdown/first-time zone last-at))]]]))

(defn unusual-pill
  "The card's mark when the device was busy at hours it is usually quiet in
  the window: a link to its domains in the first of those hours."
  [{:keys [key unusual]} {{:keys [from to] :as v} :v :keys [zone dated? id]}]
  (when-let [{f :from t :to :as span} (first unusual)]
    (hint (ui/hint-id id "unusual")
          (ui/nav-a :a.pill.unusual (vr/query v assoc :open key :sel [(max f from) (min t to)])
                    "Unusual hours")
          (str "Busy at hours it is usually quiet, in this window ("
               (ui/spans-text unusual #(time/span-time zone % dated?) ", " (constantly "…"))
               "): open its domains for " (time/span-time zone span dated?)))))

(defn retry-pill
  "The card's mark when the device kept asking again in the window (answers
  probably not reaching it): a circling arrow and the retried lookups, a
  link zooming, in context, from its earliest burst to its latest (gaps
  between them included), with its domains open for that span
  (`whiterose.view.range/focus-query`)."
  [{:keys [key retries]} {{:keys [from to] :as v} :v :keys [zone dated? id]}]
  (when (seq retries)
    (let [f    (max from (:from (first retries)))
          t    (min to (:to (peek retries)))
          span {:from f :to t}]
      (hint (ui/hint-id id "retries")
            (ui/nav-a :a.pill.retries (vr/focus-query v key [f t])
                      [:span.kind ui/retries-icon]
                      (str (fmt-num (transduce (map :retried) + 0 retries)) " retries"))
            (str "No answer? Asked for the same names again and again, waiting longer each time, in this window ("
                 (ui/spans-text retries #(time/span-time zone % dated?) ", " (constantly "…"))
                 "): Pi-hole's answers probably did not reach it. Zoom to "
                 (time/span-time zone span dated?) " and open its domains")))))

(defn looked-up-pill
  "The card's mark when the device looked up other home devices in the
  window: a magnifier and how many, a link zooming, in context, from its
  first such lookup to its last (whole minutes), with its domains open for
  that span (`whiterose.view.range/focus-query`)."
  [{:keys [key looked-up]} {{:keys [from to] :as v} :v :keys [zone dated? id]}]
  (when (seq looked-up)
    (let [n    (device-picks/home-devices looked-up)
          f    (max from (* 60 (quot (long (reduce min (map :first looked-up))) 60)))
          t    (min to (+ 60 (* 60 (quot (long (reduce max (map :last looked-up))) 60))))
          span {:from f :to t}]
      (hint (ui/hint-id id "lan")
            (ui/nav-a :a.pill.lan (vr/focus-query v key [f t])
                      [:span.kind ui/looked-up-icon [:span.vh "Looked up"]]
                      (str (fmt-num n) " local"))
            (str "Looked up the names of " (plural n "home device") " in this window. Zoom to "
                 (time/span-time zone span dated?) " and open its domains")))))

(defn learning-mark
  "Says the device's usual hours are still being learned, so none is marked
  unusual yet. Nil once it has a baseline, or outside one (a pivot)."
  [{{:keys [state days]} :hours} {:keys [id]}]
  (when (= :learning state)
    (hint (ui/hint-id id "learning") [:span.learning "Learning"]
          (if (< days unusual-hours/min-days)
            (str "Not enough history yet to know when this device is usually quiet ("
                 days " of " unusual-hours/min-days
                 " days). Unusual hours will be marked after that.")
            "Learning when this device is usually quiet: too few lookups in its last four weeks to tell."))))

(defn tag-pills
  "The device's tags as pills, but its flags: the flag pills say more
  (`unusual-pill`, `retry-pill`, `looked-up-pill`). Nil without."
  [{:keys [tags]} {:keys [v now zone id]}]
  (seq (map-indexed (fn [i t] (ui/pill v t {:now now :zone zone :hint-id (ui/hint-id id "tag" i)}))
                    (remove #(= :flag (:kind %)) tags))))

(defn- quiet-windows
  "The device's usually quiet hours in the window, shaded behind its bars
  while a bar is less than a day: under a month's day bars they would be
  stripes."
  [{:keys [hours]} {:keys [v zone]}]
  (when-not (:edges v) (unusual-hours/quiet-windows hours zone (:from v) (:to v))))

(defn unusual-hours-text
  "The usually quiet hours and the unusual spans in words, for the trace's
  accessible label and its text without JavaScript: the first three spans,
  then how many more. Nil without."
  [{:keys [hours unusual] :as device} {:keys [zone dated?] :as env}]
  (not-empty
   (str (when (seq (quiet-windows device env)) (str "; " (unusual-hours/quiet-text hours)))
        (when (seq unusual)
          (str "; " (ui/spans-text unusual #(unusual-hours/label zone % dated?) "; "
                                   #(str "and " (plural % "more unusual span"))))))))

(defn unusual-hours-attrs
  "The trace's `data-unusual` (unusual spans) and `data-quiet` (usually
  quiet hours) attributes, those it has."
  [{:keys [unusual] :as device} {:keys [zone dated?] :as env}]
  (let [quiet (quiet-windows device env)]
    (cond-> {}
      (seq unusual) (assoc :data-unusual (unusual-hours/encode zone unusual dated?))
      (seq quiet)   (assoc :data-quiet (unusual-hours/encode-quiet quiet)))))

(defn retry-text
  "The retry bursts in words, for the trace's accessible label and its text
  without JavaScript: the first three, then how many more. Nil without."
  [{:keys [retries]} {:keys [zone dated?]}]
  (when (seq retries)
    (str "; " (ui/spans-text retries #(retry-bursts/label zone % dated?) "; "
                             #(str "and " (plural % "more retry burst"))))))

(defn retry-attrs
  "The trace's `data-retries` attribute, when it has retry bursts."
  [{:keys [retries]} {:keys [zone dated?]}]
  (when (seq retries)
    {:data-retries (retry-bursts/encode zone retries dated?)}))

(defn daily-text
  "In a pivot, the lookups on days only the daily counts hold, in words."
  [{:keys [daily]} _]
  (when (and daily (pos? daily))
    (str "; " (plural daily "more lookup") " on days kept as daily counts only")))

(defn hidden-text
  "Under Names only, the lookups the filter hides, in words."
  [{:keys [hidden]} _]
  (when (and hidden (pos? hidden))
    (str "; " (plural hidden "PTR lookup") " hidden")))

(defn parts
  "What the card `features` (`whiterose.web.card-features`) draw for
  `device` under key `k` (`:mark`, `:pill`...), in their order, the nils
  left out."
  [features k device env]
  (keep #(when-let [draw (k %)] (draw device env)) features))

(defn- device-url
  "The device's own web page, `http://` its first IPv4 address (an IPv6 one
  in brackets when it has none); nil without an address."
  [ips]
  (when-let [ip (or (first (remove #(str/includes? % ":") ips)) (first ips))]
    (str "http://" (if (str/includes? ip ":") (str "[" ip "]") ip) "/")))

(defn device-name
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
      (hint (ui/hint-id id "name") heading
            "No nickname in the Deco: named after its vendor or its address"
            {:class "name-hint"}))))

(def share-floor
  "Under this share (a fraction of the lookups) a segment of the share bar
  also gets a one-pixel mark, so it shows however narrow the row: 0.5% of a
  200px row is already a pixel."
  0.005)

(defn share-segments
  "The share bar's segments for `device`'s window totals: [{:verdict :x
  :width :floor?}], blocked, allowed then other from the left, the zero
  ones left out; `:x` and `:width` are fractions of the bar, and `:floor?`
  whether the segment is so thin it also gets a one-pixel mark. Empty when
  the device had no lookup in the window. Pure."
  [{:keys [total] :as device}]
  (if (pos? (or total 0))
    (:segments
     (reduce (fn [{:keys [x] :as acc} verdict]
               (let [n (get device verdict 0)
                     w (/ (double n) total)]
                 (cond-> (assoc acc :x (+ x w))
                   (pos? n) (update :segments conj {:verdict verdict :x x :width w
                                                    :floor?  (< w share-floor)}))))
             {:x 0.0 :segments []}
             device-series/verdicts))
    []))

(defn- pct
  "A fraction as an SVG length in percent, whatever the JVM's locale."
  [f]
  (String/format java.util.Locale/ROOT "%.3f%%" (to-array [(* 100.0 f)])))

(defn- share-pct
  "A share in whole percent (\"3%\"); a share that rounds to 0% but is not
  zero is \"<1%\", as the bar still draws it."
  [n total]
  (let [p (Math/round (* 100.0 (/ (double n) total)))]
    (if (zero? p) "<1%" (str p "%"))))

(defn share-text
  "What the share bar's hint says: each verdict's share of `device`'s
  lookups in the window, in whole percent, blocked, allowed then other, a
  verdict with no lookup left out. Nil without lookups. Pure."
  [{:keys [total] :as device}]
  (when (pos? (or total 0))
    (->> device-series/verdicts
         (filter #(pos? (get device % 0)))
         (map #(str (str/capitalize (name %)) " " (share-pct (get device %) total)))
         (str/join " · "))))

(defn share-bar
  "The thin bar along the bottom of a card's lead (name, addresses, pills),
  not under its trace: the window's blocked, allowed and other shares side
  by side (`share-segments`), so the proportion reads at a glance, and in
  percent in its hint (`share-text`); `id` is the card's. An SVG, its
  widths attributes (the CSP allows no inline styles); a segment under
  `share-floor` also gets a one-pixel mark, drawn last so a neighbour never
  covers it. Nil without lookups."
  [device id]
  (when-let [segments (not-empty (share-segments device))]
    (hint (ui/hint-id id "share")
          (into [:svg.share {:role "img" :aria-label "Lookups by verdict" :focusable "false"}]
                (concat
                 (for [{:keys [verdict x width]} segments]
                   [:rect {:class (name verdict) :x (pct x) :y 0 :width (pct width) :height "100%"}])
                 (for [{:keys [verdict x floor?]} segments :when floor?]
                   [:rect {:class (name verdict) :x (pct x) :y 0 :width 1 :height "100%"}])))
          (share-text device)
          {:class "share-hint"})))

(s/fdef share-text
  :args (s/cat :device map?)
  :ret  (s/nilable string?))

(s/def ::verdict #{:blocked :allowed :other})
(s/def ::x (s/double-in :min 0.0 :max 1.0 :NaN? false))
(s/def ::width (s/double-in :min 0.0 :max 1.0 :NaN? false))
(s/def ::floor? boolean?)
(s/fdef share-segments
  :args (s/cat :device map?)
  :ret  (s/coll-of (s/keys :req-un [::verdict ::x ::width ::floor?]) :kind vector?))

(def ^:private close-icon (ui/icon "m4 4 8 8M12 4l-8 8"))

(defn device-row
  "The card of `device` (`whiterose.device.series/series`, with what the
  card features added) in view `v`: what each of `ctx`'s `:features`
  draws, in their order, after its name (`:mark`), under its addresses
  (`:line`), in its pills (`:pill`, then `:note`), in its trace's words
  (`:trace-text`) and attributes (`:trace-attrs`)."
  [{:keys [key name total blocked bars minutes] :as device} v
   {:keys [breakdown zone peak-median features] :as ctx}]
  (let [share   (blocked-share blocked total)
        dated?  (> (- (:to v) (:from v)) vr/max-base-seconds)
        picks   (device-picks/picks device zone peak-median dated?)
        id      (ui/dom-id "device-" key)
        draw    #(parts features % device (assoc ctx :v v :id id :dated? dated?))
        ;; The trace's figures: its accessible label, and its text without JavaScript.
        figures (str (plural total "lookup") (when share (str ", " share))
                     ;; A peak pick says the peak itself, with its time.
                     (when-not (some #(= :peak (:kind %)) picks)
                       (str ", peak " (fmt-num (:peak minutes 0)) "/min"))
                     (when (seq picks) (str "; " (str/join "; " (map :label picks))))
                     (apply str (draw :trace-text)))
        open?   (= key (:key breakdown))
        panel   (ui/dom-id "domains-" key)
        firsts  (new-domains device)
        pills   (draw :pill)
        notes   (draw :note)]
    [:section.row {:id id :data-filter (device-series/search-text device)
                   :class (when open? "open")}
     [:div.lead
      [:div.title
       (device-name device id :h2.name)
       (draw :mark)
       (hint (ui/hint-id id "domains")
             (ui/nav-a :a.btn.toggle (if open? (:close (vr/links v)) (vr/query v assoc :open key))
                       {:aria-expanded (str open?)
                        :aria-controls panel}
                       "Domains" (when firsts [:span.toggle-new "NEW"]) (ui/caret open?))
             (str "Blocked and allowed domains in this time window"
                  (when firsts (str ". New to this device: " firsts))))]
      (sub-line device id)
      (merged-line device zone id)
      (draw :line)
      (when (or (seq pills) (seq notes))
        [:div.pills pills notes])
      (share-bar device id)]
     [:wr-chart (apply merge
                       (cond-> {:data-device  key
                                :data-blocked (str/join "," (:blocked bars))
                                :data-allowed (str/join "," (:allowed bars))
                                :data-other   (str/join "," (:other bars))
                                :data-peak    (:peak device)
                                :role         "group"
                                :tabindex     "0"
                                :aria-label   (str name ": " figures)}
                         (seq picks) (assoc :data-picks (device-picks/encode picks)))
                       (draw :trace-attrs))
      [:span.trace-text figures]]
     (when open?
       [:div.panel {:id panel}
        ;; A second way to close, at the panel itself: a long list leaves its toggle far above.
        (ui/nav-a :a.btn.close (:close (vr/links v))
                  {:aria-label (str "Close the domains of " name)}
                  close-icon)
        (breakdown/breakdown-panel breakdown v zone)])]))
