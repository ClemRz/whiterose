(ns whiterose.domain.summary
  "The domains a device looked up, as its panel lists them: blocked and
  allowed apart, busiest first, each list cut to a limit while its totals
  cover every domain. Made from the rows of
  `whiterose.store.counts/domain-counts`. Pure."
  (:require [clojure.spec.alpha :as s]))

(defn summarize
  "Rows {:domain :verdict :n} (a domain may repeat) as {:blocked {:domains
  [{:domain :count}] :count n :requests n} :allowed {...}}: each list
  busiest first (ties by name) and cut to `limit`; `:count` and `:requests`
  cover every domain, listed or not. Other verdicts are left out."
  [rows limit]
  (let [by (->> rows
                (reduce (fn [acc {:keys [domain verdict n]}] (update acc [verdict domain] (fnil + 0) n)) {})
                (group-by (comp first key)))]
    (into {}
          (map (fn [k]
                 (let [rs (->> (get by (name k))
                               (keep (fn [[[_ domain] n]] (when (pos? n) {:domain domain :count n})))
                               (sort-by (juxt (comp - :count) :domain)))]
                   [k {:domains  (into [] (take limit) rs)
                       :count    (count rs)
                       :requests (reduce + 0 (map :count rs))}])))
          [:blocked :allowed])))

(s/def ::domain string?)
(s/def ::verdict string?)
(s/def ::n number?)
(s/def ::count nat-int?)
(s/def ::requests number?)
(s/def ::domains (s/coll-of (s/keys :req-un [::domain ::count]) :kind vector?))
(s/def ::list (s/keys :req-un [::domains ::count ::requests]))
(s/def ::blocked ::list)
(s/def ::allowed ::list)

(s/fdef summarize
  :args (s/cat :rows (s/coll-of (s/keys :req-un [::domain ::verdict ::n])) :limit nat-int?)
  :ret  (s/keys :req-un [::blocked ::allowed]))
