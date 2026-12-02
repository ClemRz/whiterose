(ns whiterose.store.ingest-state
  "Ingest progress, kept in the database so a restart resumes where it was."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn get-number
  "The number stored under `k` (a keyword), or nil."
  [ds k]
  (some-> (jdbc/execute-one! ds ["SELECT value FROM ingest_state WHERE key = ?" (name k)]
                             {:builder-fn rs/as-unqualified-lower-maps})
          :value
          parse-double))

(defn put!
  [ds k v]
  (jdbc/execute! ds ["INSERT INTO ingest_state (key, value) VALUES (?, ?)
                      ON CONFLICT (key) DO UPDATE SET value = excluded.value"
                     (name k) (str v)]))
