(ns whiterose.web.pages-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.web.pages :as pages]))

(def ^:private device-url #'pages/device-url)

(deftest a-device-name-links-to-its-first-ipv4-address
  (is (= "http://192.168.68.102/" (device-url ["192.168.68.102" "192.168.68.110"])))
  (is (= "http://192.168.68.102/" (device-url ["fe80::1" "192.168.68.102"])) "IPv4 before IPv6")
  (is (= "http://[fe80::1]/" (device-url ["fe80::1"])) "an IPv6 address in brackets")
  (is (nil? (device-url [])) "no link without an address"))
