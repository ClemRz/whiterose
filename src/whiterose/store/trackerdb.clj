(ns whiterose.store.trackerdb
  "Ghostery's TrackerDB in SQLite: import a release, look a domain up."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(def min-domains
  "An import with fewer domains is refused: a broken download must not
  replace good data."
  1000)

(defn- text [v] (when (string? v) (not-empty (str/trim v))))

(defn rows
  "The table rows of a parsed `trackerdb.json` (keys as strings), entries that
  are not well formed left out. Pure."
  [db]
  (let [entries (fn [k] (filter (comp map? val) (get db k)))]
    {:categories (for [[id c] (entries "categories") :let [n (text (get c "name"))] :when n]
                   [id n (text (get c "description"))])
     :orgs       (for [[id o] (entries "organizations") :let [n (text (get o "name"))] :when n]
                   [id n (text (get o "description")) (text (get o "website_url")) (text (get o "country"))])
     :patterns   (for [[id p] (entries "patterns") :let [n (text (get p "name"))] :when n]
                   [id n (text (get p "category")) (text (get p "organization")) (text (get p "website_url"))])
     :domains    (for [[d p] (get db "domains") :when (and (text d) (text p))]
                   [(str/lower-case d) p])}))

(defn import!
  "Replace the stored TrackerDB with parsed `db`, in one transaction. Returns
  the number of domains, or throws when there are too few."
  [ds db source-url now]
  (let [{:keys [categories orgs patterns domains]} (rows db)
        n (count domains)]
    (when (< n min-domains)
      (throw (ex-info (str "TrackerDB has only " n " domains; not imported") {:type :trackerdb/invalid})))
    (jdbc/with-transaction [tx ds]
      (doseq [t ["tracker_domain" "tracker_pattern" "tracker_org" "tracker_category"]]
        (jdbc/execute! tx [(str "DELETE FROM " t)]))
      (doseq [[sql rs] [["INSERT INTO tracker_category (id, name, description) VALUES (?, ?, ?)" categories]
                        ["INSERT INTO tracker_org (id, name, description, website_url, country) VALUES (?, ?, ?, ?, ?)" orgs]
                        ["INSERT INTO tracker_pattern (id, name, category, organization, website_url) VALUES (?, ?, ?, ?, ?)" patterns]
                        ["INSERT OR IGNORE INTO tracker_domain (domain, pattern) VALUES (?, ?)" domains]]
              :when (seq rs)]
        (jdbc/execute-batch! tx sql (vec rs) {}))
      (jdbc/execute! tx ["INSERT INTO tracker_import (id, source_url, imported_at, domains) VALUES (1, ?, ?, ?)
                          ON CONFLICT (id) DO UPDATE SET source_url = excluded.source_url,
                            imported_at = excluded.imported_at, domains = excluded.domains"
                         source-url now n]))
    n))

(defn import-info
  "{:source_url :imported_at :domains} of the loaded TrackerDB, or nil."
  [ds]
  (jdbc/execute-one! ds ["SELECT source_url, imported_at, domains FROM tracker_import WHERE id = 1"] as-maps))

(defn suffixes
  "`domain` and each parent of it, longest first, down to two labels:
  a.b.example.com, b.example.com, example.com. Pure."
  [domain]
  (let [labels (str/split domain #"\.")]
    (map #(str/join "." (drop % labels)) (range 0 (max 1 (dec (count labels)))))))

(defn lookup
  "What TrackerDB says about `domain` (or the closest parent it lists):
  {:matched :service :service-url :category :category-description
   :company-id :company :company-description :company-url :country}, or nil."
  [ds domain]
  (let [candidates (suffixes (str/lower-case domain))]
    (when-let [{:keys [domain pattern]}
               (jdbc/execute-one! ds (into [(str "SELECT domain, pattern FROM tracker_domain WHERE domain IN ("
                                                 (str/join "," (repeat (count candidates) "?"))
                                                 ") ORDER BY length(domain) DESC LIMIT 1")]
                                           candidates)
                                  as-maps)]
      (when-let [r (jdbc/execute-one! ds ["SELECT p.name AS service, p.website_url AS service_url,
                                                  c.name AS category, c.description AS category_description,
                                                  o.id AS company_id, o.name AS company, o.description AS company_description,
                                                  o.website_url AS company_url, o.country
                                           FROM tracker_pattern p
                                           LEFT JOIN tracker_category c ON c.id = p.category
                                           LEFT JOIN tracker_org o ON o.id = p.organization
                                           WHERE p.id = ?" pattern]
                                      as-maps)]
        (into {:matched domain}
              (comp (remove (comp nil? val))
                    (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])))
              r)))))
