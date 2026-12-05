(ns whiterose.device-picks
  "The red-pen picks on a device's trace: moments worth a look, marked by
  hand as on a drum record.

  - probe: the first time in the window the device looked up another home
    device's address (see `whiterose.lan-lookups`), with how many home
    devices it looked up in the window.
  - peak:  the device's busiest minute, only when that minute stands far
    above the device's usual busy minutes (`outlier?`), or, for a
    short-lived burst, when it stands far above the page's devices
    (`standout?`), so most rows carry no ink. A pick,
    not a verdict: nothing here claims an anomaly.

  A pick is {:at epoch-seconds :kind :probe|:peak :label}. The chart reads
  them from the `data-picks` attribute (`encode`)."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str])
  (:import (java.time Instant ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(def outlier-ratio
  "A busiest minute is picked when it is at least this many times the
  device's 90th-percentile busy minute (DNS traffic is bursty: most devices
  have a minute several times their median, few one far above their 90th
  percentile)..."
  5)

(def outlier-floor
  "...and at least this many lookups..."
  20)

(def min-busy-minutes
  "...and the device had at least this many busy minutes in the window, so
  there is a usual level to stand out from."
  30)

(def burst-minutes
  "A device busy for fewer minutes than this in the window (two hours) is a
  short-lived burst: its own busy minutes are mostly the burst, so its 90th
  percentile cannot show it standing out, and the page has to (`standout?`)."
  120)

(def page-ratio
  "A burst's busiest minute is picked when it is at least this many times
  the page's median busiest minute (`page-median`), so a burst that stands
  out on the page gets ink and one merely above the middle does not."
  2)

(def ^:private hm (DateTimeFormatter/ofPattern "HH:mm"))
(def ^:private dated-hm (DateTimeFormatter/ofPattern "MMM d HH:mm"))

(defn- clock
  "\"10:50\", or with `dated?` (a window longer than a day) \"Dec 2 10:50\"."
  [^ZoneId zone at dated?]
  (.format ^DateTimeFormatter (if dated? dated-hm hm) (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long at)) zone)))

(defn home-devices
  "How many home devices the lookup `edges` (one device's, from
  `whiterose.lan-lookups/edges`) reached: distinct devices, or addresses when
  the device behind one is unknown. Pure."
  [edges]
  (count (into #{} (map #(or (:to %) (str "ip:" (:ip %)))) edges)))

(defn probe-pick
  "The probe pick for a device's lookup `edges` in the window, or nil; with
  `dated?`, its label says the day too. Pure."
  ([edges zone] (probe-pick edges zone false))
  ([edges zone dated?]
   (when (seq edges)
     (let [at (long (reduce min (map :first edges)))
           n  (home-devices edges)]
       {:at    at
        :kind  :probe
        :label (str "looked up " n " home device" (when-not (= 1 n) "s") " · " (clock zone at dated?))}))))

(defn outlier?
  "Whether a device's busiest minute stands out from its usual ones, for its
  `whiterose.device-series/histogram-stats`. Pure."
  [{:keys [peak p90 busy]}]
  (boolean (and peak p90 busy
                (>= busy min-busy-minutes)
                (>= peak outlier-floor)
                (>= peak (* outlier-ratio p90)))))

(defn page-median
  "The median busiest minute of the page's devices, from their
  `whiterose.device-series/histogram-stats` (nil for idle ones), or nil when
  none was busy: the level a short burst has to stand above. Pure."
  [all-stats]
  (let [peaks (vec (sort (keep :peak all-stats)))
        n     (count peaks)]
    (when (pos? n)
      (if (odd? n)
        (double (peaks (quot n 2)))
        (/ (+ (peaks (dec (quot n 2))) (peaks (quot n 2))) 2.0)))))

(defn standout?
  "Whether the busiest minute of a short-lived burst (fewer than
  `burst-minutes` busy minutes) stands out on the page: at least
  `outlier-floor` lookups and `page-ratio` times `median`, the page's
  `page-median`. A burst that dwarfs the page gets ink; a quiet device's
  blip does not. Pure."
  [{:keys [peak busy]} median]
  (boolean (and peak busy median
                (< busy burst-minutes)
                (>= peak outlier-floor)
                (>= peak (* page-ratio median)))))

(defn peak-pick
  "The peak pick for a device's minute `stats`, or nil when its busiest
  minute is neither an outlier nor, with the page's `median` peak, a
  standout; with `dated?`, its label says the day too. Pure."
  ([stats zone median] (peak-pick stats zone median false))
  ([stats zone median dated?]
   (when (or (outlier? stats) (standout? stats median))
     {:at    (:peak-at stats)
      :kind  :peak
      :label (format "peak %,d/min · %s" (long (:peak stats)) (clock zone (:peak-at stats) dated?))})))

(defn picks
  "The picks of `device` ({:looked-up edges :minutes stats}) in `zone`, with
  the page's `median` peak (`page-median`, nil when unknown), in time order.
  With `dated?` (a week or a month), their labels say the day too. Pure."
  ([device zone median] (picks device zone median false))
  ([{:keys [looked-up minutes]} zone median dated?]
   (->> [(probe-pick looked-up zone dated?) (peak-pick minutes zone median dated?)]
        (remove nil?)
        (sort-by :at)
        vec)))

(defn encode
  "The `data-picks` attribute for `picks`: \"at|kind|label\" entries joined
  by \";\". Pure."
  [picks]
  (str/join ";" (map (fn [{:keys [at kind label]}]
                       (str at "|" (name kind) "|" (str/replace label #"[;|]" " ")))
                     picks)))

(s/def ::at int?)
(s/def ::kind #{:probe :peak})
(s/def ::label string?)
(s/def ::pick (s/keys :req-un [::at ::kind ::label]))
(s/def ::zone #(instance? ZoneId %))
(s/def ::first number?)
(s/def ::edge (s/keys :req-un [::first]))
(s/def ::peak nat-int?)

(s/fdef home-devices
  :args (s/cat :edges (s/nilable (s/coll-of map?)))
  :ret  nat-int?)

(s/fdef probe-pick
  :args (s/cat :edges (s/nilable (s/coll-of ::edge)) :zone ::zone :dated? (s/? boolean?))
  :ret  (s/nilable ::pick))

(s/fdef outlier?
  :args (s/cat :stats (s/nilable map?))
  :ret  boolean?)

(s/def ::median (s/nilable number?))

(s/fdef page-median
  :args (s/cat :all-stats (s/coll-of (s/nilable (s/keys :req-un [::peak]))))
  :ret  ::median)

(s/fdef standout?
  :args (s/cat :stats (s/nilable map?) :median ::median)
  :ret  boolean?)

(s/fdef peak-pick
  :args (s/cat :stats (s/nilable map?) :zone ::zone :median ::median :dated? (s/? boolean?))
  :ret  (s/nilable ::pick))

(s/fdef picks
  :args (s/cat :device map? :zone ::zone :median ::median :dated? (s/? boolean?))
  :ret  (s/coll-of ::pick :kind vector?))

(s/fdef encode
  :args (s/cat :picks (s/coll-of ::pick))
  :ret  string?)
