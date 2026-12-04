(ns whiterose.ingest-schedule
  "Runs `whiterose.ingest/ingest!` on a single background thread: every
  `interval-seconds`, and on demand (`request-run!`). One thread means runs
  never overlap; an on-demand run while one is going is skipped."
  (:require [clojure.tools.logging :as log]
            [whiterose.ingest :as ingest])
  (:import (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(defn- now-seconds [] (/ (System/currentTimeMillis) 1000.0))

(defn- daemon-factory []
  (reify ThreadFactory
    (newThread [_ r]
      (doto (Thread. ^Runnable r "whiterose-ingest") (.setDaemon true)))))

(defn- run-once!
  [{:keys [ctx status]} opts]
  (swap! status assoc :running? true)
  (try
    (let [summary (ingest/ingest! ctx (now-seconds) :backfill-days (:backfill-days opts))]
      (swap! status assoc :last-run (:at summary) :last-summary summary :last-error nil)
      (log/info "Ingest done:" (pr-str summary))
      summary)
    (catch Exception e
      (swap! status assoc :last-error (ex-message e) :last-error-at (now-seconds))
      (log/error e "Ingest failed")
      nil)
    (finally
      (swap! status assoc :running? false))))

(defn start
  "Start the schedule for ingest context `ctx`. The first run starts after
  `initial-delay-seconds`. With `start?` false nothing is scheduled (runs
  happen only on demand)."
  [ctx {:keys [interval-seconds initial-delay-seconds start?] :or {initial-delay-seconds 3}}]
  (let [executor  (Executors/newSingleThreadScheduledExecutor (daemon-factory))
        component {:ctx ctx :executor executor :status (atom {:running? false})
                   :interval-seconds (when start? interval-seconds)}]
    (when start?
      (.scheduleWithFixedDelay ^ScheduledExecutorService executor
                               ^Runnable (fn [] (run-once! component {}))
                               (long initial-delay-seconds) (long interval-seconds) TimeUnit/SECONDS)
      (log/info "Ingest scheduled every" interval-seconds "s"))
    component))

(defn request-run!
  "Queue a run now unless one is running. Returns true when queued."
  [{:keys [executor status] :as component}]
  (if (:running? @status)
    false
    (do (.submit ^ScheduledExecutorService executor ^Runnable (fn [] (run-once! component {})))
        true)))

(defn run-now!
  "Run once on the calling thread (the `ingest` CLI command). Returns the summary."
  [component opts]
  (run-once! component opts))

(defn status
  "{:running? :last-run :last-summary :last-error :last-error-at}"
  [{:keys [status]}]
  @status)

(defn interval-seconds
  "Seconds between scheduled runs, or nil when runs happen only on demand."
  [component]
  (:interval-seconds component))

(defn stop
  [{:keys [executor]}]
  (.shutdownNow ^ScheduledExecutorService executor)
  (.awaitTermination ^ScheduledExecutorService executor 10 TimeUnit/SECONDS))
