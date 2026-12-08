(ns whiterose.source.trackerdb
  "Keeps Ghostery's TrackerDB current: the ingest downloads the latest
  release once a month (retrying a failed download after a day) and imports
  it. Downloading tells GitHub nothing about the network."
  (:require [babashka.http-client :as http]
            [clojure.tools.logging :as log]
            [jsonista.core :as json]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.trackerdb :as store]))

(def refresh-seconds (* 30 86400))
(def retry-seconds 86400)
(def max-bytes (* 50 1024 1024))

(defn off? [url] (or (nil? url) (contains? #{"off" "none" "false" ""} url)))

(defn due?
  "Whether to download now: never imported, or the last import is
  `refresh-seconds` old; and no attempt in the last `retry-seconds`. Pure."
  [imported-at attempted-at now]
  (and (or (nil? imported-at) (>= (- now imported-at) refresh-seconds))
       (or (nil? attempted-at) (>= (- now attempted-at) retry-seconds))))

(defn download
  "The parsed TrackerDB JSON at `url` (string keys). Throws ex-info
  {:type :trackerdb/error}."
  [url]
  (let [resp (try (http/get url {:as :bytes :timeout 60000 :throw false})
                  (catch Exception e
                    (throw (ex-info (str "TrackerDB download failed: " (.getSimpleName (class e)))
                                    {:type :trackerdb/error}))))
        ^bytes body (:body resp)]
    (cond
      (not= 200 (:status resp))
      (throw (ex-info (str "TrackerDB download answered HTTP " (:status resp)) {:type :trackerdb/error}))
      (> (alength body) max-bytes)
      (throw (ex-info "TrackerDB download is too large" {:type :trackerdb/error}))
      :else
      (try (json/read-value body)
           (catch Exception _ (throw (ex-info "TrackerDB download is not JSON" {:type :trackerdb/error})))))))

(defn refresh-if-due!
  "Download and import the TrackerDB when due. Returns the number of domains
  imported, or nil when nothing was done. Never throws: a failure is logged
  and retried a day later."
  [ds url now]
  (when (and (not (off? url))
             (due? (:imported_at (store/import-info ds)) (state/get-number ds :trackerdb-attempted-at) now))
    (state/put! ds :trackerdb-attempted-at now)
    (try
      (let [n (store/import! ds (download url) url now)]
        (log/info "Imported TrackerDB:" n "domains")
        n)
      (catch Exception e
        (log/warn "TrackerDB not updated:" (ex-message e))
        nil))))
