(ns whiterose.source.pihole.lookup-test
  (:require [clojure.test :refer [deftest is are]]
            [whiterose.source.pihole.lookup :as lookup]))

(deftest verdicts
  (are [status v] (= v (lookup/verdict status))
    "GRAVITY"       :blocked
    "REGEX_CNAME"   :blocked
    "DENYLIST"      :blocked
    "FORWARDED"     :allowed
    "CACHE"         :allowed
    "CACHE_STALE"   :allowed
    "UNKNOWN"       :other
    "SOMETHING_NEW" :other
    nil             :other))

(deftest pihole-record-to-lookup
  (is (= {:id 72442888 :at 1.7962311109652815E9 :client-ip "192.168.68.123"
          :domain "dit.whatsapp.net" :qtype "A" :status "GRAVITY" :verdict :blocked}
         (lookup/->lookup {:id 72442888 :time 1796231110.9652815 :type "A" :status "GRAVITY"
                           :domain "dit.whatsapp.net" :client {:ip "192.168.68.123" :name "x"}}))))

(deftest malformed-records-are-skipped
  (is (nil? (lookup/->lookup {:time 1.0 :domain "a" :client {:ip "1.2.3.4"}})))
  (is (nil? (lookup/->lookup {:id 1 :domain "a" :client {:ip "1.2.3.4"}})))
  (is (nil? (lookup/->lookup {:id 1 :time 1.0 :client {:ip "1.2.3.4"}})))
  (is (nil? (lookup/->lookup {:id 1 :time 1.0 :domain "a" :client {}}))))

(deftest an-unresolved-lookup-has-no-verdict-yet
  (is (= :other (lookup/verdict "IN_PROGRESS")))
  (let [l (lookup/->lookup {:id 1 :time 1000.0 :domain "a" :status "IN_PROGRESS" :client {:ip "1.2.3.4"}})]
    (is (lookup/pending? l 1010 900) "young: its final status is still to come")
    (is (not (lookup/pending? l 1900 900)) "old: Pi-hole will not resolve it any more")
    (is (not (lookup/pending? (assoc l :status "FORWARDED") 1010 900)) "resolved")))
