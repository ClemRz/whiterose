(ns whiterose.store.device-attrs-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.test-db :refer [*ds* with-db]]))

(use-fixtures :each with-db)

(def mac "60:ab:14:a1:8c:01")

(defn- observe [attr value at] (attrs/observe! *ds* {:mac mac :attr attr :value value :at at}))

(deftest values-are-intervals
  (is (= :opened (observe :deco "Office" 100)))
  (is (= :extended (observe :deco "Office" 200)))
  (is (= :replaced (observe :deco "Library" 300)) "roaming to another unit")
  (is (= {:deco {:value "Library" :last-seen 300.0}} (get (attrs/current *ds* [mac]) mac)))
  (is (= [{:value "Office" :valid_from 100.0 :last_seen 200.0 :valid_to 300.0}
          {:value "Library" :valid_from 300.0 :last_seen 300.0 :valid_to nil}]
         (jdbc/execute! *ds* ["SELECT value, valid_from, last_seen, valid_to FROM device_attr ORDER BY valid_from"]
                        {:builder-fn rs/as-unqualified-lower-maps}))))

(deftest an-unset-value-closes-the-interval
  (is (= :none (observe :group nil 100)))
  (observe :group "616891162" 200)
  (is (= :closed (observe :group nil 300)) "the device left its group")
  (is (= {} (attrs/current *ds* [mac]))))
