(ns whiterose.retry-bursts
  "Minutes a device kept asking again: answers probably not reaching it.

  A resolver that gets no answer asks the same name again, waiting longer
  each time. Pi-hole logs every ask, and the answer it sent, but not whether
  the answer arrived: a reply lost on the way (a firewall, a VLAN, a Wi-Fi
  drop) looks like any other lookup. What gives it away is the device
  itself, asking again. The retries are counted per device and minute at
  ingest (`whiterose.store.lookups/recount-retries!`, which says what a
  retry is); a minute is a retry minute when it holds at least
  `min-retried` of them and they are at least `min-share` of its lookups,
  and retry minutes at most `merge-minutes` apart are one burst.

  An inference, not a fact: an app that backs off on its own looks the
  same, and a resolver that retries at a fixed rhythm (Linux's default) is
  not seen. A mark, as the picks are (`whiterose.device-picks`). A burst is
  {:from :to :retried :n}: epoch seconds, and the retries and lookups of
  its retry minutes. The chart reads bursts from the `data-retries`
  attribute (`encode`)."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.store.lookups :as lookups]
            [whiterose.unusual-hours :as unusual-hours]))

(def min-retried
  "A minute is a retry minute with at least this many retries..."
  5)

(def min-share
  "...that are at least this share of its lookups: a busy device's few
  retries are its apps', not a resolver left without answers..."
  0.25)

(def merge-minutes
  "...and retry minutes with at most this many other minutes between them
  are one burst."
  2)

(defn retry-minute?
  "Whether a minute of `n` lookups, `retried` of them retries, is a retry
  minute. Pure."
  [retried n]
  (and (>= retried min-retried) (>= retried (* min-share n))))

(defn bursts
  "The bursts of `minutes` ([[minute retried n] ...], oldest first): the
  retry minutes, those at most `merge-minutes` apart merged, as
  [{:from :to :retried :n}], oldest first. Pure."
  [minutes]
  (->> minutes
       (filter (fn [[_ retried n]] (retry-minute? retried n)))
       (reduce (fn [acc [m retried n]]
                 (let [prev (peek acc)
                       from (* 60 m)]
                   (if (and prev (<= (- from (:to prev)) (* 60 merge-minutes)))
                     (conj (pop acc) (-> prev
                                         (assoc :to (+ from 60))
                                         (update :retried + retried)
                                         (update :n + n)))
                     (conj acc {:from from :to (+ from 60) :retried retried :n n}))))
               [])))

(defn label
  "What a burst says: \"no answer? 08:20–08:26 · 227 retried lookups\", its
  time dated as `whiterose.unusual-hours/span-time`. Pure."
  [zone {:keys [retried] :as burst} dated?]
  (str "no answer? " (unusual-hours/span-time zone burst dated?)
       " · " (format "%,d" (long retried)) (if (= 1 retried) " retried lookup" " retried lookups")))

(defn encode
  "The `data-retries` attribute for `bursts`: \"from|to|label\" entries
  joined by \";\". Pure."
  [zone bursts dated?]
  (str/join ";" (map (fn [{:keys [from to] :as b}] (str from "|" to "|" (label zone b dated?))) bursts)))

(defn for-view
  "{device [burst ...]} for the cards `devices` of view `v`: the bursts in
  its window, read from the retries by minute; devices with none are left
  out. A merged device's MACs are one device (`intervals`). Under a
  query-type filter `qt` (`whiterose.query-types`), the retries and lookups
  are the ones it counts."
  ([ds v devices] (for-view ds v devices [] nil))
  ([ds {:keys [from to]} devices intervals qt]
   (let [wanted (set devices)]
     (->> (lookups/retry-minutes ds (quot (long from) 60) (long (Math/ceil (/ to 60.0))) intervals qt)
          (keep (fn [[d minutes]]
                  (when (wanted d)
                    (when-let [bs (seq (bursts minutes))] [d (vec bs)]))))
          (into {})))))

(s/def ::minute (s/tuple int? nat-int? nat-int?))
(s/def ::from int?)
(s/def ::to int?)
(s/def ::retried pos-int?)
(s/def ::n pos-int?)
(s/def ::burst (s/and (s/keys :req-un [::from ::to ::retried ::n]) #(< (:from %) (:to %))))

(s/fdef retry-minute?
  :args (s/cat :retried nat-int? :n nat-int?)
  :ret  boolean?)

(s/fdef bursts
  :args (s/cat :minutes (s/coll-of ::minute))
  :ret  (s/coll-of ::burst :kind vector?))

(s/fdef label
  :args (s/cat :zone #(instance? java.time.ZoneId %) :burst ::burst :dated? boolean?)
  :ret  string?)

(s/fdef encode
  :args (s/cat :zone #(instance? java.time.ZoneId %) :bursts (s/coll-of ::burst) :dated? boolean?)
  :ret  string?)
