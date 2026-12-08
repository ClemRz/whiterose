(ns whiterose.source.pihole.client-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.source.pihole.client :as client]))

(deftest host-ips-of-an-address-url-is-that-address
  (is (= #{"192.168.68.129"} (client/host-ips "http://192.168.68.129")))
  (is (= #{"192.168.68.129"} (client/host-ips "http://192.168.68.129:8080/admin"))))

(deftest host-ips-without-a-host-is-empty
  (is (= #{} (client/host-ips nil)))
  (is (= #{} (client/host-ips "not a url"))))
