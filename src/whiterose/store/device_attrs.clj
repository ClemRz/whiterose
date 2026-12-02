(ns whiterose.store.device-attrs
  "What the Deco says about each device, as intervals: the Wi-Fi network, the
  parental-control group, the Deco unit it is connected to, isolation.

  An observation either extends the open interval (same value), or closes it
  and opens a new one. A device that goes offline is simply no longer
  observed, so its open interval is its last known value."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(def attrs
  "The attributes stored, as keywords."
  #{:network :group :deco :isolated})

(defn- open-row [tx mac attr]
  (jdbc/execute-one! tx ["SELECT value, valid_from FROM device_attr
                          WHERE mac = ? AND attr = ? AND valid_to IS NULL" mac (name attr)]
                     as-maps))

(defn- close! [tx mac attr at]
  (jdbc/execute! tx ["UPDATE device_attr SET valid_to = ? WHERE mac = ? AND attr = ? AND valid_to IS NULL"
                     at mac (name attr)]))

(defn observe!
  "Record that device `mac` had `value` for `attr` at `at`. A nil value means
  the attribute is now unset (e.g. the device left its group): the open
  interval is closed. Returns :extended, :opened, :replaced, :closed or :none."
  [tx {:keys [mac attr value at]}]
  {:pre [(attrs attr)]}
  (let [open (open-row tx mac attr)]
    (cond
      (and open (= value (:value open)))
      (do (jdbc/execute! tx ["UPDATE device_attr SET last_seen = MAX(last_seen, ?)
                              WHERE mac = ? AND attr = ? AND valid_to IS NULL" at mac (name attr)])
          :extended)

      (nil? value)
      (if open (do (close! tx mac attr at) :closed) :none)

      :else
      (do (when open (close! tx mac attr at))
          (jdbc/execute! tx ["INSERT INTO device_attr (mac, attr, value, valid_from, last_seen) VALUES (?, ?, ?, ?, ?)"
                             mac (name attr) value at at])
          (if open :replaced :opened)))))

(defn current
  "{mac {attr {:value :last-seen}}}: the open (current or last known) values
  of `macs`."
  [ds macs]
  (if (empty? macs)
    {}
    (->> (jdbc/execute! ds (into [(str "SELECT mac, attr, value, last_seen FROM device_attr
                                        WHERE valid_to IS NULL AND mac IN ("
                                       (str/join "," (repeat (count macs) "?")) ")")]
                                 macs)
                        as-maps)
         (reduce (fn [acc {:keys [mac attr value last_seen]}]
                   (assoc-in acc [mac (keyword attr)] {:value value :last-seen last_seen}))
                 {}))))
