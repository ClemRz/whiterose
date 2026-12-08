(ns whiterose.test-db
  "A fresh, migrated SQLite database per test."
  (:require [whiterose.db.connection :as connection]
            [whiterose.db.migrations :as migrations])
  (:import (java.io File)
           (java.time ZoneId)))

(def ^:dynamic *ds* nil)

(defn fresh-ds
  []
  (let [f (File/createTempFile "whiterose-test" ".db")]
    (.deleteOnExit f)
    (doto (connection/datasource (.getPath f))
      (migrations/migrate! (ZoneId/of "UTC")))))

(defn with-db
  "Fixture binding `*ds*` to a fresh database."
  [t]
  (binding [*ds* (fresh-ds)]
    (t)))

(defn rc
  "A read context (`whiterose.view.read-context`) on `*ds*`: UTC, no merges, no
  query-type filter and no records, but for the keys given (`:intervals`,
  `:qt`, `:records`, `:zone`, `:now`)."
  [& {:as keys}]
  (merge {:ds *ds* :zone (ZoneId/of "UTC") :now 0 :intervals [] :qt nil :records {}} keys))
