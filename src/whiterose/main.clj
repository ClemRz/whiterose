(ns whiterose.main
  "Command line entry point.

    whiterose serve                       web UI + scheduled ingest (default)
    whiterose ingest [--backfill-days N]  one ingest run, then exit
    whiterose migrate                     apply database migrations, then exit
    whiterose check-config                validate the environment, then exit

  The profile comes from WHITEROSE_PROFILE (dev or prod; default dev)."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [whiterose.config :as config]
            [whiterose.ingest-schedule :as schedule]
            [whiterose.system :as system]))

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
