(ns whiterose.db.migrations
  "Applies the SQL files under `resources/migrations/` in order, once each.

  A migration is `NNN-description.sql`. The applied versions are recorded in
  `schema_migration`; a file is never edited once released, a change is a new
  file. A migration may also name a function (`:then`) that completes it in
  the same transaction, for what SQL alone cannot do (local days need the
  configured time zone)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.retries :as retries]))

(def migrations
  "The known migrations as [{:version n :name s :resource path :then f}], in
  order, `:then` (optional) called with the transaction and the zone after
  the file. Listed here rather than scanned, so the list works the same from
  a jar."
  [{:version 1 :name "initial" :resource "migrations/001-initial.sql"}
   {:version 2 :name "device-attr" :resource "migrations/002-device-attr.sql"}
   {:version 3 :name "trackerdb" :resource "migrations/003-trackerdb.sql"}
   {:version 4 :name "user-leases" :resource "migrations/004-user-leases.sql"}
   {:version 5 :name "first-seen" :resource "migrations/005-first-seen.sql"}
   {:version 6 :name "hour-count" :resource "migrations/006-hour-count.sql"}
   {:version 7 :name "device-merge" :resource "migrations/007-device-merge.sql"}
   {:version 8 :name "ptr-count" :resource "migrations/008-ptr-count.sql" :then lookups/backfill-ptr-days!}
   {:version 9 :name "retry-count" :resource "migrations/009-retry-count.sql" :then retries/backfill-retries!}])

(defn split-statements
  "The SQL statements in `sql`: split on `;` at line ends, `--` comment lines
  dropped. The migrations use no `;` inside strings or triggers."
  [sql]
  (->> (str/split-lines sql)
       (remove #(str/starts-with? (str/trim %) "--"))
       (map #(str/replace % #"\s+--.*$" ""))
       (str/join "\n")
       (#(str/split % #";\s*(\n|$)"))
       (map str/trim)
       (remove str/blank?)))

(defn applied-versions
  [ds]
  (jdbc/execute! ds ["CREATE TABLE IF NOT EXISTS schema_migration (
                        version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)"])
  (->> (jdbc/execute! ds ["SELECT version FROM schema_migration"]
                      {:builder-fn rs/as-unqualified-maps})
       (into #{} (map :version))))

(defn migrate!
  "Apply every pending migration to `ds`, each in its own transaction, local
  days being those of `zone` (the configured time zone). Returns the
  versions applied."
  [ds zone]
  (let [done (applied-versions ds)]
    (->> migrations
         (remove (comp done :version))
         (mapv (fn [{:keys [version name resource then]}]
                 (jdbc/with-transaction [tx ds]
                   (doseq [stmt (split-statements (slurp (io/resource resource)))]
                     (jdbc/execute! tx [stmt]))
                   (when then (then tx zone))
                   (jdbc/execute! tx ["INSERT INTO schema_migration (version, name, applied_at)
                                       VALUES (?, ?, datetime('now'))" version name]))
                 (log/info "Applied migration" version name)
                 version)))))
