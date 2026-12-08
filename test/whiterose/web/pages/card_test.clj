(ns whiterose.web.pages.card-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.web.pages.card :as card]))

(def ^:private device-url #'card/device-url)

(deftest a-device-name-links-to-its-first-ipv4-address
  (is (= "http://192.168.68.102/" (device-url ["192.168.68.102" "192.168.68.110"])))
  (is (= "http://192.168.68.102/" (device-url ["fe80::1" "192.168.68.102"])) "IPv4 before IPv6")
  (is (= "http://[fe80::1]/" (device-url ["fe80::1"])) "an IPv6 address in brackets")
  (is (nil? (device-url [])) "no link without an address"))

(defn- shares
  "The share bar's segments as [verdict x width floor?], rounded to 4 places."
  [device]
  (mapv (fn [{:keys [verdict x width floor?]}]
          [verdict (/ (Math/round (* 1e4 x)) 1e4) (/ (Math/round (* 1e4 width)) 1e4) floor?])
        (card/share-segments device)))

(deftest the-share-bar-splits-the-window-blocked-then-allowed-then-other
  (is (= [[:blocked 0.0 0.25 false] [:allowed 0.25 0.625 false] [:other 0.875 0.125 false]]
         (shares {:total 8 :blocked 2 :allowed 5 :other 1}))))

(deftest the-share-bar-leaves-out-a-verdict-with-no-lookup
  (is (= [[:allowed 0.0 1.0 false]] (shares {:total 40 :blocked 0 :allowed 40 :other 0}))
      "only allowed: one solid allowed segment")
  (is (= [[:blocked 0.0 0.5 false] [:other 0.5 0.5 false]]
         (shares {:total 4 :blocked 2 :allowed 0 :other 2}))
      "the other segment starts where the blocked one ends")
  (is (= [] (card/share-segments {:total 0 :blocked 0 :allowed 0 :other 0}))
      "no segment when the device was idle in the window"))

(deftest a-tiny-share-gets-a-one-pixel-mark
  (is (= [[:blocked 0.0 0.0001 true] [:allowed 0.0001 0.9999 false]]
         (shares {:total 10000 :blocked 1 :allowed 9999 :other 0})))
  (let [bar   (nth (card/share-bar {:total 10000 :blocked 1 :allowed 9999 :other 0} "device-x") 2)
        rects (filter #(and (vector? %) (= :rect (first %))) bar)]
    (is (= :svg.share (first bar)))
    (is (= [["blocked" "0.000%" "0.010%"] ["allowed" "0.010%" "99.990%"] ["blocked" "0.000%" 1]]
           (map (fn [[_ {:keys [class x width]}]] [class x width]) rects))
        "the one-pixel mark is drawn last, over its neighbour")))

(deftest no-share-bar-without-lookups
  (is (nil? (card/share-bar {:total 0 :blocked 0 :allowed 0 :other 0} "device-x"))))

(deftest the-share-bar-hint-says-each-share-in-whole-percent
  (is (= "Blocked 25% · Allowed 63% · Other 13%"
         (card/share-text {:total 8 :blocked 2 :allowed 5 :other 1}))
      "rounded half up to whole percent")
  (is (= "Allowed 100%"
         (card/share-text {:total 40 :blocked 0 :allowed 40 :other 0}))
      "a verdict with no lookup is left out")
  (is (= "Blocked <1% · Allowed 100%"
         (card/share-text {:total 10000 :blocked 1 :allowed 9999 :other 0}))
      "a share that rounds to 0% but is not zero is not hidden")
  (is (nil? (card/share-text {:total 0 :blocked 0 :allowed 0 :other 0}))))

(deftest the-share-bar-is-described-by-its-hint
  (let [[_ attrs svg tip] (card/share-bar {:total 8 :blocked 2 :allowed 5 :other 1} "device-x")]
    (is (= "share-hint" (:class attrs)))
    (is (= "hint-device-x-share" (:aria-describedby (second svg)) (:id (second tip))))
    (is (= "Blocked 25% · Allowed 63% · Other 13%" (last tip)))))
