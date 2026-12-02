(ns whiterose.store.leases-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.store.leases :as leases]
            [whiterose.test-db :refer [*ds* with-db]]))

(use-fixtures :each with-db)

(def ip "192.168.68.116")
(def elias "60:ab:14:a1:8c:01")
(def master "60:ab:14:a1:84:d9")

(defn- observe [mac source at]
  (leases/observe! *ds* {:ip ip :mac mac :source source :at at}))

(deftest an-ip-changing-hands-is-answered-for-any-moment
  (is (= :opened   (observe elias :deco 1000)))
  (is (= :extended (observe elias :deco 1300)))
  (is (= :replaced (observe master :deco 5000)))
  (testing "before any lease: unknown"
    (is (nil? (leases/owner-at *ds* ip 999))))
  (testing "while the first device held it"
    (is (= elias (leases/owner-at *ds* ip 1000)))
    (is (= elias (leases/owner-at *ds* ip 4999))))
  (testing "from the change on"
    (is (= master (leases/owner-at *ds* ip 5000)))
    (is (= master (leases/owner-at *ds* ip 9999999))))
  (is (= 1000.0 (leases/earliest-lease-start *ds* ip))))

(deftest pihole-cannot-override-a-recent-deco-lease
  (observe master :deco 5000)
  (testing "a stale Pi-hole neighbor entry is ignored within the Deco precedence window"
    (is (= :ignored (observe elias :pihole (+ 5000 60))))
    (is (= master (leases/owner-at *ds* ip 5100))))
  (testing "after the window, Pi-hole's view counts"
    (is (= :replaced (observe elias :pihole (+ 5000 leases/deco-precedence-seconds 1))))))

(deftest an-observation-older-than-the-open-lease-is-ignored
  (observe master :deco 5000)
  (is (= :ignored (observe elias :deco 4000)))
  (is (= master (leases/owner-at *ds* ip 5000))))
