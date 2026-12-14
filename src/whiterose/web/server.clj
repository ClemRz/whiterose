(ns whiterose.web.server
  "Routes and the Pedestal connector on http-kit."
  (:require [io.pedestal.connector :as connector]
            [io.pedestal.http.http-kit :as http-kit]
            [io.pedestal.http.ring-middlewares :as ring-mw]
            [io.pedestal.http.route :as route]
            [io.pedestal.http.route.definition.table :as table]
            [whiterose.web.auth :as auth]
            [whiterose.web.csp :as csp]
            [whiterose.web.handlers :as handlers]))

(defn routes
  [{:keys [ui-password] :as deps}]
  (table/table-routes
   (cond-> [["/"        :get  [csp/interceptor (handlers/page deps)] :route-name :page]
            ["/view"    :get  (handlers/view deps)                   :route-name :view]
            ["/ingest"  :post (handlers/ingest-now deps)             :route-name :ingest-now]
            ["/ingest"  :get  (handlers/ingest-status deps)          :route-name :ingest-status]
            ["/domain-info" :get (handlers/domain-info deps)          :route-name :domain-info]
            ["/domain-lists" :get (handlers/domain-lists-rows deps)  :route-name :domain-lists]
            ["/healthz" :get  (handlers/healthz deps)                :route-name :healthz]]
     ui-password
     (into [["/login"  :get  [csp/interceptor (auth/login-page ui-password)] :route-name :login-page]
            ["/login"  :post [csp/interceptor (auth/login ui-password)]      :route-name :login]
            ["/logout" :post auth/logout                                     :route-name :logout]]))))

(def ^:private body-params-name :io.pedestal.http.body-params/body-params)

(defn connector-map
  [{:keys [host port ui-password] :as deps}]
  (-> (connector/default-connector-map host port)
      (connector/with-default-interceptors)
      ;; No route reads a request body: skip body parsing for every request.
      (update :interceptors (fn [is] (into [] (remove #(= body-params-name (:name %))) is)))
      (connector/with-interceptors
       (into [] (remove nil?)
             [(auth/interceptor ui-password)
              (ring-mw/resource "public")
              (ring-mw/content-type)
              route/query-params
              (route/router (route/expand-routes (routes deps)) :sawtooth)]))))

(defn start
  [deps]
  (doto (http-kit/create-connector (connector-map deps) {})
    (connector/start!)))

(defn stop
  [server]
  (connector/stop! server))
