(ns whiterose.device-series
  "Per-device lookup counts for a view, bucketed into bars."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.mac :as mac]
            [whiterose.store.devices :as devices]
            [whiterose.store.lookups :as lookups]))

(defn- short-mac
  "\" ·d0:f5:a1\": the end of MAC `key`, to tell devices apart."
  [key]
  (str " ·" (subs key (max 0 (- (count key) 8)))))

(defn device-label
  "The display name and whether it is a real nickname, for device key `key`
  (a MAC or `ip:<address>`) with its stored `name` and `vendor`. Pure."
  [key {:keys [name vendor]}]
  (cond
    (= key mac/null-mac)          {:name "Pi-hole" :named? true}
    (str/starts-with? key "ip:")  {:name (str "Unknown device (" (subs key 3) ")") :named? false}
    name                          {:name name :named? true}
    :else                         {:name   (str (or (not-empty vendor)
                                                    (if (mac/randomized? key) "Private MAC" "Unknown vendor"))
                                               (short-mac key))
                                   :named? false}))

(defn device-labels
  "{key {:name :named?}} for device keys `ks` with their stored `labels` ({mac
  {:name :vendor}}): `device-label`, and when two or more of them share a
  nickname, each of those ends with its short MAC, as unnamed devices do.
  Pure."
  [ks labels]
  (let [base  (into {} (map (fn [k] [k (device-label k (get labels k))])) (set ks))
        clash (->> (vals base) (filter :named?) (map :name) frequencies
                   (keep (fn [[n c]] (when (> c 1) n))) set)]
    (into {}
          (map (fn [[k {:keys [name named?] :as l}]]
                 [k (if (and named? (clash name) (mac/normalize k) (not= k mac/null-mac))
                      (assoc l :name (str name (short-mac k)))
                      l)]))
          base)))

(defn search-text
  "The lower-case text the device filter (`q`) searches: the display name,
  MAC, vendor and IPs of `device`. Pure."
  [{:keys [name mac vendor ips]}]
  (str/lower-case (str/join " " (remove str/blank? (concat [name mac vendor] ips)))))

(defn matches-query?
  "Whether `device` passes the text filter `q` (nil passes all): its
  `search-text` contains `q`, ignoring case. Pure."
  [q device]
  (or (nil? q) (str/includes? (search-text device) (str/lower-case q))))

(def verdicts
  "The verdicts a bar is split into, bottom to top."
  [:blocked :allowed :other])

(defn bucket-rows
  "{device {:blocked [n ...] :allowed [n ...] :other [n ...]}}: requests per
  bar and verdict for `rows` of minute counts, with `bars` bars of `bucket`
  seconds from epoch second `from`. Pure."
  [rows {:keys [from bucket bars]}]
  (let [zeros (vec (repeat bars 0))
        blank (zipmap verdicts (repeat zeros))]
    (reduce (fn [acc {:keys [device minute] :as row}]
              (let [i (quot (- (* 60 minute) from) bucket)]
                (if (< -1 i bars)
                  (update acc device
                          (fn [by-verdict]
                            (reduce (fn [m k] (update-in m [k i] + (get row k 0)))
                                    (or by-verdict blank)
                                    verdicts)))
                  acc)))
            {}
            rows)))

(defn totals
  "{:counts [n ...] :peak :total :allowed :blocked :other} of a device's
  `by-verdict` bars. Pure."
  [by-verdict]
  (let [counts (apply mapv + (map by-verdict verdicts))]
    (into {:counts counts
           :peak   (reduce max 0 counts)
           :total  (reduce + counts)}
          (map (fn [k] [k (reduce + (by-verdict k))]))
          verdicts)))

(defn- p90
  "The 90th percentile (nearest rank) of the sorted numbers `xs` (non-empty)."
  [xs]
  (nth xs (dec (long (Math/ceil (* 0.9 (count xs)))))))

(defn minute-stats
  "{device {:peak :peak-at :busy :p90}} for `rows` of minute counts: each
  device's busiest minute (lookups, and its start in epoch seconds; the
  earliest on a tie), how many minutes had any lookup, and the 90th
  percentile of those minutes. Pure."
  [rows]
  (->> rows
       (group-by :device)
       (into {} (map (fn [[device rs]]
                       (let [n      #(+ (get % :allowed 0) (get % :blocked 0) (get % :other 0))
                             counts (vec (sort (filter pos? (map n rs))))
                             top    (reduce (fn [a r] (if (or (> (n r) (n a))
                                                              (and (= (n r) (n a)) (< (:minute r) (:minute a))))
                                                        r a))
                                            rs)]
                         [device {:peak    (n top)
                                  :peak-at (* 60 (long (:minute top)))
                                  :busy    (count counts)
                                  :p90     (if (seq counts) (p90 counts) 0)}]))))))

(defn device-order
  "Device keys ordered by `base-totals` ({key total}) busiest first, ties by
  key, then any key of `extra` not in it. Pure."
  [base-totals extra]
  (let [ordered (->> base-totals (sort-by (juxt (comp - val) key)) (mapv key))
        known   (set ordered)]
    (into ordered (remove known) (sort extra))))

(defn series
  "The devices of view `v`: [{:key :name :named? :mac :vendor :ips :total
  :allowed :blocked :other :peak :counts :bars :minutes}], for the visible
  window: `:counts` are all lookups per bar, `:bars` the same split by
  verdict ({:blocked [..] :allowed [..] :other [..]}), `:peak` the tallest
  bar, `:minutes` the `minute-stats` (nil when idle in the window).

  The set and order come from the whole base window (the day, or the last
  24 h), busiest first, so zooming changes the bars, never which cards are
  shown or their order. A device idle in the zoomed window keeps its card,
  with zeros.

  `counts` ({:rows :base-totals}: the window's minute counts and the base
  window's {device total}) replace every lookup's counts, as the pivot's do
  (`whiterose.domain-devices`)."
  ([ds v] (series ds v nil))
  ([ds {:keys [from to base bars] :as v} counts]
   (let [[bf bt] (or base [from to])
         {:keys [rows base-totals]}
         (or counts {:rows        (lookups/minute-counts ds (quot from 60) (quot (+ to 59) 60))
                     :base-totals (lookups/device-totals ds (quot bf 60) (quot (+ bt 59) 60))})
         bars-of (bucket-rows rows v)
         minutes (minute-stats rows)
         order   (device-order base-totals (keys bars-of))
         stored  (devices/labels ds (filterv mac/normalize order) nil)
         labels  (device-labels order stored)
         ips     (lookups/devices-ips ds from to)
         idle    (zipmap verdicts (repeat (vec (repeat bars 0))))]
     (mapv (fn [key]
             (let [by-verdict (get bars-of key idle)]
               (merge (get labels key)
                      {:key    key
                       :mac    (when (and (mac/normalize key) (not= key mac/null-mac)) key)
                       :vendor (:vendor (get stored key))
                       :ips    (vec (get ips key))
                       :bars   by-verdict
                       :minutes (get minutes key)}
                      (totals by-verdict))))
           order))))

(s/fdef device-label
  :args (s/cat :key string? :info (s/nilable map?))
  :ret  (s/keys :req-un [::name ::named?]))
(s/fdef device-labels
  :args (s/cat :ks (s/coll-of string?) :labels (s/nilable map?))
  :ret  (s/map-of string? (s/keys :req-un [::name ::named?])))

(s/def ::peak nat-int?)
(s/def ::peak-at int?)
(s/def ::busy nat-int?)
(s/def ::p90 nat-int?)
(s/fdef minute-stats
  :args (s/cat :rows (s/coll-of (s/keys :req-un [::device ::minute])))
  :ret  (s/map-of any? (s/keys :req-un [::peak ::peak-at ::busy ::p90])))
(s/def ::device string?)
(s/def ::minute int?)

(s/fdef search-text
  :args (s/cat :device map?)
  :ret  string?)

(s/fdef matches-query?
  :args (s/cat :q (s/nilable string?) :device map?)
  :ret  boolean?)

(s/def ::name string?)
(s/def ::named? boolean?)
