(ns whiterose.domain.summary
  "The domains a device looked up, as its panel lists them: blocked and
  allowed apart, busiest first, each list cut to a limit while its totals
  cover every domain; and what each domain and company counts, for the
  first sightings. Made from the rows of `whiterose.store.counts/domain-rows`.
  Pure."
  (:require [clojure.spec.alpha :as s]))

(defn summarize
  "Rows {:domain :verdict :n :company} (a domain may repeat; `:company`
  optional) as {:blocked {:domains [{:domain :count :company}] :count n
  :requests n} :allowed {...}}: each list busiest first (ties by name) and
  cut to `limit` (nil: every domain), a domain's `:company` only when it has
  one; `:count` and `:requests` cover every domain, listed or not. Other
  verdicts are left out."
  [rows limit]
  (let [companies (into {} (keep (fn [{:keys [domain company]}] (when company [domain company]))) rows)
        by        (->> rows
                       (reduce (fn [acc {:keys [domain verdict n]}] (update acc [verdict domain] (fnil + 0) n)) {})
                       (group-by (comp first key)))]
    (into {}
          (map (fn [k]
                 (let [rs (->> (get by (name k))
                               (keep (fn [[[_ domain] n]]
                                       (when (pos? n)
                                         (cond-> {:domain domain :count n}
                                           (companies domain) (assoc :company (companies domain))))))
                               (sort-by (juxt (comp - :count) :domain)))]
                   [k {:domains  (if limit (into [] (take limit) rs) (vec rs))
                       :count    (count rs)
                       :requests (reduce + 0 (map :count rs))}])))
          [:blocked :allowed])))

(defn totals
  "What `rows` (as `summarize` takes them) count, allowed and blocked
  together: {:domains {domain n} :companies {company n}}, a company counting
  the lookups of all its domains. Other verdicts are left out."
  [rows]
  (reduce (fn [acc {:keys [domain verdict n company]}]
            (if (and (#{"allowed" "blocked"} verdict) (pos? n))
              (cond-> (update-in acc [:domains domain] (fnil + 0) n)
                company (update-in [:companies company] (fnil + 0) n))
              acc))
          {:domains {} :companies {}}
          rows))

(defn count-firsts
  "First sightings `firsts` (`whiterose.signal.first-seen/for-device`) with
  each domain's and company's `:count` in `totals` (`totals`), 0 when it
  counts none there."
  [firsts {:keys [domains companies]}]
  (-> firsts
      (update :domains (partial mapv #(assoc % :count (get domains (:domain %) 0))))
      (update :companies (partial mapv #(assoc % :count (get companies (:company %) 0))))))

(s/def ::domain string?)
(s/def ::verdict string?)
(s/def ::n number?)
(s/def ::count nat-int?)
(s/def ::requests number?)
(s/def ::company (s/nilable string?))   ; a row's may be nil, a listed domain's is left out then
(s/def ::domains (s/coll-of (s/keys :req-un [::domain ::count] :opt-un [::company]) :kind vector?))
(s/def ::list (s/keys :req-un [::domains ::count ::requests]))
(s/def ::blocked ::list)
(s/def ::allowed ::list)

(s/def ::row (s/keys :req-un [::domain ::verdict ::n]))

(s/fdef summarize
  :args (s/cat :rows (s/coll-of ::row) :limit (s/nilable nat-int?))
  :ret  (s/keys :req-un [::blocked ::allowed]))

(s/fdef totals
  :args (s/cat :rows (s/coll-of ::row))
  :ret  (s/map-of #{:domains :companies} (s/map-of string? number?)))

(s/fdef count-firsts
  :args (s/cat :firsts (s/map-of #{:domains :companies :device :records-began?} any?)
               :totals (s/map-of #{:domains :companies} (s/map-of string? number?)))
  :ret  map?)
