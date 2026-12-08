(ns whiterose.source.pihole.client
  "Read-only client for the Pi-hole v6 REST API (`/api`).

  Authentication: when Pi-hole has a password, the client logs in once
  (`POST /api/auth`) and sends the session id in `X-FTL-SID`; a 401 logs in
  again once. `close!` ends the session, since Pi-hole caps the number of
  concurrent sessions. Without a password no session is used."
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [jsonista.core :as json]
            [whiterose.config.secret :as secret])
  (:import (java.net InetAddress URI)))

(def ^:private mapper (json/object-mapper {:decode-key-fn true}))

(defn client
  "A client for the Pi-hole at `base-url` (e.g. http://pi.hole). `password` is
  a Secret or nil."
  [{:keys [base-url password timeout-ms] :or {timeout-ms 120000}}]
  {:base-url   base-url
   :api        (str (str/replace base-url #"/+$" "") "/api")
   :password   password
   :timeout-ms timeout-ms
   :sid        (atom nil)})

(defn host-ips
  "The addresses of the host in `base-url`, as strings: the Pi-hole host's own
  lookups come from its loopback interface, so its LAN address tells which
  device it is. #{} when the name does not resolve."
  [base-url]
  (try
    (let [host (some-> base-url URI. .getHost)]
      (if (str/blank? host)
        #{}
        (into #{} (map #(.getHostAddress ^InetAddress %)) (InetAddress/getAllByName host))))
    (catch Exception e
      (log/warn "Cannot resolve the Pi-hole host:" (ex-message e))
      #{})))

(defn- send-request
  [{:keys [api timeout-ms sid]} method path {:keys [query-params body]}]
  (http/request (cond-> {:method       method
                         :uri          (str api path)
                         :headers      (cond-> {"Accept" "application/json"}
                                         @sid  (assoc "X-FTL-SID" @sid)
                                         body  (assoc "Content-Type" "application/json"))
                         :timeout      timeout-ms
                         :throw        false}
                  query-params (assoc :query-params query-params)
                  body         (assoc :body (json/write-value-as-string body)))))

(defn- parse-body [resp]
  (json/read-value (:body resp) mapper))

(defn login!
  "Start a session when the client has a password. Throws with `:type
  :pihole/auth-failed` when Pi-hole refuses it; never includes the password."
  [{:keys [password sid] :as c}]
  (when password
    (let [resp (send-request c :post "/auth" {:body {:password (secret/reveal password)}})
          body (when (= 200 (:status resp)) (parse-body resp))]
      (if-let [new-sid (get-in body [:session :sid])]
        (reset! sid new-sid)
        (throw (ex-info "Pi-hole refused the password"
                        {:type :pihole/auth-failed :status (:status resp)}))))))

(defn get-json
  "GET `path` with `query-params`, as parsed JSON. Logs in first if needed and
  once more on a 401. Throws `:pihole/http-error` on other non-200 answers."
  ([c path] (get-json c path nil))
  ([{:keys [password sid] :as c} path query-params]
   (when (and password (nil? @sid)) (login! c))
   (let [resp (send-request c :get path {:query-params query-params})
         resp (if (and (= 401 (:status resp)) password)
                (do (login! c) (send-request c :get path {:query-params query-params}))
                resp)]
     (if (= 200 (:status resp))
       (parse-body resp)
       (throw (ex-info (str "Pi-hole answered " (:status resp) " for " path)
                       {:type :pihole/http-error :status (:status resp) :path path}))))))

(defn close!
  "End the session, if any. Never throws."
  [{:keys [sid] :as c}]
  (when @sid
    (try (send-request c :delete "/auth" {})
         (catch Exception _ nil))
    (reset! sid nil)))

;; ---------------------------------------------------------------------------
;; Endpoints
;; ---------------------------------------------------------------------------

(defn network-devices
  "Pi-hole's network table: [{:hwaddr :macVendor :ips [{:ip :lastSeen}] ...}]."
  [c]
  (:devices (get-json c "/network/devices" {"max_devices" "1000"})))

(def page-size 5000)

(defn queries-page
  "One page of the queries in [from, until) (epoch seconds), newest first.
  `disk?` reads Pi-hole's on-disk database (needed beyond its in-memory day).
  `cursor` pins the first page's view for consistent paging."
  [c {:keys [from until start disk? cursor]}]
  (get-json c "/queries"
            (cond-> {"from"   (str (long from))
                     "until"  (str (long until))
                     "length" (str page-size)
                     "start"  (str start)}
              disk?  (assoc "disk" "true")
              cursor (assoc "cursor" (str cursor)))))

(defn reduce-queries
  "Reduce `f` over the pages of queries in [from, until), starting from
  `init`: `(f acc page)` where `page` is a vector of query records. Pages are
  fetched one at a time, so memory holds one page."
  [c {:keys [from until disk?]} f init]
  (loop [start 0 cursor nil acc init]
    (let [{:keys [queries recordsFiltered] :as page}
          (queries-page c {:from from :until until :start start :disk? disk? :cursor cursor})
          n   (count queries)
          acc (if (pos? n) (f acc queries) acc)]
      (if (or (zero? n) (>= (+ start n) (or recordsFiltered 0)))
        acc
        (recur (+ start n) (or cursor (:cursor page)) acc)))))
