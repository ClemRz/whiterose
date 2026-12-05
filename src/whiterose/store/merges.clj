(ns whiterose.store.merges
  "Device merges (`device_merge`, `whiterose.device-merges`) and the one place
  reads apply them.

  Lookups and counts keep the MAC that made them. A read that groups or
  filters by device puts `device-sql` (or `match-sql`) where it would name
  the device column: an SQL expression for the device a row is, from the
  resolved `intervals` loaded once per request. Without merges it is the
  column itself, so the query is the one it always was.

  A count row covers a span (a minute, an hour, a local day): it is the
  merged device's when the merge covers any part of it. Only the row
  holding the merge's start or end can mix both, and it goes whole to the
  merged device."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.device-merges :as device-merges])
  (:import (java.time Instant LocalDate ZoneId)))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(defn- local-day [^ZoneId zone at]
  (str (LocalDate/ofInstant (Instant/ofEpochMilli (long (* 1000 at))) zone)))

(defn all
  "Every merge recorded, undone ones included: [{:id :mac :into :from :to
  :recorded-at}], by MAC then start."
  [ds]
  (->> (jdbc/execute! ds ["SELECT id, mac, into_mac, valid_from, valid_to, recorded_at FROM device_merge
                           ORDER BY mac, valid_from, id"]
                      as-maps)
       (mapv (fn [{:keys [id mac into_mac valid_from valid_to recorded_at]}]
               {:id id :mac mac :into into_mac :from valid_from :to valid_to :recorded-at recorded_at}))))

(defn intervals
  "The merges in force, chains followed (`whiterose.device-merges/resolve-chains`),
  each with the local days (ISO dates, `zone`) it touches, `:to-day` nil
  while open: what reads take as `intervals`."
  [ds zone]
  (mapv (fn [{:keys [from to] :as i}]
          (assoc i :from-day (local-day zone from) :to-day (some->> to (+ -0.001) (local-day zone))))
        (device-merges/resolve-chains (all ds))))

(defn record!
  "Record that from `from` (epoch seconds) the lookups of `mac` are those of
  the device `into`. Refuses, with ex-info, a MAC merged into itself
  (`:merge/same`), a MAC whiterose never saw (`:merge/unknown-device`), a
  span overlapping another merge of `mac` (`:merge/overlap`) and a chain
  that comes back to `mac` (`:merge/cycle`). Returns the new merge's id."
  [tx {:keys [mac from now] target :into}]
  (when (= mac target)
    (throw (ex-info "A device cannot be merged into itself" {:type :merge/same :mac mac})))
  (let [known (into #{} (map :mac) (jdbc/execute! tx ["SELECT mac FROM device WHERE mac IN (?, ?)" mac target]
                                                  as-maps))]
    (when-let [unknown (seq (remove known [mac target]))]
      (throw (ex-info "whiterose has never seen this device" {:type :merge/unknown-device :macs (vec unknown)}))))
  (when-let [other (jdbc/execute-one! tx ["SELECT into_mac, valid_from, valid_to FROM device_merge
                                           WHERE mac = ? AND (valid_to IS NULL OR valid_to > valid_from)
                                             AND (valid_to IS NULL OR valid_to > ?)
                                           LIMIT 1" mac from]
                                      as-maps)]
    (throw (ex-info "The device is already merged then" {:type :merge/overlap :mac mac :from from :other other})))
  (device-merges/resolve-chains (conj (all tx) {:mac mac :into target :from from :to nil}))
  (-> (jdbc/execute-one! tx ["INSERT INTO device_merge (mac, into_mac, valid_from, recorded_at) VALUES (?, ?, ?, ?)
                              RETURNING id" mac target from now]
                         as-maps)
      :id))

(defn close!
  "Undo the open merge of `mac` from `at` on (epoch seconds; nil, or a time
  before its start, undoes it whole): its interval ends there. Refuses, with
  ex-info `:merge/none`, when `mac` has no open merge. Returns the merge
  closed, as `all` gives it."
  [tx mac at]
  (let [open (jdbc/execute-one! tx ["SELECT id, valid_from FROM device_merge WHERE mac = ? AND valid_to IS NULL" mac]
                                as-maps)]
    (when-not open
      (throw (ex-info "The device has no open merge" {:type :merge/none :mac mac})))
    (jdbc/execute! tx ["UPDATE device_merge SET valid_to = ? WHERE id = ?"
                       (max (:valid_from open) (or at (:valid_from open))) (:id open)])
    (first (filter #(= (:id open) (:id %)) (all tx)))))

;; ---------------------------------------------------------------------------
;; SQL: the device of a row
;; ---------------------------------------------------------------------------

(defn- when-clause
  "[sql params] of the condition that interval `i` covers part of the row at
  `time`: {:t expr :len seconds} (a span of `len` from epoch second `t`;
  `len` 0 for an instant) or {:day expr} (a local day, ISO date)."
  [col {:keys [t len day]} {:keys [mac from to from-day to-day]}]
  (if day
    [(str col " = ? AND " day " >= ?" (when to-day (str " AND " day " <= ?")))
     (cond-> [mac from-day] to-day (conj to-day))]
    [(str col " = ? AND " t (if (pos? len) " > ?" " >= ?") (when to (str " AND " t " < ?")))
     (cond-> [mac (- from len)] to (conj to))]))

(defn device-sql
  "[sql params]: an SQL expression for the device the row at `time` (see
  `when-clause`) of device column `col` is, by `intervals`: `col` itself
  without merges. Pure."
  [intervals col time]
  (if (empty? intervals)
    [col []]
    (let [cs (map (fn [i] (let [[w ps] (when-clause col time i)] [(str "WHEN " w " THEN ?") (conj ps (:device i))]))
                  intervals)]
      [(str "CASE " (str/join " " (map first cs)) " ELSE " col " END")
       (into [] (mapcat second) cs)])))

(defn match-sql
  "[sql params]: the condition that the row at `time` of device column `col`
  is the device `target`, by `intervals`. `target` is {:value mac} or {:col
  expr} (a correlated column). Reads `col`'s index: the MACs that can be the
  target are listed. Pure."
  [intervals col time {:keys [value] tcol :col}]
  (let [[t tps] (if tcol [tcol []] ["?" [value]])
        macs    (vec (if tcol
                       (into (sorted-set) (map :mac) intervals)
                       (device-merges/members intervals value)))]
    (if (or (empty? intervals) (and value (not ((device-merges/involved intervals) value))))
      [(str col " = " t) tps]
      (let [[d dps] (device-sql intervals col time)]
        [(str col " IN (" (str/join "," (cons t (repeat (count macs) "?"))) ") AND " d " = " t)
         (vec (concat tps macs dps tps))]))))

(defn macs-of
  "`devices` and every MAC whose rows may be one of them, for a read by MAC
  that `device-sql` then groups. Pure."
  [intervals devices]
  (into (set devices) (mapcat #(device-merges/members intervals %)) devices))

(s/def ::t string?)
(s/def ::len nat-int?)
(s/def ::day string?)
(s/def ::time (s/or :span (s/keys :req-un [::t ::len]) :day (s/keys :req-un [::day])))
(s/def ::sql (s/tuple string? (s/coll-of any?)))
(s/def ::value string?)
(s/def ::col string?)

(s/fdef device-sql
  :args (s/cat :intervals :whiterose.device-merges/intervals :col string? :time ::time)
  :ret  ::sql)

(s/fdef match-sql
  :args (s/cat :intervals :whiterose.device-merges/intervals :col string? :time ::time
               :target (s/or :value (s/keys :req-un [::value]) :col (s/keys :req-un [::col])))
  :ret  ::sql)

(s/fdef macs-of
  :args (s/cat :intervals :whiterose.device-merges/intervals :devices (s/coll-of string?))
  :ret  set?)
