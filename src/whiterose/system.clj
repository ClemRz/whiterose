(ns whiterose.system
  "Integrant components."
  (:require [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [whiterose.config :as config]
            [whiterose.db.connection :as connection]
            [whiterose.db.migrations :as migrations]
            [whiterose.ingest.schedule :as schedule]
            [whiterose.source.pihole.client :as pihole]
            [whiterose.web.server :as server])
  (:import (java.time ZoneId)))

(defmethod ig/init-key :whiterose/clock [_ {:keys [zone]}]
  {:zone (ZoneId/of zone)})

(defmethod ig/init-key :whiterose/db [_ {:keys [path clock]}]
  (let [ds (connection/datasource path)]
    (migrations/migrate! ds (:zone clock))
    (log/info "Database at" path)
    ds))

(defmethod ig/init-key :whiterose/pihole [_ config]
  (pihole/client config))

(defmethod ig/halt-key! :whiterose/pihole [_ client]
  (pihole/close! client))

(defmethod ig/init-key :whiterose/deco [_ config]
  config)

(defmethod ig/init-key :whiterose/ingest
  [_ {:keys [db pihole deco clock interval-seconds raw-retention-days first-run-backfill-days start?
             trackerdb-url device-names-file]}]
  (schedule/start {:ds                      db
                   :pihole                  pihole
                   :deco                    deco
                   :zone                    (:zone clock)
                   :raw-retention-days      raw-retention-days
                   :first-run-backfill-days first-run-backfill-days
                   :trackerdb-url           trackerdb-url
                   :device-names-file       device-names-file}
                  {:interval-seconds interval-seconds
                   :start?           (not (#{"false" "0" "no"} (str start?)))}))

(defmethod ig/halt-key! :whiterose/ingest [_ component]
  (schedule/stop component))

(defmethod ig/init-key :whiterose/http [_ {:keys [host port db ingest clock pihole ui-password group-names isolated]}]
  (log/info (str "Serving on http://" host ":" port
                 (when-not ui-password " (no UI password: anyone who can reach this port sees the history)")))
  (server/start {:host host :port port :ds db :ingest ingest :zone (:zone clock) :ui-password ui-password
                 :group-names group-names :isolated isolated
                 :pihole-ips (pihole/host-ips (:base-url pihole))}))

(defmethod ig/halt-key! :whiterose/http [_ server]
  (server/stop server))

(defn start
  "Start the components `keys` (default all) of the config for `profile`,
  with `overrides` ({component-key {option value}}) merged in."
  ([profile] (start profile nil nil))
  ([profile keys] (start profile keys nil))
  ([profile keys overrides]
   (let [cfg (merge-with merge (config/check-config (config/read-config profile)) overrides)]
     (if keys (ig/init cfg keys) (ig/init cfg)))))

(defn stop [system]
  (ig/halt! system))
