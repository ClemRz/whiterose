(ns whiterose.store.devices-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.store.devices :as devices]
            [whiterose.test-db :refer [*ds* with-db]]))

(use-fixtures :each with-db)

(def mac "56:6c:6d:07:fb:fa")

(deftest names-are-intervals-and-user-names-win
  (devices/seen! *ds* {:mac mac :vendor nil :at 100})
  (is (= :named     (devices/named! *ds* {:mac mac :name "iPhone" :source :deco :at 100})))
  (is (= :unchanged (devices/named! *ds* {:mac mac :name "iPhone" :source :deco :at 200})))
  (is (= :renamed   (devices/named! *ds* {:mac mac :name "Elias' iPhone" :source :user :at 300})))
  (is (= :unchanged (devices/named! *ds* {:mac mac :name "iPhone" :source :deco :at 400}))
      "the Deco does not overwrite a name the user chose")
  (is (= {mac {:name "Elias' iPhone" :vendor nil}} (devices/labels *ds* [mac] nil)))
  (is (= {mac {:name "iPhone" :vendor nil}} (devices/labels *ds* [mac] 150)) "the name as of a past moment")
  (is (= 2 (:n (jdbc/execute-one! *ds* ["SELECT COUNT(*) AS n FROM device_name WHERE mac = ?" mac])))))

(deftest vendor-is-kept-when-a-later-sighting-has-none
  (devices/seen! *ds* {:mac mac :vendor "Apple, Inc." :at 100})
  (devices/seen! *ds* {:mac mac :vendor nil :at 200})
  (is (= "Apple, Inc." (get-in (devices/labels *ds* [mac] nil) [mac :vendor]))))
