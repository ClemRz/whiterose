(ns whiterose.device.mac-test
  (:require [clojure.test :refer [deftest are]]
            [whiterose.device.mac :as mac]))

(deftest normalize
  (are [in out] (= out (mac/normalize in))
    "E4-5F-01-BA-67-41"  "e4:5f:01:ba:67:41"
    "e4:5f:01:ba:67:41"  "e4:5f:01:ba:67:41"
    " AA:BB:CC:DD:EE:FF " "aa:bb:cc:dd:ee:ff"
    "not a mac"          nil
    "e4:5f:01:ba:67"     nil
    nil                  nil))

(deftest randomized
  (are [m r] (= r (mac/randomized? m))
    "86:91:de:5a:d0:f5" true      ; 0x86: locally administered bit set
    "b2:27:2e:8d:ce:7a" true
    "06:f5:eb:0b:bb:04" true
    "e4:5f:01:ba:67:41" false     ; vendor-assigned
    "28:73:f6:53:3c:1d" false
    "junk"              false))
