(ns whiterose.device-merges
  "Several MAC addresses read as one device: a phone or a computer whose
  private Wi-Fi address rotated appears under a new MAC, and the owner
  declares that the new one is the old device (`whiterose merge`).

  A merge is a fact with an interval, like a lease: from `:from` (until
  `:to`, nil while open) the lookups of `:mac` are those of the device
  `:into`. Lookups and counts keep the MAC that made them; merges apply when
  reading (`whiterose.store.merges`), so declaring or undoing one rewrites
  nothing. Undoing closes the interval.

  Merges chain: B into A from t1 and C into B from t2 make C's lookups A's
  from max(t1, t2). `resolve-chains` flattens them into intervals
  {:mac :device :from :to}, `:device` being the device at the end of the
  chain (the card); everything else reads those. A chain that comes back to
  its start at some moment is a cycle and is refused. Pure."
  (:require [clojure.spec.alpha :as s]))

(def ^:private inf Double/POSITIVE_INFINITY)

(defn- end [t] (or t inf))

(defn- open-end [t] (when (< t inf) t))

(defn non-empty?
  "Whether merge `m` applies to some moment: an undone merge is closed at its
  start. Pure."
  [{:keys [from to]}]
  (< from (end to)))

(defn- pieces
  "[[device from to] ...]: who `dev` is over [f t), following its own
  merges, `seen` the MACs already on the chain (a cycle when `dev` is one).
  `by-mac` holds each MAC's merges, oldest first."
  [by-mac seen dev f t]
  (when (seen dev)
    (throw (ex-info "These merges make a device part of itself"
                    {:type :merge/cycle :macs (vec (sort (conj seen dev)))})))
  (loop [c f [o & more] (get by-mac dev) acc []]
    (cond
      (>= c t) acc
      (nil? o) (conj acc [dev c t])
      (or (>= (:from o) t) (<= (end (:to o)) c)) (recur c more acc)
      :else
      (let [acc (cond-> acc (< c (:from o)) (conj [dev c (:from o)]))
            in  (max c (:from o))
            out (min t (end (:to o)))]
        (recur out more (into acc (pieces by-mac (conj seen dev) (:into o) in out)))))))

(defn- coalesce
  "Adjacent pieces of the same device as one."
  [ps]
  (reduce (fn [acc [d f t :as p]]
            (let [[pd pf pt] (peek acc)]
              (if (and (= d pd) (= f pt)) (conj (pop acc) [d pf t]) (conj acc p))))
          []
          ps))

(defn resolve-chains
  "The intervals `merges` ([{:mac :into :from :to}]) make, chains followed:
  [{:mac :device :from :to}], by MAC then time; `:to` nil while open. Undone
  merges (`non-empty?` false) are left out. Throws ex-info `:merge/cycle`
  when a device would be part of itself. Pure."
  [merges]
  (let [live  (filter non-empty? merges)
        by-mac (->> live
                    (map #(update % :to end))
                    (group-by :mac)
                    (into {} (map (fn [[m ms]] [m (vec (sort-by :from ms))]))))]
    (->> (vals by-mac)
         (mapcat (fn [ms]
                   (mapcat (fn [{:keys [mac from to] target :into}]
                             (for [[d f t] (coalesce (pieces by-mac #{mac} target from to))]
                               {:mac mac :device d :from f :to (open-end t)}))
                           ms)))
         (sort-by (juxt :mac :from))
         vec)))

(defn- covers? [{:keys [from to]} t] (and (<= from t) (< t (end to))))

(defn device-at
  "The device `mac`'s lookups at time `t` are, from the resolved `intervals`
  (`resolve-chains`): `mac` itself when no merge covers `t`. Pure."
  [intervals mac t]
  (or (some #(when (and (= mac (:mac %)) (covers? % t)) (:device %)) intervals) mac))

(defn involved
  "Every MAC in `intervals`, merged or merged into. Pure."
  [intervals]
  (into #{} (mapcat (juxt :mac :device)) intervals))

(defn members
  "The MACs whose lookups are device `key`'s at some time, other than `key`:
  a card's other addresses. Pure."
  [intervals key]
  (into (sorted-set) (comp (filter #(= key (:device %))) (map :mac) (remove #{key})) intervals))

(defn periods
  "The addresses merged into device `key` and when: [{:mac :from :to}],
  oldest first. Pure."
  [intervals key]
  (->> intervals
       (filter #(and (= key (:device %)) (not= key (:mac %))))
       (map #(select-keys % [:mac :from :to]))
       (sort-by (juxt :from :mac))
       vec))

(defn current-macs
  "The MACs that are device `key` at time `now`: itself and those merged
  into it then. What is current about a device (its tags, whether it is
  online) is the newest of theirs. Pure."
  [intervals key now]
  (into #{key} (comp (filter #(and (= key (:device %)) (covers? % now))) (map :mac)) intervals))

(defn newest-attrs
  "{attr {:value :last-seen}}: for each attribute, the value most recently
  seen among `attrs-by-mac` ({mac {attr {:value :last-seen}}}) for `macs`.
  Pure."
  [attrs-by-mac macs]
  (->> (keep attrs-by-mac macs)
       (apply merge-with (fn [a b] (if (> (or (:last-seen b) 0) (or (:last-seen a) 0)) b a)))
       (#(or % {}))))

(defn first-seen
  "{device first-seen}: when each device was first seen, from `seen` ({mac
  first-seen}): a MAC merged into another device when first seen counts for
  that device, which was first seen at the earliest of its MACs. Pure."
  [intervals seen]
  (reduce (fn [acc [m at]] (update acc (device-at intervals m at) (fnil min at) at)) {} seen))

(s/def ::mac string?)
(s/def ::into string?)
(s/def ::device string?)
(s/def ::from number?)
(s/def ::to (s/nilable number?))
(s/def ::merge (s/keys :req-un [::mac ::into ::from] :opt-un [::to]))
(s/def ::interval (s/keys :req-un [::mac ::device ::from ::to]))
(s/def ::intervals (s/coll-of ::interval))

(s/fdef non-empty?
  :args (s/cat :m (s/keys :req-un [::from] :opt-un [::to]))
  :ret  boolean?)

(s/fdef resolve-chains
  :args (s/cat :merges (s/coll-of ::merge))
  :ret  (s/coll-of ::interval :kind vector?))

(s/fdef device-at
  :args (s/cat :intervals ::intervals :mac string? :t number?)
  :ret  string?)

(s/fdef involved
  :args (s/cat :intervals ::intervals)
  :ret  set?)

(s/fdef members
  :args (s/cat :intervals ::intervals :key string?)
  :ret  (s/coll-of string? :kind set?))

(s/fdef periods
  :args (s/cat :intervals ::intervals :key string?)
  :ret  (s/coll-of (s/keys :req-un [::mac ::from ::to]) :kind vector?))

(s/fdef current-macs
  :args (s/cat :intervals ::intervals :key string? :now number?)
  :ret  (s/coll-of string? :kind set?))

(s/fdef newest-attrs
  :args (s/cat :attrs-by-mac map? :macs (s/coll-of string?))
  :ret  map?)

(s/fdef first-seen
  :args (s/cat :intervals ::intervals :seen (s/map-of string? number?))
  :ret  (s/map-of string? number?))
