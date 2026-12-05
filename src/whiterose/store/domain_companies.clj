(ns whiterose.store.domain-companies
  "Which TrackerDB company each stored domain belongs to (`domain_company`),
  so that whether a device reached a company before is a query.

  Reference data, like TrackerDB itself: rebuilt whole when another TrackerDB
  release is imported, extended with the domains stored since the last
  refresh. Domain ids only grow (domains are never deleted), so the domains
  not mapped yet are those above the last id mapped."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.merges :as merges]
            [whiterose.store.trackerdb :as trackerdb]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private chunk-size 2000)

(defn company-of
  "The company of `domain` in `companies` ({tracker-domain company-or-nil}):
  that of the closest listed parent, as `whiterose.store.trackerdb/lookup`
  matches, or nil (not listed, or listed with no company). Pure."
  [companies domain]
  (some->> (trackerdb/suffixes (str/lower-case domain))
           (some #(when (contains? companies %) [(get companies %)]))
           first))

(defn- tracker-companies
  [tx]
  (->> (jdbc/execute! tx ["SELECT td.domain, p.organization FROM tracker_domain td
                           LEFT JOIN tracker_pattern p ON p.id = td.pattern"]
                      as-maps)
       (into {} (map (juxt :domain :organization)))))

(defn refresh!
  "Map the domains stored since the last refresh to their company, or every
  domain again when the loaded TrackerDB is not the one last mapped from.
  Returns the number of domains read, nil when no TrackerDB is loaded."
  [ds]
  (when-let [imported (:imported_at (trackerdb/import-info ds))]
    (jdbc/with-transaction [tx ds]
      (let [stale?    (not= (double imported) (state/get-number tx :domain-companies-of))
            through   (if stale? 0 (long (or (state/get-number tx :domain-companies-through) 0)))
            companies (delay (tracker-companies tx))]
        (when stale?
          (jdbc/execute! tx ["DELETE FROM domain_company"]))
        (loop [after through read 0]
          (let [rows (jdbc/execute! tx ["SELECT id, name FROM domain WHERE id > ? ORDER BY id LIMIT ?"
                                        after chunk-size]
                                    as-maps)]
            (if (empty? rows)
              (do (state/put! tx :domain-companies-of (double imported))
                  (state/put! tx :domain-companies-through after)
                  read)
              (let [mapped (keep (fn [{:keys [id name]}]
                                   (when-let [c (company-of @companies name)] [id c]))
                                 rows)]
                (when (seq mapped)
                  (jdbc/execute-batch! tx "INSERT OR REPLACE INTO domain_company (domain_id, company) VALUES (?, ?)"
                                       (vec mapped) {}))
                (recur (:id (peek rows)) (+ read (count rows)))))))))))

(defn- placeholders [n] (str/join "," (repeat n "?")))

(defn reached-before
  "The [device company] of `pairs` where the device looked up a domain of
  the company on a day before `day` (an ISO date), from the counts kept
  forever: #{[device company]}. A merged device's MACs are one device
  (`intervals`, `whiterose.store.merges`)."
  ([ds pairs day] (reached-before ds pairs day []))
  ([ds pairs day intervals]
   (let [[m mps] (merges/match-sql intervals "e.device" {:day "e.day"} {:col "c.device"})]
     (->> (partition-all 400 (set pairs))
          (mapcat (fn [chunk]
                    (jdbc/execute! ds (into [(str "WITH c (device, company) AS (VALUES "
                                                  (str/join "," (repeat (count chunk) "(?, ?)")) ")
                                                   SELECT c.device, c.company FROM c
                                                   WHERE EXISTS (
                                                     SELECT 1 FROM domain_company x
                                                     JOIN daily_domain_count e INDEXED BY daily_domain_count_device_domain
                                                       ON " m " AND e.domain_id = x.domain_id
                                                     WHERE x.company = c.company AND e.day < ?)")]
                                            (concat (apply concat chunk) mps [day]))
                                   as-maps)))
          (into #{} (map (juxt :device :company)))))))

(defn names
  "{company-id name} for `companies`, from TrackerDB; unknown ids left out."
  [ds companies]
  (if (empty? companies)
    {}
    (->> (partition-all 400 (set companies))
         (mapcat #(jdbc/execute! ds (into [(str "SELECT id, name FROM tracker_org WHERE id IN ("
                                                (placeholders (count %)) ")")]
                                          %)
                                 as-maps))
         (into {} (map (juxt :id :name))))))

(s/fdef company-of
  :args (s/cat :companies map? :domain string?)
  :ret  (s/nilable string?))
