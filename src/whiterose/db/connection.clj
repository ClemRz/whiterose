(ns whiterose.db.connection
  "The SQLite datasource. One file, WAL mode, so the web handlers read while
  the ingest writes."
  (:require [clojure.java.io :as io]
            [next.jdbc :as jdbc])
  (:import (org.sqlite SQLiteConfig SQLiteConfig$JournalMode SQLiteConfig$SynchronousMode
                       SQLiteDataSource)))

(defn datasource
  "A datasource for the SQLite file at `path`, creating its parent directory.
  Every connection has WAL, NORMAL sync (safe with WAL; an SD card thanks you),
  a 10 s busy timeout and foreign keys on."
  [path]
  (some-> (io/file path) .getAbsoluteFile .getParentFile .mkdirs)
  (let [config (doto (SQLiteConfig.)
                 (.setJournalMode SQLiteConfig$JournalMode/WAL)
                 (.setSynchronous SQLiteConfig$SynchronousMode/NORMAL)
                 (.setBusyTimeout 10000)
                 (.enforceForeignKeys true))]
    (doto (SQLiteDataSource. config)
      (.setUrl (str "jdbc:sqlite:" path)))))

(defn with-tx*
  "Call `f` with a connection in one transaction on `ds`."
  [ds f]
  (jdbc/with-transaction [tx ds]
    (f tx)))
