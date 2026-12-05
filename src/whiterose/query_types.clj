(ns whiterose.query-types
  "Which lookups a view counts, by query type: all of them, or names only,
  with PTR lookups hidden (`?qtype=-PTR`).

  A PTR lookup asks for the name of an address (`*.in-addr.arpa`,
  `*.ip6.arpa`), as reverse lookups and DNS service discovery
  (`lb._dns-sd._udp.…`) do. They are real lookups but say little about what
  a device is doing, and one laptop can make thousands. PTR lookups are
  counted apart (migration 008) beside the counts kept forever, so hiding
  them costs a subtraction, never a read of the raw log. Other types are not
  split: an HTTPS or SVCB lookup is of the same name as the A or AAAA lookup
  beside it, so hiding it changes the bars' height, not what a device
  reaches, and a split of every type would double the counts kept forever.

  PTR lookups are told apart from when their counts begin
  (`ptr-counted-from` in ingest_state): lookups pruned from the raw log
  before the upgrade cannot be. Under the filter, periods before then are
  left out (hatched on the traces), never shown with their PTR lookups in.

  A filter, as reads take it (`whiterose.store.lookups`), is nil (every
  lookup) or {:kind :since :since-day}: `:kind` :names (PTR lookups left
  out) or :ptr (the PTR lookups only, to say how many are hidden);
  `:since` (epoch seconds, a local midnight) and `:since-day` (its ISO date)
  when counts before it cannot be told apart. Pure."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str])
  (:import (java.time Instant LocalDate ZoneId)))

(def presets
  "The query-type presets, in the order of their controls: `:id` is the
  view's `:qtype`."
  [{:id nil :label "All lookups" :title "Count every lookup, PTR lookups included"}
   {:id    :names
    :label "Names only"
    :title "Hide PTR lookups: reverse lookups (address to name) and service discovery"}])

(defn parse
  "The `:qtype` of a `qtype` parameter: :names for `-PTR` (any case), else
  nil (every lookup)."
  [s]
  (when (and (string? s) (= "-PTR" (str/upper-case (str/trim s))))
    :names))

(defn param
  "The `qtype` parameter of `:qtype` `qtype`, nil for every lookup."
  [qtype]
  (case qtype :names "-PTR" nil))

(defn counted-from
  "When PTR lookups are told apart from, in `zone`: the first local midnight
  at or after `ptr-from` (ingest_state `ptr-counted-from`, epoch seconds),
  so a whole day's counts are always on one side; nil when they are from the
  start (`ptr-from` nil or not positive)."
  [^ZoneId zone ptr-from]
  (when (and ptr-from (pos? ptr-from))
    (let [d     (LocalDate/ofInstant (Instant/ofEpochSecond (long ptr-from)) zone)
          start #(.toEpochSecond (.atStartOfDay ^LocalDate % zone))]
      (if (< (start d) ptr-from) (start (.plusDays d 1)) (start d)))))

(defn lookup-filter
  "The filter reads take for view `:qtype` `qtype` (nil: every lookup) in
  `zone`, PTR lookups being told apart from `since` (`counted-from`)."
  [^ZoneId zone qtype since]
  (when qtype
    {:kind      qtype
     :since     since
     :since-day (some-> since (#(str (LocalDate/ofInstant (Instant/ofEpochSecond (long %)) zone))))}))

(defn hidden-filter
  "The filter that reads what `filter` hides: the PTR lookups, from the same
  time on."
  [filter]
  (assoc filter :kind :ptr))

(s/def ::kind #{:names :ptr})
(s/def ::since (s/nilable int?))
(s/def ::since-day (s/nilable string?))
(s/def ::filter (s/nilable (s/keys :req-un [::kind ::since ::since-day])))
(s/def ::qtype (s/nilable #{:names}))

(s/fdef parse
  :args (s/cat :s any?)
  :ret  ::qtype)

(s/fdef param
  :args (s/cat :qtype ::qtype)
  :ret  (s/nilable string?))

(s/fdef counted-from
  :args (s/cat :zone #(instance? ZoneId %) :ptr-from (s/nilable number?))
  :ret  (s/nilable int?))

(s/fdef lookup-filter
  :args (s/cat :zone #(instance? ZoneId %) :qtype ::qtype :since (s/nilable int?))
  :ret  ::filter)

(s/fdef hidden-filter
  :args (s/cat :filter (s/keys :req-un [::kind]))
  :ret  ::filter)
