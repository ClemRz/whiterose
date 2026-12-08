(ns whiterose.signal.lan-lookups
  "Which devices looked up which other devices of the home network.

  Before (or while) talking to a device, software often asks for the name of
  its address: a reverse lookup, `121.68.168.192.in-addr.arpa`. A device
  asking about home addresses other than its own is either reaching for
  those devices or mapping the network (a scan). Every such lookup counts.

  Left out: Pi-hole's own lookups (it names its clients hourly), lookups of
  the asker's own address, and public addresses. This shows intent (wanted to
  know who X is), not traffic; tools can skip reverse lookups, and devices
  that bypass Pi-hole are not seen."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.device.mac :as mac]
            [whiterose.device.merges :as device-merges]
            [whiterose.device.series :as device-series]
            [whiterose.store.devices :as devices]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]))

(defn ptr->ip
  "The IPv4 address a reverse-lookup name asks about, or nil (service
  discovery names like `lb._dns-sd._udp.0.68.168.192.in-addr.arpa` are not
  addresses). Pure."
  [domain]
  (when-let [[_ a b c d] (re-matches #"(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.in-addr\.arpa" (str/lower-case domain))]
    (let [octets (map parse-long [d c b a])]
      (when (every? #(<= 0 % 255) octets)
        (str/join "." octets)))))

(defn reverse-lookup?
  "Whether `domain` is a reverse lookup (address to name: `*.in-addr.arpa`,
  `*.ip6.arpa`) or a resolver discovery name (`*.resolver.arpa`). Pure."
  [domain]
  (boolean (re-find #"(?i)(^|\.)(in-addr|ip6|resolver)\.arpa\.?$" domain)))

(defn private-ip?
  "Whether `ip` is a home-network (RFC 1918) address. Pure."
  [ip]
  (let [[a b] (map parse-long (str/split ip #"\."))]
    (or (= a 10)
        (and (= a 172) (<= 16 b 31))
        (and (= a 192) (= b 168)))))

(defn edges
  "Lookups of home addresses in [from, to), grouped:
  [{:from device :ip :to device-or-nil :count :first :last}], busiest first.
  `:to` is the device that held `:ip` at the first lookup: from whiterose's
  IP history, else (`:approximate? true`) the device whose own lookups came
  from that IP closest in time, or whose IP history is closest in time,
  within a day; nil when unknown. Devices are as merged (the read context
  `rc`'s `:intervals`, `whiterose.view.read-context`): a device looking up
  another of its own MACs' addresses is left out."
  [{:keys [ds intervals] :as rc} from to]
  (let [as-of (fn [d at] (device-merges/device-at intervals d at))
        owner (memoize (fn [ip minute]
                         (let [at (* 60 minute)]
                           (if-let [m (leases/owner-at ds ip at)]
                             {:to (as-of m at)}
                             (when-let [d (or (lookups/device-near ds ip at 86400)
                                              (leases/nearest-owner ds ip at 86400))]
                               {:to (as-of d at) :approximate? true})))))]
    (->> (lookups/reverse-lookups rc from to)
         (keep (fn [{:keys [device client_ip at domain]}]
                 (when-let [ip (ptr->ip domain)]
                   (when (and (private-ip? ip) (not= ip client_ip))   ; not its own address
                     (let [held-by (owner ip (quot (long at) 60))]
                       (when-not (= (:to held-by) device)
                         (merge {:from device :ip ip :to nil :at at} held-by)))))))
         (group-by (juxt :from :ip))
         (map (fn [[[from ip] ls]]
                {:from  from
                 :ip    ip
                 :to    (:to (first ls))
                 :approximate? (boolean (:approximate? (first ls)))
                 :count (count ls)
                 :first (:at (first ls))
                 :last  (:at (last ls))}))
         (sort-by (juxt (comp - :count) :from :ip))
         vec)))

(defn labeled-edges
  "`edges` in [from, to), each with `:from-name` and `:to-name`, named as
  the cards of the view's devices (`view-keys`) are, so shared nicknames
  carry the same short MAC."
  [{:keys [ds] :as rc} from to view-keys]
  (let [es     (edges rc from to)
        keys   (into (set view-keys) (comp (mapcat (juxt :from :to)) (remove nil?)) es)
        labels (device-series/device-labels keys (devices/labels ds (filterv mac/normalize keys) nil))
        label  #(:name (get labels %))]
    (mapv #(cond-> (assoc % :from-name (label (:from %)))
             (:to %) (assoc :to-name (label (:to %))))
          es)))

(s/fdef reverse-lookup?
  :args (s/cat :domain string?)
  :ret  boolean?)
