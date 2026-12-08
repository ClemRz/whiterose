(ns whiterose.view.range
  "The time window a page shows, read from its query string, and the links
  that move it. Pure: the clock (`now`) and the time zone are arguments.

  Each query parameter is described once, in `url-params`: what it means,
  how it is read and written, and which links keep it. The calendar
  arithmetic is in `whiterose.time.period`, the axis and the heading in
  `whiterose.view.axis`.

  The URL is the whole state, so every view can be bookmarked, reloaded and
  reached with the browser's Back and Forward."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.domain.info :as domain-info]
            [whiterose.time :as time]
            [whiterose.time.period :as period]
            [whiterose.view.card-groups :as card-groups]
            [whiterose.view.card-order :as card-order]
            [whiterose.view.query-types :as query-types])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.time LocalDate ZoneId)
           (java.time.format DateTimeParseException)
           (java.time.temporal ChronoUnit)))

(def minute 60)
(def max-bars 1440)
(def min-zoom-seconds (* 5 minute))
(def min-base-seconds (* 23 3600))     ; a day's length, whatever DST does to it
(def max-base-seconds (* 25 3600))
(def hour 3600)

;; ---------------------------------------------------------------------------
;; Parameters
;; ---------------------------------------------------------------------------

(defn parse-range
  "The range of a `range` parameter: :week, :month, or :day (absent or
  anything else)."
  [s]
  (case s "week" :week "month" :month :day))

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

(defn- parse-span
  "[from to] from a value \"FROM-TO\" of epoch seconds, else nil."
  [s]
  (when-let [[_ a b] (when (string? s) (re-matches #"(\d{1,11})-(\d{1,11})" s))]
    [(parse-long a) (parse-long b)]))

(defn- span-param [[f t]] (str f "-" t))

(def url-params
  "Every query parameter of a view, in URL order:
  - `:name`    its name in the URL
  - `:key`     its key in the view, and in the maps `query-pairs` takes
  - `:doc`     what it means
  - `:parse`   its raw value (a string, or several) read, nil when bad;
               `view` then checks it against the others
  - `:write`   a value as URL text, nil to leave it out; once per value
               when `:many?`
  - `:encode?` whether that text is URL-encoded
  - `:value`   what view `v` holds of it (default: its `:key`), nil when
               its URL leaves it out
  - `:link?`   whether every link of a view keeps it (`base-params`)
  - `:move?`   whether a move to another day or period keeps it"
  [{:name "range" :key :range :link? true :move? true
    :doc "`week` or `month`: the length of the view, a week (Monday to
          Sunday, hourly bars) or a calendar month (daily bars); absent = a
          day (minute bars)"
    :parse parse-range :write #(when (#{:week :month} %) (name %))}
   {:name "day" :key :day :link? true
    :doc "`YYYY-MM-DD`: a whole day in the configured zone, or the week or
          month holding it; absent = the last 24 h, or the current week or
          month"
    :parse parse-day :write str
    :value #(when (and (= :day (:mode %)) (not (:moved? %))) (:day %))}
   {:name "base" :key :base :link? true
    :doc "`FROM-TO`, epoch seconds: a day-, week- or month-long window
          dragged off the calendar (it may cross midnight, never past now;
          whole hours in a week, whole days in a month); it replaces `day`,
          and the day it shows is that of its middle"
    :parse parse-span :write span-param
    :value #(when (:moved? %) (:base %))}
   {:name "from" :key :from
    :doc "epoch seconds, with `to`: a zoomed window inside the day, the
          24 h, or the `base`"
    :parse parse-epoch :write str
    :value #(when (:zoomed? %) (:from %))}
   {:name "to" :key :to
    :doc "epoch seconds: the end of the zoom (see `from`)"
    :parse parse-epoch :write str
    :value #(when (:zoomed? %) (:to %))}
   {:name "open" :key :open :link? true :move? true
    :doc "the device (MAC or `ip:<address>`) whose domains are listed"
    :parse parse-device-key :write identity}
   {:name "sel" :key :sel
    :doc "`FROM-TO`, epoch seconds: the bar the open device's domains are
          listed for (a click on a chart), inside the window"
    :parse parse-span :write span-param}
   {:name "domain" :key :domain :link? true :move? true :encode? true
    :doc "pivot: only the devices that looked the name up, their traces
          counting its lookups only (`whiterose.domain.pivot`)"
    :parse parse-domain :write identity}
   {:name "company" :key :company :link? true :move? true :encode? true
    :doc "the same across every domain of a TrackerDB organization (its
          id); `domain` wins when both are given"
    :parse parse-company :write identity}
   {:name "tag" :key :tags :link? true :move? true :encode? true :many? true
    :doc "`KIND:VALUE`, repeated: show only devices with these tags (see
          `whiterose.device.tags`)"
    :parse parse-tags :write identity
    :value #(not-empty (:tags %))}
   {:name "q" :key :q :link? true :move? true :encode? true
    :doc "show only devices whose nickname, MAC, vendor or IP contains the
          text (case-insensitive)"
    :parse parse-query :write identity}
   {:name "qtype" :key :qtype :link? true :move? true
    :doc "`-PTR`: count names only, PTR lookups (address to name, service
          discovery) hidden everywhere (`whiterose.view.query-types`); absent =
          every lookup"
    :parse query-types/parse :write query-types/param}
   {:name "sort" :key :sort :link? true :move? true
    :doc "`name` or `address`: the order of the device cards
          (`whiterose.view.card-order`); absent = busiest first"
    :parse card-order/parse :write card-order/param}
   {:name "group" :key :group :link? true :move? true
    :doc "`wifi`, `group`, `deco`, `presence` or `vendor`: the device cards
          in groups (`whiterose.view.card-groups`); absent = one list"
    :parse card-groups/parse :write card-groups/param}])

(defn- read-params
  "Each parameter of `params` (string keys or keywords) read by its
  `:parse`, by `:key`."
  [params]
  (into {}
        (map (fn [{:keys [key parse] pname :name}]
               [key (parse (or (get params pname) (get params (keyword pname))))]))
        url-params))

;; ---------------------------------------------------------------------------
;; The view
;; ---------------------------------------------------------------------------

(defn- sel-inside
  "`sel` [from to] when it is a span of at least a minute inside [wf, wt),
  else nil."
  [[f t :as sel] wf wt]
  (when (and sel (<= wf f) (<= t wt) (>= (- t f) minute))
    sel))

(defn bucket-seconds
  "Bar width for a window of `span` seconds: whole minutes, at most
  `max-bars` bars."
  [span]
  (* minute (max 1 (long (Math/ceil (/ span (* minute max-bars)))))))

(defn- fit-base
  "[from to] from a `base` span [a b] of `range`, else nil: a day (whole
  minutes, `min-base-seconds` to `max-base-seconds` long), a week (whole
  hours, 167 to 169 hours long) or a month (local midnights, 28 to 31 days
  apart, each end snapped to the nearest), slid back to end with the
  current minute, hour or day (`latest` being the end of the current
  minute, `today` the local date) at the latest."
  [[a b :as span] range ^ZoneId zone latest ^LocalDate today]
  (when span
    (if (= :month range)
      (let [fd   (time/local-date zone (+ a 43200))
            td   (time/local-date zone (+ b 43200))
            late (max 0 (.between ChronoUnit/DAYS (.plusDays today 1) td))
            at   #(time/day-start zone (.minusDays ^LocalDate % late))]
        (when (<= 28 (.between ChronoUnit/DAYS fd td) 31)
          [(at fd) (at td)]))
      (let [step    (if (= :week range) hour minute)
            [lo hi] (if (= :week range) [(* 167 hour) (* 169 hour)] [min-base-seconds max-base-seconds])
            f       (* step (quot a step))
            t       (* step (quot b step))
            late    (max 0 (- t (* step (long (Math/ceil (/ latest (double step)))))))]
        (when (<= lo (- t f) hi)
          [(- f late) (- t late)])))))

(defn- day-of-middle [[f t] ^ZoneId zone]
  (time/local-date zone (quot (+ f t) 2)))

(defn view
  "The view for query params `params` (string keys or keywords, see
  `url-params`), in `zone` at epoch second `now`:
  {:range :day|:week|:month :mode :day|:last24|:current :day LocalDate :today
   :anchor :base [from to] :moved? :latest :from :to :zoomed? :bucket :edges
   :bars :open :sel :tags :q :domain :company :qtype :sort :group}.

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
  nil for every lookup. `:sort` is the cards' order, nil for busiest first;
  `:group` what they are grouped by, nil for one list."
  [params ^ZoneId zone now]
  (let [{:keys [range open tags q domain company qtype sort group] :as p} (read-params params)
        today    (period/today zone now)
        latest   (* minute (inc (quot (long now) minute)))
        last24   [(- latest 86400) latest]
        asked    (some-> (:day p) (#(when-not (.isAfter ^LocalDate % today) %)))
        dragged  (fit-base (:base p) range zone latest today)
        [day moved] (cond
                      (nil? dragged) [(some->> asked (period/period-start range)) nil]
                      (and (= :day range) (= dragged last24)) [nil nil]
                      :else (let [d (period/period-start range (day-of-middle dragged zone))]
                              (if (= dragged (period/period-bounds range d zone)) [d nil] [d dragged])))
        mode     (cond day :day (= :day range) :last24 :else :current)
        [bf bt]  (cond moved moved
                       day   (period/period-bounds range day zone)
                       (= :last24 mode) last24
                       :else (period/period-bounds range today zone))
        zf       (:from p)
        zt       (:to p)
        zoom     (when (and zf zt)
                   (let [f (max bf (* minute (quot zf minute)))
                         t (min bt (* minute (long (Math/ceil (/ zt (double minute))))))]
                     (when (and (>= (- t f) min-zoom-seconds) (< (- t f) (- bt bf)))
                       [f t])))
        [f t]    (or zoom [bf bt])
        edges    (when (and (nil? zoom) (= :month range)) (period/day-edges zone bf bt))
        bucket   (cond zoom              (bucket-seconds (- t f))
                       (= :week range)   hour
                       (= :month range)  86400
                       :else             (bucket-seconds (- t f)))]
    {:range   range
     :mode    mode
     :day     (or day (period/period-start range today))
     :today   today
     :anchor  (cond (or zoom moved)                            (day-of-middle [f t] zone)
                    (not= :day mode)                           today
                    (= day (period/period-start range today))  today
                    :else                                      day)
     :base    [bf bt]
     :moved?  (some? moved)
     :latest  latest
     :from    f
     :to      t
     :zoomed? (some? zoom)
     :bucket  bucket
     :edges   edges
     :bars    (if edges (dec (count edges)) (long (Math/ceil (/ (- t f) (double bucket)))))
     :open    open
     :sel     (when open (sel-inside (:sel p) f t))
     :tags    tags
     :q       q
     :domain  domain
     :company (when-not domain company)
     :qtype   qtype
     :sort    sort
     :group   group}))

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
  "The [name value] pairs, in URL order, for parameters by `:key` of
  `url-params` ({:range :day :base :from :to :open :sel :domain :company
  :tags :q :qtype :sort :group}): what a link's query string or a GET form's
  hidden inputs carry. A :day range is the default, left out."
  [params]
  (into []
        (mapcat (fn [{:keys [key write many?] pname :name}]
                  (when-some [x (get params key)]
                    (keep #(some->> (write %) (vector pname)) (if many? x [x])))))
        url-params))

(def ^:private encoded
  "The names of the parameters whose text is URL-encoded."
  (into #{} (comp (filter :encode?) (map :name)) url-params))

(defn- encode [^String s] (URLEncoder/encode s StandardCharsets/UTF_8))

(defn query-string
  "The query string (with `?`, or \"\" when empty) for parameters by `:key`
  of `url-params`."
  [params]
  (let [parts (map (fn [[k v]] (str k "=" (if (encoded k) (encode v) v))) (query-pairs params))]
    (if (seq parts) (str "?" (str/join "&" parts)) "")))

(defn- url-values
  "The parameters of `url-params` matching `pred` that view `v` holds, by
  `:key`."
  [v pred]
  (into {}
        (keep (fn [{:keys [key value] :as param}]
                (when (pred param)
                  (when-some [x ((or value key) v)]
                    [key x]))))
        url-params))

(defn- base-params
  "The parameters every link of view `v` keeps (`:link?`): the range, the
  day (or the moved base), the open device, the pivot, the tag filter, the
  text filter, the query types, the cards' order and grouping."
  [v]
  (url-values v :link?))

(defn- here
  "The parameters of view `v` as it is: base, zoom and bar selection."
  [v]
  (url-values v any?))

(def ^:private kept
  "What a move to another day or period keeps (`:move?`)."
  (into [] (comp (filter :move?) (map :key)) url-params))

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
        prev    (period/previous-period range day)
        nxt     (period/next-period range day)
        keep    (select-keys (base-params v) kept)
        at      (fn [r ^LocalDate d]
                  (query-string (cond-> (dissoc keep :range)
                                  (not= :day r) (assoc :range r)
                                  (or (= :day r) (not= d (period/period-start r today))) (assoc :day d))))
        switch  (fn [r]
                  (let [start (period/period-start r (or anchor day))]
                    (cond (= r range)                             (query-string (base-params v))
                          (= start (period/period-start r today)) (query-string (cond-> (dissoc keep :range)
                                                                                  (not= :day r) (assoc :range r)))
                          :else                                   (at r start))))
        span    (- to from)
        mid     (quot (+ from to) 2)
        out-f   (max bf (- mid span))
        out-t   (min bt (+ mid span))
        out-f   (if (= out-t bt) (max bf (- bt (* 2 span))) out-f)
        out-t   (if (= out-f bf) (min bt (+ bf (* 2 span))) out-t)
        out     (if (>= (- out-t out-f) (- bt bf))
                  (base-params v)
                  (assoc (base-params v) :from out-f :to out-t))
        self    (here v)
        unsel   (dissoc self :sel)]
    {:prev-day (at range prev)
     :next-day (when (and (not= :last24 mode) (not (.isAfter nxt today)))
                 (at range nxt))
     :last-24h (query-string (dissoc keep :range))
     :ranges   (into {} (map (juxt identity switch)) ranges)
     :reset    (when zoomed? (query-string (base-params v)))
     :zoom-out (when zoomed? (query-string out))
     :self     (query-string self)
     :close    (query-string (dissoc unsel :open))
     :unsel    (query-string unsel)}))

(defn query
  "The query string of view `v` as it is (window, zoom, bar, device and
  filters), or changed by `f` and `args` the way `swap!` changes an atom:
  `(query v assoc :sort :name)`, `(query v dissoc :q)`. The map `f`
  changes holds parameters by `:key` of `url-params`; a nil value is left
  out."
  ([v] (query-string (here v)))
  ([v f & args] (query-string (apply f (here v) args))))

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

(defn- prefix
  "The query string of `params` for the client to append to: ending with
  `&`, or \"?\" when empty."
  [params]
  (let [base (query-string params)]
    (if (str/blank? base) "?" (str base "&"))))

(defn pick-prefix
  "The start of the query string for a click on a chart bar in view `v`, to
  which the client appends `open=KEY&sel=FROM-TO`."
  [v]
  (prefix (dissoc (here v) :open :sel)))

(defn tag-query
  "The query string of view `v` with `tag` added to the filter, or removed
  when it is in it."
  [{:keys [tags] :as v} tag]
  (query v assoc :tags (if (contains? tags tag) (disj tags tag) (conj (or tags (sorted-set)) tag))))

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

(defn zoom-query
  "The query string zooming view `v` to [from to]."
  [v from to]
  (query-string (assoc (base-params v) :from from :to to)))

(defn pan-prefix
  "The start of the query string a drag that moves view `v` in time leads to,
  to which the client appends `base=FROM-TO` (and the moved zoom's
  `&from=..&to=..`): what a move to another day keeps."
  [v]
  (prefix (select-keys (base-params v) kept)))

(defn zoom-prefix
  "The start of a zoom query string for view `v`, to which the client appends
  `from=..&to=..`: \"?day=2026-11-29&\", \"?open=..&\" or \"?\"."
  [v]
  (prefix (base-params v)))

(defn pivot-query
  "The query string of view `v` pivoted to `target`, {:domain name} or
  {:company id}: the same window and filters, no device open."
  [v target]
  (query v #(merge (dissoc % :open :sel :domain :company) target)))

(defn pivot-prefix
  "The start of `pivot-query` for view `v`, to which the client appends
  `domain=..` or `company=..` (the domain card's links)."
  [v]
  (prefix (dissoc (here v) :open :sel :domain :company)))

(s/def ::range ::period/range)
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

(s/fdef parse-range
  :args (s/cat :s any?)
  :ret  ::range)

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

(s/fdef query
  :args (s/cat :v map? :change (s/? (s/cat :f ifn? :args (s/* any?))))
  :ret  string?)

(s/fdef query-string
  :args (s/cat :params map?)
  :ret  string?)
