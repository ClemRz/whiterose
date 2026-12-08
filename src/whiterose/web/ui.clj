(ns whiterose.web.ui
  "The page's building blocks, shared by its sections
  (`whiterose.web.pages.*`): hints, icons, links to another view,
  segmented switches, tag pills, numbers and spans in words."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.device-tags :as device-tags]
            [whiterose.time :as time]
            [whiterose.view-range :as vr]))

(defn fmt-num
  "\"12,345\"."
  [n]
  (format "%,d" (long n)))

(defn plural
  "\"1 lookup\", \"2 lookups\"; `words` when the plural is not `word` and an s."
  ([n word] (plural n word (str word "s")))
  ([n word words] (str (fmt-num n) " " (if (= 1 n) word words))))

(defn nbsp
  "`s` with no-break spaces, so a date and time never break apart."
  [s]
  (str/replace s " " " "))

(defn dom-id
  "An element id: `prefix` then `key` (a MAC or an IP), anything but letters
  and digits turned to `-`."
  [prefix key]
  (str prefix (str/replace key #"[^0-9A-Za-z]" "-")))

(defn hidden-inputs
  "Hidden inputs carrying `params` (see `whiterose.view-range/query-pairs`)
  through a GET form."
  [params]
  (for [[k value] (vr/query-pairs params)]
    [:input {:type "hidden" :name k :value value}]))

(defn- with-attrs
  "Hiccup element `el` with `attrs` merged into its attribute map."
  [[tag & more] attrs]
  (let [[a body] (if (map? (first more)) [(first more) (rest more)] [{} more])]
    (into [tag (merge a attrs)] body)))

(def ^:private interactive-tags #{"a" "button" "input" "select" "summary" "textarea"})

(defn hint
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

(defn hint-id
  "A hint's id: `parts` joined by `-`, anything but letters and digits turned
  to `-` (device keys are MACs and IPs)."
  [& parts]
  (str "hint-" (str/replace (str/join "-" (map #(if (keyword? %) (name %) (str %)) parts)) #"[^0-9A-Za-z]" "-")))

(defn icon
  "The page's 16×16 line icon, hidden from screen readers: one path's `d`, or
  a list of them, where Hiccup (a `[:path.fill …]`) is drawn as it is.
  `cls` adds a class to the icon's own (\"caret\")."
  ([paths] (icon nil paths))
  ([cls paths]
   (into [(keyword (str "svg.icon" (when cls (str "." cls)))) {:viewBox "0 0 16 16" :aria-hidden "true" :focusable "false"}]
         (map #(if (string? %) [:path {:d %}] %))
         (if (string? paths) [paths] paths))))

(defn caret
  "The disclosure caret, pointing down; `up?` points it up. A `<details>`
  summary uses it down and CSS turns it when open."
  [up?]
  (icon "caret" (if up? "m4 10 4-4 4 4" "m4 6 4 4 4-4")))

(def looked-up-icon
  "A magnifier: the mark of the looked-up flag, on its filter tag and on a
  card."
  (icon "M7 12A5 5 0 1 0 7 2a5 5 0 0 0 0 10ZM10.5 10.5 14 14"))

(def retries-icon
  "A circling arrow, asking again: the mark of the no-answer flag, on its
  filter tag and on a card."
  (icon "M13.5 8a5.5 5.5 0 1 1-1.6-3.9M12.25 1.5v2.75H9.5"))

(defn nav-a
  "An `<a>` (`tag`, `:a` and its classes) to the view of `query`, which
  navigation fetches in place (`data-nav`); then, as in Hiccup, an
  optional attribute map and the content."
  [tag query & more]
  (with-attrs (into [tag] more) {:href (str "/" query) :data-nav ""}))

(defn nav-link
  "A button to the view of `query`, or a disabled, non-link control when
  `query` is nil."
  [query label attrs]
  (if query
    (nav-a :a.btn query attrs label)
    [:span.btn.disabled (merge {:aria-disabled "true"} attrs) label]))

(defn seg-switch
  "A segmented group of view links (`tag`, `:div.seg` and its classes) named
  `label`: one per option {:hint-id :query :label :title :current?}, each
  with its `title` in a hint, the current one pressed (`aria-current`)."
  [tag label options]
  [tag {:role "group" :aria-label label}
   (for [{:keys [hint-id query title current?] text :label} options]
     (hint hint-id
           (nav-a :a.btn query {:aria-current (when current? "true")} text)
           title))])

(defn spans-text
  "The first three `spans` in words, each by `label` and joined by `sep`,
  then, when there are more, `sep` and what `more` says of how many."
  [spans label sep more]
  (str (str/join sep (map label (take 3 spans)))
       (when (> (count spans) 3) (str sep (more (- (count spans) 3))))))

(def ^:private kind-icons
  "A tag kind's mark, drawn where its name would be: Wi-Fi arcs, two people
  for a Deco group, a location pin for the Deco a device is connected to
  (Decos are named for the room they sit in)."
  {:network "M1.5 6a9.5 9.5 0 0 1 13 0M4 8.75a6 6 0 0 1 8 0M8 12.5v.01"
   :group   "M6 7a2.25 2.25 0 1 0 0-4.5A2.25 2.25 0 0 0 6 7ZM1.5 13.5a4.5 4.5 0 0 1 9 0M10.5 2.6a2.25 2.25 0 0 1 0 4.3M12 9.2a4.5 4.5 0 0 1 2.5 4.3"
   :deco    "M8 14.5S3.25 10 3.25 6.25a4.75 4.75 0 0 1 9.5 0C12.75 10 8 14.5 8 14.5ZM8 8a1.75 1.75 0 1 0 0-3.5A1.75 1.75 0 0 0 8 8Z"})

(def ^:private flag-icons
  "A flag's mark, drawn before its label."
  {(:id device-tags/looked-up-flag) looked-up-icon
   (:id device-tags/no-answer-flag) retries-icon})

(def ^:private stale-seconds
  "A Deco unit last seen longer ago than this is shown as the last one."
  900)

(defn pill
  "A tag as a link that adds it to the filter, or removes it when selected,
  with its hint `hint-id`. With `n`, the number of devices that have it."
  [v {:keys [id kind label meaning last-seen from-settings?]} {:keys [now zone n hint-id]}]
  (let [on?    (contains? (:tags v) id)
        stale? (and last-seen now (> (- now last-seen) stale-seconds))
        prefix (device-tags/kind-label kind)]
    (hint hint-id
          (nav-a :a (vr/tag-query v id)
                 {:class (cond-> (str "pill " (name kind)) on? (str " on") stale? (str " stale"))}
                 (when prefix
                   [:span.kind
                    (if-let [d (kind-icons kind)]
                      (list (icon d) [:span.vh prefix])
                      prefix)])
                 (when-let [mark (flag-icons id)] [:span.kind mark])
                 (if from-settings? [:span.configured label] label)
                 (when stale? [:span.kind "last"])
                 (when n [:span.n (fmt-num n)]))
          (str (if meaning
                 (str (if on? "Stop filtering on devices " "Show only devices ") meaning)
                 (str (if on? "Stop filtering on " "Show only devices with ")
                      (if prefix (str prefix " " label) label)))
               (when (= :flag kind) " in this window")
               (when stale? (str " (last connected " (time/fmt-time zone last-seen) ")"))
               (when from-settings?
                 (str ". " (if (= :isolated kind) "Isolation" "The group name")
                      " comes from whiterose's settings: the Deco's local API does not report it."))))))

(s/def ::hiccup (s/and vector? #(keyword? (first %))))
(s/def ::query (s/nilable string?))
(s/def ::hint-id string?)
(s/def ::title any?)
(s/def ::current? any?)
(s/def ::label any?)

(s/fdef fmt-num
  :args (s/cat :n number?)
  :ret  string?)

(s/fdef plural
  :args (s/cat :n number? :word string? :words (s/? string?))
  :ret  string?)

(s/fdef nbsp
  :args (s/cat :s string?)
  :ret  string?)

(s/fdef dom-id
  :args (s/cat :prefix string? :key string?)
  :ret  string?)

(s/fdef hint
  :args (s/cat :id string? :trigger ::hiccup :content any?
               :opts (s/? (s/nilable (s/keys :opt-un [::block? ::class]))))
  :ret  ::hiccup)

(s/fdef hint-id
  :args (s/* any?)
  :ret  string?)

(s/fdef icon
  :args (s/cat :cls (s/? (s/nilable string?))
               :paths (s/or :d string? :list (s/coll-of (s/or :d string? :el ::hiccup))))
  :ret  ::hiccup)

(s/fdef caret
  :args (s/cat :up? any?)
  :ret  ::hiccup)

(s/fdef nav-a
  :args (s/cat :tag keyword? :query ::query :more (s/* any?))
  :ret  ::hiccup)

(s/fdef nav-link
  :args (s/cat :query ::query :label any? :attrs (s/nilable map?))
  :ret  ::hiccup)

(s/fdef seg-switch
  :args (s/cat :tag keyword? :label string?
               :options (s/coll-of (s/keys :req-un [::hint-id ::query ::label ::title] :opt-un [::current?])))
  :ret  ::hiccup)

(s/fdef spans-text
  :args (s/cat :spans coll? :label ifn? :sep string? :more ifn?)
  :ret  string?)
