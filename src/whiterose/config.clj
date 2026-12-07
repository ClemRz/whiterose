(ns whiterose.config
  "Reads `config.edn` with Aero and checks it.

  Every value that differs between installs comes from an environment variable,
  so the repository holds no host names, passwords or paths of any one network.
  Two reader tags are added to Aero's:

  - `#env` reads through `*getenv*`, so tests can supply a fixed environment.
  - `#secret NAME` reads the variable NAME, or else the file named by NAME_FILE
    (for systemd credentials or container secrets), and wraps the value in a
    `whiterose.secret/Secret` that never prints."
  (:require [aero.core :as aero]
            [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.mac :as mac]
            [integrant.core :as ig]
            [whiterose.secret :as secret])
  (:import (java.time ZoneId DateTimeException)))

(defmethod aero/reader 'ig/ref [_ _ value]
  (ig/ref value))

(def ^:dynamic *getenv*
  "Function from an environment variable name to its value or nil."
  (fn [var-name] (System/getenv var-name)))

(defn- env-value
  "The value of variable `var-name`, or nil when unset or blank."
  [var-name]
  (let [v (*getenv* (str var-name))]
    (when-not (str/blank? v) v)))

(defmethod aero/reader 'env [_ _ var-name]
  (env-value var-name))

(defn read-secret
  "The Secret for variable `var-name`: its value, else the trimmed content of
  the file named by `<var-name>_FILE`, else nil. Throws when the file is named
  but cannot be read; the message names the variable, never the value."
  [var-name]
  (let [var-name (str var-name)]
    (if-let [v (env-value var-name)]
      (secret/secret v)
      (when-let [path (env-value (str var-name "_FILE"))]
        (let [f (io/file path)]
          (when-not (.canRead f)
            (throw (ex-info (str "Cannot read the file named by " var-name "_FILE")
                            {:env-var (str var-name "_FILE")})))
          (secret/secret (str/trim (slurp f))))))))

(defmethod aero/reader 'secret [_ _ var-name]
  (read-secret var-name))

(defn read-config
  "The config map from `config.edn` on the classpath, for Aero `profile`
  (:dev or :prod)."
  [profile]
  (aero/read-config (io/resource "config.edn") {:profile profile}))

;; ---------------------------------------------------------------------------
;; Checks
;; ---------------------------------------------------------------------------

(defn- parse-int [v]
  (cond
    (int? v)    v
    (string? v) (some-> (re-matches #"\s*(\d{1,9})\s*" v) second parse-long)))

(defn- http-url? [v]
  (and (string? v) (boolean (re-matches #"https?://[^\s/]+(:\d+)?(/.*)?" v))))

(defn- zone? [v]
  (try (ZoneId/of v) true
       (catch DateTimeException _ false)))

(defn parse-group-names
  "{group-id name} from \"616891162=IoT, 42=Kids\" (blank: {}), or nil when
  malformed."
  [v]
  (cond
    (map? v)        v
    (str/blank? v)  {}
    (string? v)     (let [pairs (map #(str/split (str/trim %) #"\s*=\s*" 2) (str/split v #","))]
                      (when (every? #(and (= 2 (count %)) (not-any? str/blank? %)) pairs)
                        (into {} (map vec) pairs)))
    :else           nil))

(defn parse-macs
  "The set of MACs in \"60:ab:14:a1:8c:01, 60-AB-...\" (blank: #{}), normalized,
  or nil when one is not a MAC."
  [v]
  (cond
    (set? v)        v
    (str/blank? v)  #{}
    (string? v)     (let [ms (map (comp mac/normalize str/trim) (str/split v #","))]
                      (when (every? some? ms) (set ms)))
    :else           nil))

(defn parse-device-names
  "{mac name} from \"c0:06:c3:51:a8:54=Main Deco, 60-AB-...=Printer\" (blank:
  {}), MACs normalized, or nil when malformed or a MAC is not one."
  [v]
  (cond
    (map? v)        v
    (str/blank? v)  {}
    (string? v)     (let [pairs (map #(str/split (str/trim %) #"\s*=\s*" 2) (str/split v #","))]
                      (when (every? #(and (= 2 (count %)) (not-any? str/blank? %) (mac/normalize (first %))) pairs)
                        (into {} (map (fn [[m n]] [(mac/normalize m) n])) pairs)))
    :else           nil))

(def checks
  "Config path -> [environment variable, parse fn, valid? fn]. The parse fn
  turns the raw value into the typed one (ports and counts to longs)."
  {[:whiterose/http :port]                     ["WHITEROSE_HTTP_PORT" parse-int #(and (int? %) (<= 1 % 65535))]
   [:whiterose/http :host]                     ["WHITEROSE_HTTP_HOST" identity #(and (string? %) (not (str/blank? %)))]
   [:whiterose/db :path]                       ["WHITEROSE_DB_PATH" identity #(and (string? %) (not (str/blank? %)))]
   [:whiterose/pihole :base-url]               ["WHITEROSE_PIHOLE_URL" identity http-url?]
   [:whiterose/ingest :interval-seconds]       ["WHITEROSE_INGEST_INTERVAL_SECONDS" parse-int #(and (int? %) (<= 30 %))]
   [:whiterose/ingest :raw-retention-days]     ["WHITEROSE_RAW_RETENTION_DAYS" parse-int #(and (int? %) (<= 1 %))]
   [:whiterose/ingest :first-run-backfill-days] ["WHITEROSE_FIRST_RUN_BACKFILL_DAYS" parse-int #(and (int? %) (<= 0 % 91))]
   [:whiterose/clock :zone]                    ["WHITEROSE_TIMEZONE" identity zone?]
   [:whiterose/http :group-names]              ["WHITEROSE_DECO_GROUPS" parse-group-names map?]
   [:whiterose/http :isolated]                 ["WHITEROSE_ISOLATED_DEVICES" parse-macs set?]
   [:whiterose/ingest :device-names]           ["WHITEROSE_DEVICE_NAMES" parse-device-names map?]})

(defn check-config
  "`config` with its checked values parsed, or throw one ex-info listing every
  invalid value by environment variable. A Deco URL without a Deco password
  (or the reverse) is an error too. Messages never contain values."
  [config]
  (let [{:keys [config problems]}
        (reduce (fn [acc [path [env-var parse valid?]]]
                  (let [v (parse (get-in config path))]
                    (if (valid? v)
                      (update acc :config assoc-in path v)
                      (update acc :problems conj env-var))))
                {:config config :problems []}
                checks)
        {:keys [base-url password]} (:whiterose/deco config)
        problems (cond-> problems
                   (and base-url (not (http-url? base-url))) (conj "WHITEROSE_DECO_URL")
                   (and base-url (nil? password))           (conj "WHITEROSE_DECO_PASSWORD")
                   (and password (nil? base-url))           (conj "WHITEROSE_DECO_URL"))]
    (when (seq problems)
      (throw (ex-info (str "Invalid configuration: " (str/join ", " (sort (distinct problems))))
                      {:problems (vec (sort (distinct problems)))})))
    config))

(s/fdef read-secret
  :args (s/cat :var-name (s/or :string string? :symbol symbol?))
  :ret  (s/nilable secret/secret?))
