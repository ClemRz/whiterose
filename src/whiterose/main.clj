(ns whiterose.main
  "Command line entry point.

    whiterose serve                       web UI + scheduled ingest (default)
    whiterose ingest [--backfill-days N]  one ingest run, then exit
    whiterose lease IP MAC FROM TO        record that MAC held IP in [FROM, TO)
                                          (epoch seconds or ISO-8601 with offset)
                                          and re-attribute its lookups, then exit
    whiterose merge MAC INTO [FROM]       from FROM (default: always), MAC's lookups
                                          are the device INTO's (a rotated private
                                          address), then exit
    whiterose unmerge MAC [AT]            undo MAC's merge from AT (default: whole),
                                          then exit
    whiterose merges                      list the merges, then exit
    whiterose migrate                     apply database migrations, then exit
    whiterose check-config                validate the environment, then exit

  The profile comes from WHITEROSE_PROFILE (dev or prod; default dev)."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [whiterose.config :as config]
            [whiterose.ingest :as ingest]
            [whiterose.ingest-schedule :as schedule]
            [whiterose.mac :as mac]
            [whiterose.store.merges :as merges]
            [whiterose.system :as system])
  (:import (java.time Instant OffsetDateTime ZoneId)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(defn- profile []
  (keyword (or (not-empty (System/getenv "WHITEROSE_PROFILE")) "dev")))

(defn- option [args flag]
  (some->> (drop-while #(not= flag %) args) second parse-long))

(defn- serve! []
  (let [sys (system/start (profile))]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(system/stop sys)))
    @(promise)))

(defn- ingest! [args]
  (let [sys (system/start (profile) [:whiterose/ingest] {:whiterose/ingest {:start? false}})]
    (try
      (let [summary (schedule/run-now! (:whiterose/ingest sys) {:backfill-days (option args "--backfill-days")})]
        (println (pr-str summary))
        (if summary 0 1))
      (finally (system/stop sys)))))

(defn parse-time
  "Epoch seconds from `s`: a number of seconds, or an ISO-8601 date-time with
  an offset (\"2026-11-29T04:15:28-06:00\"). Nil when it is neither."
  [s]
  (or (parse-double s)
      (try (/ (.toEpochMilli (.toInstant (OffsetDateTime/parse s))) 1000.0)
           (catch java.time.format.DateTimeParseException _ nil))))

(defn- lease! [[ip mac-arg from-arg to-arg]]
  (let [m    (some-> mac-arg mac/normalize)
        from (some-> from-arg parse-time)
        to   (some-> to-arg parse-time)]
    (if-not (and ip m from to)
      (do (binding [*out* *err*] (println "Usage: whiterose lease IP MAC FROM TO"))
          2)
      (let [sys (system/start (profile) [:whiterose/ingest] {:whiterose/ingest {:start? false}})]
        (try
          (let [moved (ingest/record-lease! (:ctx (:whiterose/ingest sys)) {:ip ip :mac m :from from :to to})]
            (println "Lease recorded;" moved "lookups re-attributed.")
            0)
          (finally (system/stop sys)))))))

(defn- with-db
  "Call `f` with the datasource and the time zone, then stop them."
  [f]
  (let [sys (system/start (profile) [:whiterose/db :whiterose/clock])]
    (try
      (f (:whiterose/db sys) (:zone (:whiterose/clock sys)))
      (finally (system/stop sys)))))

(defn- now-seconds [] (/ (System/currentTimeMillis) 1000.0))

(defn format-time
  "Epoch seconds `at` as an ISO-8601 date-time with the offset of `zone`, to
  the second, as `parse-time` reads it."
  [^ZoneId zone at]
  (.format DateTimeFormatter/ISO_OFFSET_DATE_TIME
           (OffsetDateTime/ofInstant (.truncatedTo (Instant/ofEpochMilli (long (* 1000 at))) ChronoUnit/SECONDS) zone)))

(defn merge-text
  "A merge (`whiterose.store.merges/all`) in words, times in `zone`."
  [zone {:keys [mac from to] target :into}]
  (str mac " is " target " "
       (cond
         (and to (<= to from)) "never (undone)"
         (and (pos? from) to)  (str "from " (format-time zone from) " until " (format-time zone to))
         (pos? from)           (str "from " (format-time zone from))
         to                    (str "until " (format-time zone to))
         :else                 "always")))

(defn- merge! [[mac-arg into-arg from-arg :as args]]
  (let [m      (some-> mac-arg mac/normalize)
        target (some-> into-arg mac/normalize)
        from   (if from-arg (parse-time from-arg) 0.0)]
    (if-not (and m target from (<= (count args) 3))
      (do (binding [*out* *err*] (println "Usage: whiterose merge MAC INTO [FROM]"))
          2)
      (with-db (fn [ds zone]
                 (jdbc/with-transaction [tx ds]
                   (merges/record! tx {:mac m :into target :from from :now (now-seconds)}))
                 (println (str "Merged: " (merge-text zone {:mac m :into target :from from}) "."))
                 0)))))

(defn- unmerge! [[mac-arg at-arg :as args]]
  (let [m  (some-> mac-arg mac/normalize)
        at (some-> at-arg parse-time)]
    (if-not (and m (or (nil? at-arg) at) (<= (count args) 2))
      (do (binding [*out* *err*] (println "Usage: whiterose unmerge MAC [AT]"))
          2)
      (with-db (fn [ds zone]
                 (let [closed (jdbc/with-transaction [tx ds] (merges/close! tx m at))]
                   (println (str "Undone: " (merge-text zone closed) "."))
                   0))))))

(defn- list-merges! []
  (with-db (fn [ds zone]
             (let [all (merges/all ds)]
               (if (empty? all)
                 (println "No merges.")
                 (doseq [m all] (println (merge-text zone m))))
               0))))

(defn- migrate! []
  (system/stop (system/start (profile) [:whiterose/db]))
  (println "Migrations applied.")
  0)

(defn- check-config! []
  (config/check-config (config/read-config (profile)))
  (println "Configuration is valid for profile" (name (profile)))
  0)

(defn -main [& args]
  (let [[cmd & more] args]
    (try
      (case (or cmd "serve")
        "serve"        (serve!)
        "ingest"       (System/exit (ingest! more))
        "lease"        (System/exit (lease! more))
        "merge"        (System/exit (merge! more))
        "unmerge"      (System/exit (unmerge! more))
        "merges"       (System/exit (list-merges!))
        "migrate"      (System/exit (migrate!))
        "check-config" (System/exit (check-config!))
        (do (binding [*out* *err*]
              (println "Unknown command:" cmd)
              (println (str/trim (:doc (meta #'whiterose.main/-main) ""))))
            (System/exit 2)))
      (catch clojure.lang.ExceptionInfo e
        ;; Integrant wraps a failing component's exception; report the root
        ;; cause, never the system map (it holds every component).
        (let [root (last (take-while some? (iterate ex-cause e)))
              key  (:key (ex-data e))]
          (log/error (str (when key (str "Cannot start " key ": ")) (ex-message root))
                     (pr-str (dissoc (ex-data root) :system :value :function)))
          (binding [*out* *err*]
            (println (str (when key (str "Cannot start " key ": ")) (ex-message root)))))
        (System/exit 1)))))
