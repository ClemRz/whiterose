(ns whiterose.device.mac
  "MAC address normalization and classification. Pure."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]))

(def ^:private mac-re #"[0-9a-f]{2}(:[0-9a-f]{2}){5}")

(s/def ::mac (s/and string? #(re-matches mac-re %)))

(defn normalize
  "`s` as a lower-case, colon-separated MAC, or nil when it is not a MAC.
  Accepts `-` or `:` separators (the Deco uses `E4-5F-...`)."
  [s]
  (when (string? s)
    (let [m (-> s str/trim str/lower-case (str/replace "-" ":"))]
      (when (re-matches mac-re m) m))))

(defn randomized?
  "True when `mac` is locally administered: the second bit of the first octet
  is set (x2, x6, xA, xE). Phones and computers use such addresses for
  'private Wi-Fi addresses', which can rotate."
  [mac]
  (boolean (some-> (normalize mac) (subs 0 2) (Long/parseLong 16) (bit-and 2) pos?)))

(def null-mac
  "The all-zero MAC Pi-hole reports for its own loopback interface."
  "00:00:00:00:00:00")

(s/fdef normalize
  :args (s/cat :s any?)
  :ret  (s/nilable ::mac))

(s/fdef randomized?
  :args (s/cat :mac any?)
  :ret  boolean?)
