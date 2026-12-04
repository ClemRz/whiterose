(ns whiterose.store.ingest-state
  "Ingest progress, kept in the database so a restart resumes where it was,
  and whether the last run reached each source (`whiterose.source-status`)."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- get-text
  [ds k]
  (some-> (jdbc/execute-one! ds ["SELECT value FROM ingest_state WHERE key = ?" (name k)]
                             {:builder-fn rs/as-unqualified-lower-maps})
          :value))

(defn get-number
  "The number stored under `k` (a keyword), or nil."
  [ds k]
  (some-> (get-text ds k) parse-double))

(defn put!
  [ds k v]
  (jdbc/execute! ds ["INSERT INTO ingest_state (key, value) VALUES (?, ?)
                      ON CONFLICT (key) DO UPDATE SET value = excluded.value"
                     (name k) (str v)]))

(defn- source-key [source field]
  (keyword (str (name source) "-" field)))

(defn record-source!
  "Record that the run at `at` tried to reach `source` (:pihole or :deco)
  with `outcome` (\"ok\", \"failed\" or \"not-configured\") and, on a
  failure, error kind `error`. A success also moves the last-success time."
  [ds source {:keys [at outcome error]}]
  (jdbc/with-transaction [tx ds]
    (put! tx (source-key source "attempt-at") at)
    (put! tx (source-key source "outcome") outcome)
    (put! tx (source-key source "error") (or error ""))
    (when (= "ok" outcome) (put! tx (source-key source "ok-at") at))))

(defn source-record
  "What the runs recorded about `source`: {:outcome :attempt-at :ok-at
  :error}, or nil before the first attempt."
  [ds source]
  (when-let [outcome (get-text ds (source-key source "outcome"))]
    {:outcome    outcome
     :attempt-at (get-number ds (source-key source "attempt-at"))
     :ok-at      (get-number ds (source-key source "ok-at"))
     :error      (not-empty (get-text ds (source-key source "error")))}))
