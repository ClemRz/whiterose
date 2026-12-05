(ns whiterose.db.migrations-test
  (:require [clojure.test :refer [deftest is]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.db.connection :as connection]
            [whiterose.db.migrations :as migrations])
  (:import (java.io File)))

(defn- blank-ds []
  (let [f (File/createTempFile "whiterose-migrations" ".db")]
    (.deleteOnExit f)
    (connection/datasource (.getPath f))))

(deftest the-hourly-rollup-is-backfilled-from-the-minutes
  (let [ds (blank-ds)]
    (with-redefs [migrations/migrations (vec (take 5 migrations/migrations))]
      (is (= [1 2 3 4 5] (migrations/migrate! ds))))
    (jdbc/execute! ds ["INSERT INTO minute_count (device, minute, allowed, blocked, other)
                        VALUES ('a', 0, 1, 2, 0), ('a', 59, 3, 0, 1), ('a', 60, 1, 0, 0), ('b', 61, 0, 0, 4)"])
    (is (= [6 7] (migrations/migrate! ds)))
    (is (= [{:device "a" :hour 0 :allowed 4 :blocked 2 :other 1}
            {:device "a" :hour 1 :allowed 1 :blocked 0 :other 0}
            {:device "b" :hour 1 :allowed 0 :blocked 0 :other 4}]
           (jdbc/execute! ds ["SELECT device, hour, allowed, blocked, other FROM hour_count ORDER BY device, hour"]
                          {:builder-fn rs/as-unqualified-lower-maps})))
    (is (= [] (migrations/migrate! ds)) "applied once")))
