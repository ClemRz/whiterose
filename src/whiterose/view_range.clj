(ns whiterose.view-range
  "The time window a page shows, read from its query string, and the links
  that move it. Pure: the clock (`now`) and the time zone are arguments.

  Query parameters:
  - `range=week|month` the length of the view: a week (Monday to Sunday,
                       hourly bars) or a calendar month (daily bars); absent =
                       a day (minute bars)
  - `day=YYYY-MM-DD`  a whole day in the configured zone, or the week or month
                       holding it; absent = the last 24 h, or the current week
                       or month
  - `base=FROM-TO`    epoch seconds: a day-, week- or month-long window dragged
                       off the calendar (it may cross midnight, never past now;
                       whole hours in a week, whole days in a month); it
                       replaces `day`, and the day it shows is that of its middle
  - `from`, `to`      epoch seconds: a zoomed window inside the day, the
                       24 h, or the `base`
  - `open=KEY`        the device (MAC or `ip:<address>`) whose domains are listed
  - `sel=FROM-TO`     epoch seconds: the bar the open device's domains are
                       listed for (a click on a chart), inside the window
  - `tag=KIND:VALUE`   repeated: show only devices with these tags (see
                       `whiterose.device-tags`)
  - `q=TEXT`           show only devices whose nickname, MAC, vendor or IP
                       contains TEXT (case-insensitive)
  - `domain=NAME`      pivot: only the devices that looked NAME up, their
                       traces counting its lookups only (`whiterose.domain-devices`)
  - `company=ORG`      the same across every domain of TrackerDB organization
                       ORG (its id); `domain` wins when both are given
  - `qtype=-PTR`       count names only: PTR lookups (address to name, service
                       discovery) hidden everywhere (`whiterose.query-types`);
                       absent = every lookup
  - `sort=name|address` the order of the device cards (`whiterose.card-order`);
                       absent = busiest first

  The URL is the whole state, so every view can be bookmarked, reloaded and
  reached with the browser's Back and Forward."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.card-order :as card-order]
            [whiterose.domain-info :as domain-info]
            [whiterose.query-types :as query-types])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.time DayOfWeek Instant LocalDate ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)
           (java.time.temporal ChronoUnit TemporalAdjusters)))

(def minute 60)
(def max-bars 1440)
(def min-zoom-seconds (* 5 minute))
(def min-base-seconds (* 23 3600))     ; a day's length, whatever DST does to it
(def max-base-seconds (* 25 3600))
(def hour 3600)

(defn- epoch [^ZonedDateTime zdt] (.toEpochSecond zdt))

(defn parse-range
  "The range of a `range` parameter: :week, :month, or :day (absent or
  anything else)."
  [s]
  (case s "week" :week "month" :month :day))

(defn period-start
  "The first day of the `range` (:day, :week from Monday, :month) holding
  local date `day`."
  ^LocalDate [range ^LocalDate day]
  (case range
    :day   day
    :week  (.with day (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY))
    :month (.withDayOfMonth day 1)))

(defn- plus-periods ^LocalDate [range ^LocalDate day n]
  (case range
    :day   (.plusDays day n)
    :week  (.plusWeeks day n)
    :month (.plusMonths day n)))

(defn previous-period
  "The first day of the `range` before the one holding `day`."
  [range day]
  (plus-periods range (period-start range day) -1))

(defn next-period
  "The first day of the `range` after the one holding `day`."
  [range day]
  (plus-periods range (period-start range day) 1))

(defn period-bounds
  "[start end) of the `range` holding local date `day` in `zone`, as epoch
  seconds (DST-aware)."
  [range ^LocalDate day ^ZoneId zone]
  (let [start (period-start range day)]
    [(epoch (.atStartOfDay start zone)) (epoch (.atStartOfDay (plus-periods range start 1) zone))]))

(defn day-bounds
  "[start end) of local date `day` in `zone`, as epoch seconds (DST-aware)."
  [^LocalDate day ^ZoneId zone]
  (period-bounds :day day zone))

(defn before-history?
  "Whether local date `day` in `zone` (or the `range` holding it) ends at or
  before epoch second `history-from`, when whiterose's history starts (nil:
  nothing fetched)."
  ([day zone history-from] (before-history? :day day zone history-from))
  ([range ^LocalDate day ^ZoneId zone history-from]
   (or (nil? history-from) (<= (second (period-bounds range day zone)) history-from))))

(defn day-edges
  "The local midnights in `zone` from epoch second `from` (a midnight) up to
  `to`, as epoch seconds: the edges of a month's daily bars, 23 or 25 hours
  apart where daylight saving time changes."
  [^ZoneId zone from to]
  (->> (iterate #(.plusDays ^LocalDate % 1) (LocalDate/ofInstant (Instant/ofEpochSecond from) zone))
       (map #(epoch (.atStartOfDay ^LocalDate % zone)))
       (take-while #(<= % to))
       vec))

(defn split-days
  "[from, to) as {:days [ISO date ...] :spans [[from to] ...]}: the local
  days in `zone` lying wholly inside it, and the parts before and after
  them (none when empty). A domain list reads its days from the daily
  counts and only its spans from the raw log. Pure."
  [^ZoneId zone from to]
  (let [start (LocalDate/ofInstant (Instant/ofEpochSecond from) zone)
        days  (->> (iterate #(.plusDays ^LocalDate % 1) start)
                   (map (fn [d] [d (day-bounds d zone)]))
                   (take-while (fn [[_ [ds _]]] (< ds to)))
                   (filter (fn [[_ [ds de]]] (and (<= from ds) (<= de to)))))]
    (if (empty? days)
      {:days [] :spans [[from to]]}
      (let [a (first (second (first days)))
            b (second (second (last days)))]
        {:days  (mapv (comp str first) days)
         :spans (filterv (fn [[f t]] (< f t)) [[from a] [b to]])}))))

(defn today [^ZoneId zone now]
  (LocalDate/ofInstant (Instant/ofEpochSecond (long now)) zone))

(defn parse-day [s]
  (when (and (string? s) (re-matches #"\d{4}-\d{2}-\d{2}" s))
    (try (LocalDate/parse s) (catch DateTimeParseException _ nil))))

(defn parse-device-key
  "`s` when it is a device key: a MAC (lower case, colons) or `ip:<address>`."
  [s]
  (when (and (string? s) (re-matches #"[0-9a-f]{2}(:[0-9a-f]{2}){5}|ip:[0-9A-Fa-f.:]{2,45}" s))
    s))

(def tag-kinds #{"network" "group" "deco" "isolated" "flag"})

(defn parse-tags
  "The valid `kind:value` tags of a `tag` parameter (one string or several),
  as a sorted set."
  [v]
  (into (sorted-set)
        (filter #(and (string? %)
                      (<= (count %) 80)
                      (when-let [[_ kind value] (re-matches #"([a-z]+):(.+)" %)]
                        (and (tag-kinds kind) (not (re-find #"[\x00-\x1f]" value))))))
        (if (sequential? v) v [v])))

(def max-query-length 100)

(defn parse-query
  "The trimmed text of a `q` parameter, or nil when it is blank, too long
  (over `max-query-length`) or holds control characters."
  [s]
  (when (string? s)
    (let [q (str/trim s)]
      (when (and (seq q) (<= (count q) max-query-length) (not (re-find #"[\x00-\x1f]" q)))
        q))))

(defn parse-domain
  "The domain name of a `domain` parameter, lower case and without a
  trailing dot, or nil when it is not a DNS name."
  [s]
  (when (domain-info/domain? s)
    (not-empty (str/lower-case (str/replace s #"\.$" "")))))

(defn parse-company
  "`s` when it can be a TrackerDB organization id (letters, digits, `_`, `-`
  and `.`, at most 80), else nil."
  [s]
  (when (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}" s))
    s))

(defn- parse-epoch [s]
  (some-> (when (string? s) (re-matches #"\d{1,11}" s)) parse-long))

(defn parse-sel
  "[from to] from a `sel` value \"FROM-TO\" when it is a span of at least a
  minute inside [wf, wt), else nil."
  [s wf wt]
  (when-let [[_ a b] (when (string? s) (re-matches #"(\d{1,11})-(\d{1,11})" s))]
    (let [f (parse-long a) t (parse-long b)]
      (when (and (<= wf f) (<= t wt) (>= (- t f) minute))
        [f t]))))

(defn bucket-seconds
  "Bar width for a window of `span` seconds: whole minutes, at most
  `max-bars` bars."
  [span]
  (* minute (max 1 (long (Math/ceil (/ span (* minute max-bars)))))))

(defn- local-date ^LocalDate [^ZoneId zone t]
  (LocalDate/ofInstant (Instant/ofEpochSecond t) zone))

(defn- parse-base
  "[from to] from a `base` value \"FROM-TO\" of `range`, else nil: a day
  (whole minutes, `min-base-seconds` to `max-base-seconds` long), a week
  (whole hours, 167 to 169 hours long) or a month (local midnights, 28 to 31
  days apart, each end snapped to the nearest), slid back to end with the
  current minute, hour or day (`latest` being the end of the current minute,
  `today` the local date) at the latest."
  [s range ^ZoneId zone latest ^LocalDate today]
  (when-let [[_ a b] (when (string? s) (re-matches #"(\d{1,11})-(\d{1,11})" s))]
    (let [a (parse-long a)
          b (parse-long b)]
      (if (= :month range)
        (let [fd   (local-date zone (+ a 43200))
              td   (local-date zone (+ b 43200))
              late (max 0 (.between ChronoUnit/DAYS (.plusDays today 1) td))
              at   #(epoch (.atStartOfDay (.minusDays ^LocalDate % late) zone))]
          (when (<= 28 (.between ChronoUnit/DAYS fd td) 31)
            [(at fd) (at td)]))
        (let [step    (if (= :week range) hour minute)
              [lo hi] (if (= :week range) [(* 167 hour) (* 169 hour)] [min-base-seconds max-base-seconds])
              f       (* step (quot a step))
              t       (* step (quot b step))
              late    (max 0 (- t (* step (long (Math/ceil (/ latest (double step)))))))]
          (when (<= lo (- t f) hi)
            [(- f late) (- t late)]))))))

(defn- day-of-middle [[f t] ^ZoneId zone]
  (LocalDate/ofInstant (Instant/ofEpochSecond (quot (+ f t) 2)) zone))

(defn view
  "The view for query params `params` (string keys or keywords), in `zone`
  at epoch second `now`:
  {:range :day|:week|:month :mode :day|:last24|:current :day LocalDate :today
   :anchor :base [from to] :moved? :latest :from :to :zoomed? :bucket :edges
   :bars :open :sel :tags :q :domain :company :qtype :sort}.

  `:base` is the whole range the page is about: the day, the last 24 h
  (`:last24`), the week or month holding `:day` (`:day` is its first day),
  the current week or month (`:current`, no day asked), or a window of that
  length dragged off the calendar (`:moved?`, its `:day` that of its
  middle). `:latest` is the end of the current minute, past which no moved
  base goes. A zoom stays inside the base. Bars are `:bucket` seconds wide:
  a minute in a day (or more, to keep at most `max-bars`), an hour in a
  week; a month's are its days, between the local midnights of `:edges`
  (nil otherwise), so a daylight-saving day is a 23- or 25-hour bar. `:sel`
  is [from to] or nil. `:anchor` is the day a switch to another range
  lands on: the zoom's middle, else today in a range that holds it, else
  `:day`. Bad or out-of-range parameters fall back to the unzoomed base; a
  future day falls back to the last 24 h (or the current week or month); a
  moved base that lands on a calendar period or on the last 24 h is that
  period or the last 24 h. `:domain` or `:company` (one at most) is the
  pivot, nil without one. `:qtype` is :names when PTR lookups are hidden,
  nil for every lookup. `:sort` is the cards' order, nil for busiest first."
  [params ^ZoneId zone now]
  (let [p        #(or (get params %) (get params (keyword %)))
        range    (parse-range (p "range"))
        today    (today zone now)
        latest   (* minute (inc (quot (long now) minute)))
        last24   [(- latest 86400) latest]
        asked    (some-> (parse-day (p "day")) (#(when-not (.isAfter ^LocalDate % today) %)))
        dragged  (parse-base (p "base") range zone latest today)
        [day moved] (cond
                      (nil? dragged) [(some->> asked (period-start range)) nil]
                      (and (= :day range) (= dragged last24)) [nil nil]
                      :else (let [d (period-start range (day-of-middle dragged zone))]
                              (if (= dragged (period-bounds range d zone)) [d nil] [d dragged])))
        mode     (cond day :day (= :day range) :last24 :else :current)
        [bf bt]  (cond moved moved
                       day   (period-bounds range day zone)
                       (= :last24 mode) last24
                       :else (period-bounds range today zone))
        zf       (parse-epoch (p "from"))
        zt       (parse-epoch (p "to"))
        zoom     (when (and zf zt)
                   (let [f (max bf (* minute (quot zf minute)))
                         t (min bt (* minute (long (Math/ceil (/ zt (double minute))))))]
                     (when (and (>= (- t f) min-zoom-seconds) (< (- t f) (- bt bf)))
                       [f t])))
        [f t]    (or zoom [bf bt])
        edges    (when (and (nil? zoom) (= :month range)) (day-edges zone bf bt))
        bucket   (cond zoom              (bucket-seconds (- t f))
                       (= :week range)   hour
                       (= :month range)  86400
                       :else             (bucket-seconds (- t f)))
        domain   (parse-domain (p "domain"))]
    {:range   range
     :mode    mode
     :day     (or day (period-start range today))
     :today   today
     :anchor  (cond (or zoom moved)                     (day-of-middle [f t] zone)
                    (not= :day mode)                    today
                    (= day (period-start range today))  today
                    :else                               day)
     :base    [bf bt]
     :moved?  (some? moved)
     :latest  latest
     :from    f
     :to      t
     :zoomed? (some? zoom)
     :bucket  bucket
     :edges   edges
     :bars    (if edges (dec (count edges)) (long (Math/ceil (/ (- t f) (double bucket)))))
     :open    (parse-device-key (p "open"))
     :sel     (when (parse-device-key (p "open")) (parse-sel (p "sel") f t))
     :tags    (parse-tags (p "tag"))
     :q       (parse-query (p "q"))
     :domain  domain
     :company (when-not domain (parse-company (p "company")))
     :qtype   (query-types/parse (p "qtype"))
     :sort    (card-order/parse (p "sort"))}))

(defn pan-step
  "The step, in seconds, a drag moves view `v`'s base by: a minute in a
  day, an hour in a week, a day in a month (the server then snaps it to
  local midnights)."
  [{:keys [range]}]
  (case range :week hour :month 86400 minute))

;; ---------------------------------------------------------------------------
;; Links
;; ---------------------------------------------------------------------------

(defn query-pairs
  "The [name value] pairs, in URL order, for {:range :day :base :from :to
  :open :sel :domain :company :tags :q :qtype :sort}: what a link's query
  string or a GET form's hidden inputs carry. A :day range is the default,
  left out."
  [{:keys [range day base from to open sel domain company tags q qtype sort]}]
  (cond-> []
    (#{:week :month} range) (conj ["range" (name range)])
    day  (conj ["day" (str day)])
    base (conj ["base" (str (first base) "-" (second base))])
    from (conj ["from" (str from)])
    to   (conj ["to" (str to)])
    open (conj ["open" open])
    sel  (conj ["sel" (str (first sel) "-" (second sel))])
    domain  (conj ["domain" domain])
    company (conj ["company" company])
    true (into (map (fn [t] ["tag" t])) tags)
    q    (conj ["q" q])
    qtype (conj ["qtype" (query-types/param qtype)])
    sort  (conj ["sort" (card-order/param sort)])))

(defn- encode [^String s] (URLEncoder/encode s StandardCharsets/UTF_8))

(defn query-string
  "The query string (with `?`, or \"\" when empty) for {:range :day :base
  :from :to :open :sel :domain :company :tags :q :qtype :sort}."
  [params]
  (let [parts (map (fn [[k v]] (str k "=" (if (#{"tag" "q" "domain" "company"} k) (encode v) v))) (query-pairs params))]
    (if (seq parts) (str "?" (str/join "&" parts)) "")))

(defn- base-params
  "The parameters every link of view `v` keeps: the range, the day (or the
  moved base), the open device, the pivot, the tag filter, the text filter,
  the query types, the cards' order."
  [{:keys [range mode day moved? base open domain company tags q qtype sort]}]
  (cond-> {}
    range         (assoc :range range)
    moved?        (assoc :base base)
    (and (= :day mode) (not moved?)) (assoc :day day)
    open          (assoc :open open)
    domain        (assoc :domain domain)
    company       (assoc :company company)
    (seq tags)    (assoc :tags tags)
    q             (assoc :q q)
    qtype         (assoc :qtype qtype)
    sort          (assoc :sort sort)))

(def ^:private kept
  "What a move to another day or period keeps."
  [:range :open :domain :company :tags :q :qtype :sort])

(def ranges
  "The ranges a view can show, in the order of their controls."
  [:day :week :month])

(defn links
  "The query strings of the navigation controls for view `v`. `:prev-day`
  and `:next-day` move by its range (a day, a week or a month); `:next-day`
  is nil when the next one starts after today; `:zoom-out` and `:reset` are
  nil when not zoomed. `:ranges` {range query}: the same view over another
  range, holding its `:anchor` (the current week or month, or the last
  24 h, when that holds today); its own range is the unzoomed base."
  [{:keys [mode ^LocalDate day ^LocalDate today anchor zoomed? from to base] :as v}]
  (let [range   (or (:range v) :day)
        [bf bt] base
        prev    (previous-period range day)
        nxt     (next-period range day)
        keep    (select-keys (base-params v) kept)
        at      (fn [r ^LocalDate d]
                  (query-string (cond-> (dissoc keep :range)
                                  (not= :day r) (assoc :range r)
                                  (or (= :day r) (not= d (period-start r today))) (assoc :day d))))
        switch  (fn [r]
                  (let [start (period-start r (or anchor day))]
                    (cond (= r range)                     (query-string (base-params v))
                          (= start (period-start r today)) (query-string (cond-> (dissoc keep :range)
                                                                           (not= :day r) (assoc :range r)))
                          :else                           (at r start))))
        span    (- to from)
        mid     (quot (+ from to) 2)
        out-f   (max bf (- mid span))
        out-t   (min bt (+ mid span))
        out-f   (if (= out-t bt) (max bf (- bt (* 2 span))) out-f)
        out-t   (if (= out-f bf) (min bt (+ bf (* 2 span))) out-t)
        out     (if (>= (- out-t out-f) (- bt bf))
                  (base-params v)
                  (assoc (base-params v) :from out-f :to out-t))
        here    (cond-> (base-params v) zoomed? (assoc :from from :to to))
        self    (cond-> here (:sel v) (assoc :sel (:sel v)))
        here-closed (dissoc here :open)]
    {:prev-day (at range prev)
     :next-day (when (and (not= :last24 mode) (not (.isAfter nxt today)))
                 (at range nxt))
     :last-24h (query-string (dissoc keep :range))
     :ranges   (into {} (map (juxt identity switch)) ranges)
     :reset    (when zoomed? (query-string (base-params v)))
     :zoom-out (when zoomed? (query-string out))
     :self     (query-string self)
     :close    (query-string here-closed)
     :unsel    (query-string here)}))

(defn- here
  "The parameters of view `v` as it is: base, zoom and bar selection."
  [v]
  (cond-> (base-params v)
    (:zoomed? v) (assoc :from (:from v) :to (:to v))
    (:sel v)     (assoc :sel (:sel v))))

(defn open-query
  "The query string of view `v` with device `key`'s domains open (for the
  selected bar, if any)."
  [v key]
  (query-string (assoc (here v) :open key)))

(def min-focus-seconds
  "A focus zoom (`focus-query`) is at least this long (30 minutes), so a
  few minutes still show what came before and after them."
  (* 30 minute))

(defn focus-query
  "The query string of view `v` zoomed to the span [f t] in context, with
  device `key`'s domains open for that span: the zoom adds the span's own
  length on each side, at least `min-focus-seconds` in all, in whole
  minutes; at an end of the base it slides inward to keep its length (no
  zoom when that is the whole base)."
  [{[bf bt] :base :as v} key [f t]]
  (let [span    (- t f)
        pad     (* minute (long (Math/ceil (/ (max span (/ (- min-focus-seconds span) 2)) (double minute)))))
        lo      (* minute (quot (long (- f pad)) minute))
        hi      (+ t pad)
        [zf zt] (cond (< lo bf) [bf (min bt (+ hi (- bf lo)))]
                      (> hi bt) [(max bf (- lo (- hi bt))) bt]
                      :else     [lo hi])]
    (query-string (cond-> (assoc (base-params v) :open key :sel [(max f bf) (min t bt)])
                    (< (- zt zf) (- bt bf)) (assoc :from zf :to zt)))))

(defn pick-prefix
  "The start of the query string for a click on a chart bar in view `v`, to
  which the client appends `open=KEY&sel=FROM-TO`."
  [v]
  (let [base (query-string (dissoc (here v) :open :sel))]
    (if (str/blank? base) "?" (str base "&"))))

(defn tag-query
  "The query string of view `v` with `tag` added to the filter, or removed
  when it is in it."
  [{:keys [tags] :as v} tag]
  (query-string (assoc (here v)
                       :tags (if (contains? tags tag) (disj tags tag) (conj (or tags (sorted-set)) tag)))))

(defn day-form-params
  "The parameters the day picker's form carries besides the day: those a
  move to another day keeps."
  [v]
  (select-keys (base-params v) kept))

(defn filter-form-params
  "The parameters the text filter's form carries besides `q`: the view as it
  is."
  [v]
  (dissoc (here v) :q))

(defn unfiltered-query
  "The query string of view `v` without its text filter."
  [v]
  (query-string (dissoc (here v) :q)))

(defn qtype-query
  "The query string of view `v` counting the lookups of `qtype`
  (`whiterose.query-types/presets`: nil for all of them)."
  [v qtype]
  (query-string (assoc (here v) :qtype qtype)))

(defn sort-query
  "The query string of view `v` with its cards in order `sort`
  (`whiterose.card-order/presets`: nil for busiest first)."
  [v sort]
  (query-string (assoc (here v) :sort sort)))

(defn untagged-query
  "The query string of view `v` without its tag filter."
  [v]
  (query-string (dissoc (here v) :tags)))

(defn zoom-query
  "The query string zooming view `v` to [from to]."
  [v from to]
  (query-string (assoc (base-params v) :from from :to to)))

(defn pan-prefix
  "The start of the query string a drag that moves view `v` in time leads to,
  to which the client appends `base=FROM-TO` (and the moved zoom's
  `&from=..&to=..`): what a move to another day keeps."
  [v]
  (let [base (query-string (select-keys (base-params v) kept))]
    (if (str/blank? base) "?" (str base "&"))))

(defn zoom-prefix
  "The start of a zoom query string for view `v`, to which the client appends
  `from=..&to=..`: \"?day=2026-11-29&\", \"?open=..&\" or \"?\"."
  [v]
  (let [base (query-string (base-params v))]
    (if (str/blank? base) "?" (str base "&"))))

(defn pivot-query
  "The query string of view `v` pivoted to `target`, {:domain name} or
  {:company id}: the same window and filters, no device open."
  [v target]
  (query-string (merge (dissoc (here v) :open :sel :domain :company) target)))

(defn unpivot-query
  "The query string of view `v` without its pivot: every device again."
  [v]
  (query-string (dissoc (here v) :domain :company)))

(defn pivot-prefix
  "The start of `pivot-query` for view `v`, to which the client appends
  `domain=..` or `company=..` (the domain card's links)."
  [v]
  (let [base (query-string (dissoc (here v) :open :sel :domain :company))]
    (if (str/blank? base) "?" (str base "&"))))

;; ---------------------------------------------------------------------------
;; Axis ticks
;; ---------------------------------------------------------------------------

(def tick-steps-minutes [1 2 5 10 15 30 60 120 180 360 720])
(def tick-steps-days
  "Longer windows tick on local midnights: every day, every other day, every
  Monday, every other Monday."
  [1 2 7 14])

(def ^:private hm (DateTimeFormatter/ofPattern "HH:mm"))
(def ^:private day-label (DateTimeFormatter/ofPattern "EEE, MMM d"))
(def ^:private month-label (DateTimeFormatter/ofPattern "MMMM yyyy"))

(defn- tick-times
  "The local times of ticks every `minutes` from the midnight before `from`,
  or, for windows too long for that, every `days` from the midnight (a
  Monday, for weekly ticks) before it."
  [^ZoneId zone from span max-ticks]
  (let [start   (-> (Instant/ofEpochSecond from) (ZonedDateTime/ofInstant zone) (.truncatedTo ChronoUnit/DAYS))
        minutes (first (filter #(<= (/ span (* 60 %)) max-ticks) tick-steps-minutes))]
    (if minutes
      (iterate #(.plusMinutes ^ZonedDateTime % minutes) start)
      (let [days  (or (first (filter #(<= (/ span (* 86400 %)) max-ticks) tick-steps-days)) (peek tick-steps-days))
            d0    (cond-> (.toLocalDate start)
                    (>= days 7) (.with (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)))]
        (map #(.atStartOfDay (.plusDays ^LocalDate d0 (* days %)) zone) (clojure.core/range))))))

(defn ticks
  "Axis ticks for [from to) in `zone`: [{:at epoch :label s}], aligned to the
  local wall clock, at most `max-ticks` of them (default 12). Midnight is
  labeled with the date."
  ([zone from to] (ticks zone from to 12))
  ([^ZoneId zone from to max-ticks]
   (->> (tick-times zone from (- to from) max-ticks)
        (map (fn [^ZonedDateTime z] [z (epoch z)]))
        (drop-while (fn [[_ at]] (< at from)))
        (take-while (fn [[_ at]] (< at to)))
        (mapv (fn [[^ZonedDateTime z at]]
                {:at    at
                 :label (if (and (zero? (.getHour z)) (zero? (.getMinute z)))
                          (.format day-label z)
                          (.format hm z))})))))

(defn range-label
  "A heading for [from to) in `zone`: \"Sun, Nov 29 · 00:00–24:00\" within a
  day, \"Mon, Nov 30 – Sun, Dec 6\" for whole days, \"November 2026\" for
  a calendar month."
  [^ZoneId zone from to]
  (let [zf       (ZonedDateTime/ofInstant (Instant/ofEpochSecond from) zone)
        zt       (ZonedDateTime/ofInstant (Instant/ofEpochSecond to) zone)
        zt-      (.minusSeconds zt 1)
        midnight #(= % (.truncatedTo ^ZonedDateTime % ChronoUnit/DAYS))]
    (cond
      (= (.toLocalDate zf) (.toLocalDate zt-))
      (str (.format day-label zf) " · " (.format hm zf) "–"
           (if (and (zero? (.getHour zt)) (zero? (.getMinute zt))) "24:00" (.format hm zt)))

      (and (midnight zf) (midnight zt) (= [from to] (period-bounds :month (.toLocalDate zf) zone)))
      (.format month-label zf)

      (and (midnight zf) (midnight zt))
      (str (.format day-label zf) " – " (.format day-label zt-))

      :else
      (str (.format day-label zf) " " (.format hm zf) " – " (.format day-label zt) " " (.format hm zt)))))

(s/def ::range #{:day :week :month})
(s/def ::mode #{:day :last24 :current})
(s/def ::edges (s/nilable (s/coll-of int? :kind vector? :min-count 2)))
(s/def ::from int?)
(s/def ::to int?)
(s/def ::bucket pos-int?)
(s/def ::bars pos-int?)
(s/def ::zoomed? boolean?)
(s/def ::moved? boolean?)
(s/def ::view (s/and (s/keys :req-un [::range ::mode ::from ::to ::bucket ::edges ::bars ::zoomed? ::moved?])
                     #(< (:from %) (:to %))
                     #(<= (:bars %) max-bars)
                     #(or (nil? (:edges %)) (= [(:from %) (:to %)] [(first (:edges %)) (peek (:edges %))]))))

(s/fdef view
  :args (s/cat :params (s/nilable map?) :zone #(instance? ZoneId %) :now nat-int?)
  :ret  ::view)

(s/fdef before-history?
  :args (s/cat :range (s/? ::range) :day #(instance? LocalDate %) :zone #(instance? ZoneId %)
               :history-from (s/nilable number?))
  :ret  boolean?)

(s/fdef parse-range
  :args (s/cat :s any?)
  :ret  ::range)

(s/fdef period-bounds
  :args (s/cat :range ::range :day #(instance? LocalDate %) :zone #(instance? ZoneId %))
  :ret  (s/and (s/tuple int? int?) #(< (first %) (second %))))

(s/fdef day-edges
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int?)
  :ret  (s/coll-of int? :kind vector?))

(s/fdef split-days
  :args (s/cat :zone #(instance? ZoneId %) :from number? :to number?)
  :ret  (s/keys :req-un [::days ::spans]))
(s/def ::days (s/coll-of string? :kind vector?))
(s/def ::spans (s/coll-of (s/tuple number? number?) :kind vector?))

(s/fdef range-label
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int?)
  :ret  string?)

(s/fdef parse-query
  :args (s/cat :s any?)
  :ret  (s/nilable string?))

(s/fdef parse-domain
  :args (s/cat :s any?)
  :ret  (s/nilable string?))

(s/fdef parse-company
  :args (s/cat :s any?)
  :ret  (s/nilable string?))

(s/fdef pivot-query
  :args (s/cat :v map? :target (s/or :domain (s/keys :req-un [::domain]) :company (s/keys :req-un [::company])))
  :ret  string?)
(s/def ::domain string?)
(s/def ::company string?)

(s/fdef qtype-query
  :args (s/cat :v map? :qtype :whiterose.query-types/qtype)
  :ret  string?)

(s/fdef sort-query
  :args (s/cat :v map? :sort :whiterose.card-order/sort)
  :ret  string?)

(s/fdef query-string
  :args (s/cat :params map?)
  :ret  string?)

(s/fdef ticks
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int? :max-ticks (s/? pos-int?))
  :ret  (s/coll-of (s/keys :req-un [::at ::label]) :kind vector?))
(s/def ::at int?)
(s/def ::label string?)
