(ns whiterose.device-series
  "Per-device request counts for a view, bucketed into bars."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.mac :as mac]
            [whiterose.store.devices :as devices]
            [whiterose.store.lookups :as lookups]))

(defn device-label
  "The display name and whether it is a real nickname, for device key `key`
  (a MAC or `ip:<address>`) with its stored `name` and `vendor`. Pure."
  [key {:keys [name vendor]}]
  (cond
    (= key mac/null-mac)          {:name "Pi-hole itself (localhost)" :named? true}
    (str/starts-with? key "ip:")  {:name (str "Unknown device (" (subs key 3) ")") :named? false}
    name                          {:name name :named? true}
    :else                         {:name   (str (or (not-empty vendor)
                                                    (if (mac/randomized? key) "Private MAC" "Unknown vendor"))
                                               " ·" (subs key (max 0 (- (count key) 8))))
                                   :named? false}))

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

(defn device-order
  "Device keys ordered by `base-totals` ({key total}) busiest first, ties by
  key, then any key of `extra` not in it. Pure."
  [base-totals extra]
  (let [ordered (->> base-totals (sort-by (juxt (comp - val) key)) (mapv key))
        known   (set ordered)]
    (into ordered (remove known) (sort extra))))

(defn series
  "The devices of view `v`: [{:key :name :named? :mac :vendor :ips :total
  :allowed :blocked :other :peak :counts :bars}], for the visible window:
  `:counts` are all requests per bar, `:bars` the same split by verdict
  ({:blocked [..] :allowed [..] :other [..]}), `:peak` the tallest bar.

  The set and order come from the whole base window (the day, or the last
  24 h), busiest first, so zooming changes the bars, never which cards are
  shown or their order. A device idle in the zoomed window keeps its card,
  with zeros."
  [ds {:keys [from to base bars] :as v}]
  (let [[bf bt] (or base [from to])
        rows    (lookups/minute-counts ds (quot from 60) (quot (+ to 59) 60))
        counts  (bucket-rows rows v)
        order   (device-order (lookups/device-totals ds (quot bf 60) (quot (+ bt 59) 60)) (keys counts))
        labels  (devices/labels ds (filterv mac/normalize order) nil)
        ips     (lookups/devices-ips ds from to)
        idle    (zipmap verdicts (repeat (vec (repeat bars 0))))]
    (mapv (fn [key]
            (let [info       (get labels key)
                  by-verdict (get counts key idle)]
              (merge (device-label key info)
                     {:key    key
                      :mac    (when (and (mac/normalize key) (not= key mac/null-mac)) key)
                      :vendor (:vendor info)
                      :ips    (vec (get ips key))
                      :bars   by-verdict}
                     (totals by-verdict))))
          order)))

(s/fdef device-label
  :args (s/cat :key string? :info (s/nilable map?))
  :ret  (s/keys :req-un [::name ::named?]))
(s/def ::name string?)
(s/def ::named? boolean?)
