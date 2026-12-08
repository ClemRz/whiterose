(ns whiterose.view.card-order
  "The order of the device cards (`?sort=`): busiest first (the default,
  `whiterose.device.series/series`' own order), by name, or by address.

  Busiest is counted over the base window, so zooming never shuffles the
  cards. By name, named devices come first, A to Z ignoring case and
  accents, then the unnamed ones by MAC. By address, a device's lowest IP
  decides, compared as numbers (IPv4 before IPv6); devices with no IP in
  the window come last, by name. Pure."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str])
  (:import (java.net InetAddress)
           (java.text Normalizer Normalizer$Form)))

(def presets
  "The orders, in the order of their controls: `:id` is the view's `:sort`."
  [{:id nil :label "Busiest" :title "Busiest first: the most lookups over the whole range"}
   {:id :name :label "Name" :title "By name, A to Z; unnamed devices last, by MAC address"}
   {:id :address :label "Address" :title "By IP address, lowest first; devices with no IP last"}])

(def ^:private by-param {"name" :name "address" :address})

(defn parse
  "The `:sort` of a `sort` parameter: :name or :address (any case), else
  nil (busiest first)."
  [s]
  (when (string? s) (by-param (str/lower-case (str/trim s)))))

(defn param
  "The `sort` parameter of `:sort` `sort`, nil for busiest first."
  [sort]
  (some-> sort name))

(defn name-key
  "`s` folded for sorting: lower case, accents dropped."
  [s]
  (-> (Normalizer/normalize (str s) Normalizer$Form/NFD)
      (str/replace #"\p{M}" "")
      str/lower-case))

(defn address-key
  "[family [byte ..]] of IP address `s`, its bytes unsigned, to compare as
  numbers: family 4 or 6. Nil when `s` is not an IP address literal (never
  a DNS lookup)."
  [s]
  (when (string? s)
    (let [ip (str/replace s #"%.*$" "")]
      (if-let [[_ & octets] (re-matches #"(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})" ip)]
        (let [bs (mapv parse-long octets)]
          (when (every? #(<= % 255) bs) [4 bs]))
        (when (and (str/includes? ip ":") (re-matches #"[0-9A-Fa-f:.]{2,45}" ip))
          (try
            (let [bs (.getAddress (InetAddress/getByName ip))]
              [(if (= 4 (alength bs)) 4 6) (mapv #(bit-and % 0xff) bs)])
            (catch Exception _ nil)))))))

(defn- lowest-address [ips]
  (some->> (keep address-key ips) seq (reduce #(if (neg? (compare %1 %2)) %1 %2))))

(defn- sort-key [sort {:keys [key name named? ips]}]
  (case sort
    :name    [(if named? 0 1) (if named? (name-key name) key) key]
    :address (let [a (lowest-address ips)]
               [(if a 0 1) a (if named? 0 1) (name-key name) key])))

(defn arrange
  "Device cards `devices` ({:key :name :named? :ips}) in order `sort`
  (`presets`): nil keeps them as they come (busiest first)."
  [sort devices]
  (if sort
    (vec (sort-by #(sort-key sort %) devices))
    (vec devices)))

(s/def ::sort (s/nilable #{:name :address}))
(s/def ::key string?)
(s/def ::name string?)
(s/def ::named? boolean?)
(s/def ::ips (s/coll-of string?))

(s/fdef parse
  :args (s/cat :s any?)
  :ret  ::sort)
(s/fdef param
  :args (s/cat :sort ::sort)
  :ret  (s/nilable string?))
(s/fdef address-key
  :args (s/cat :s any?)
  :ret  (s/nilable (s/tuple #{4 6} (s/coll-of nat-int? :kind vector?))))
(s/fdef arrange
  :args (s/cat :sort ::sort :devices (s/coll-of (s/keys :req-un [::key ::name ::named?] :opt-un [::ips])))
  :ret  vector?)
