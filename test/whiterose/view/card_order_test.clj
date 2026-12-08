(ns whiterose.view.card-order-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.view.card-order :as card-order]))

(deftest the-sort-parameter
  (is (= :name (card-order/parse "name")))
  (is (= :address (card-order/parse " Address ")) "any case, trimmed")
  (testing "anything else is busiest first"
    (doseq [s [nil "" "busiest" "ip" "name,address" 3]]
      (is (nil? (card-order/parse s)) (pr-str s))))
  (is (= "name" (card-order/param :name)))
  (is (= "address" (card-order/param :address)))
  (is (nil? (card-order/param nil))))

(deftest addresses-compare-as-numbers
  (is (= [4 [192 168 68 9]] (card-order/address-key "192.168.68.9")))
  (is (neg? (compare (card-order/address-key "192.168.68.9") (card-order/address-key "192.168.68.10")))
      ".9 before .10")
  (is (neg? (compare (card-order/address-key "192.168.68.250") (card-order/address-key "fe80::1")))
      "IPv4 before IPv6")
  (is (= [6 (into [0xfe 0x80] (concat (repeat 13 0) [1]))] (card-order/address-key "fe80::1%en0"))
      "a zone is dropped")
  (testing "not an address"
    (doseq [s [nil "" "192.168.68.256" "192.168.68" "router.local" "::g" 7]]
      (is (nil? (card-order/address-key s)) (pr-str s)))))

(deftest names-fold-case-and-accents
  (is (= "eloise ipad" (card-order/name-key "Éloïse iPad"))))

(def ^:private cards
  "Busiest first, as `whiterose.device.series/series` gives them."
  [{:key "aa:00:00:00:00:03" :name "Apple, Inc. ·00:03" :named? false :ips ["192.168.68.10"]}
   {:key "aa:00:00:00:00:01" :name "zoe's phone" :named? true :ips ["192.168.68.200" "192.168.68.9"]}
   {:key "ip:192.168.68.50" :name "Unknown device (192.168.68.50)" :named? false :ips []}
   {:key "aa:00:00:00:00:02" :name "Éloïse iPad" :named? true}
   {:key "aa:00:00:00:00:04" :name "Kitchen" :named? true :ips ["192.168.68.10"]}])

(defn- keys-in [sort] (mapv :key (card-order/arrange sort cards)))

(deftest busiest-first-keeps-the-series-order
  (is (= (mapv :key cards) (keys-in nil))))

(deftest by-name-named-devices-first-then-unnamed-by-mac
  (is (= ["aa:00:00:00:00:02"          ; Éloïse iPad
          "aa:00:00:00:00:04"          ; Kitchen
          "aa:00:00:00:00:01"          ; zoe's phone: case ignored
          "aa:00:00:00:00:03"          ; unnamed, by MAC
          "ip:192.168.68.50"]
         (keys-in :name))))

(deftest by-address-the-lowest-ip-decides-and-no-ip-goes-last
  (is (= ["aa:00:00:00:00:01"          ; .9, its lowest
          "aa:00:00:00:00:04"          ; .10, named before the unnamed one
          "aa:00:00:00:00:03"          ; .10
          "aa:00:00:00:00:02"          ; no IP: named first
          "ip:192.168.68.50"]          ; no IP in the window
         (keys-in :address))))
