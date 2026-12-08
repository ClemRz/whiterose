(ns whiterose.store.sql-test
  (:require [clojure.test :refer [deftest is]]
            [next.jdbc :as jdbc]
            [whiterose.store.sql :as sql]
            [whiterose.test-db :refer [*ds* with-db]]))

(deftest placeholders-list-parameters
  (is (= "?" (sql/placeholders 1)))
  (is (= "?,?,?" (sql/placeholders 3)))
  (is (= "" (sql/placeholders 0))))

(deftest value-rows-list-rows-of-parameters
  (is (= "(?)" (sql/value-rows 1 1)))
  (is (= "(?),(?)" (sql/value-rows 2 1)))
  (is (= "(?, ?, ?),(?, ?, ?)" (sql/value-rows 2 3))))

(deftest rows-read-as-plain-maps
  (with-db
    (fn []
      (is (= {:one 1 :two "b"}
             (jdbc/execute-one! *ds* ["SELECT 1 AS ONE, 'b' AS Two"] sql/as-maps))))))
