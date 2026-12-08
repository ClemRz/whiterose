(ns whiterose.source.status
  "Whether the last ingest run reached Pi-hole and the Deco (pure).

  Each run records per source its outcome (`ok`, `failed` or, for the Deco,
  `not-configured`), when it tried, when it last succeeded and, on a
  failure, a short error kind (`error-kind`): never a message, which could
  carry a URL or an answer from the device."
  (:require [clojure.spec.alpha :as s])
  (:import (java.net ConnectException NoRouteToHostException SocketTimeoutException UnknownHostException)
           (java.net.http HttpTimeoutException)
           (javax.net.ssl SSLException)))

(def sources [:pihole :deco])

(def outcomes #{"ok" "failed" "not-configured"})

(def stale-intervals
  "Without a run for this many ingest intervals, the lights are stale."
  3)

(defn- causes
  "`e` and its causes, outermost first."
  [^Throwable e]
  (take-while some? (iterate #(.getCause ^Throwable %) e)))

(defn- kind-of
  "The error kind of one throwable, or nil when it says nothing specific."
  [^Throwable e]
  (let [{:keys [type status step]} (ex-data e)]
    (cond
      (= :pihole/auth-failed type)                         "login-rejected"
      (and (= :deco/error type) (= "login" step))          "login-rejected"
      (and (#{:pihole/http-error :deco/error} type) status) (str "http-" status)
      (= :deco/error type)                                 "bad-answer"
      (or (instance? HttpTimeoutException e)
          (instance? SocketTimeoutException e))            "timeout"
      (instance? ConnectException e)                       "connection-refused"
      (instance? NoRouteToHostException e)                 "no-route"
      (instance? UnknownHostException e)                   "unknown-host"
      (instance? SSLException e)                           "tls")))

(defn error-kind
  "A short, secret-free name for why reaching a source failed: the first
  specific kind along `e`'s causes, else \"error\"."
  [e]
  (or (some kind-of (causes e)) "error"))

(defn error-label
  "How a stored error kind reads on the page."
  [kind]
  (if-let [[_ code] (some->> kind (re-matches #"http-(\d{3})"))]
    (str "answered HTTP " code)
    (get {"login-rejected"     "login rejected"
          "bad-answer"         "unexpected answer"
          "timeout"            "timed out"
          "connection-refused" "connection refused"
          "no-route"           "no route to host"
          "unknown-host"       "unknown host"
          "tls"                "TLS error"}
         kind
         "error")))

(defn light
  "The status light of one source from its stored record {:outcome
  :attempt-at :ok-at :error}: {:state (:ok | :failing | :not-configured |
  :unknown) :at :since :error}, `:since` being the last success."
  [{:keys [outcome attempt-at ok-at error]}]
  {:state (case outcome
            "ok"             :ok
            "failed"         :failing
            "not-configured" :not-configured
            :unknown)
   :at    attempt-at
   :since ok-at
   :error (when (= "failed" outcome) error)})

(defn stale-since
  "The last attempt when no run reached the sources for `stale-intervals`
  ingest intervals before `now`, else nil. Nil without a schedule
  (`interval-seconds` nil) or before the first run."
  [records now interval-seconds]
  (let [last-attempt (some->> (keep :attempt-at (vals records)) seq (apply max))]
    (when (and interval-seconds last-attempt
               (> (- now last-attempt) (* stale-intervals interval-seconds)))
      last-attempt)))

(s/def ::state #{:ok :failing :not-configured :unknown})
(s/def ::outcome outcomes)
(s/def ::attempt-at number?)
(s/def ::ok-at (s/nilable number?))
(s/def ::error (s/nilable string?))
(s/def ::record (s/keys :opt-un [::outcome ::attempt-at ::ok-at ::error]))

(s/fdef error-kind
  :args (s/cat :e #(instance? Throwable %))
  :ret  string?)

(s/fdef error-label
  :args (s/cat :kind (s/nilable string?))
  :ret  string?)

(s/fdef light
  :args (s/cat :record (s/nilable ::record))
  :ret  (s/keys :req-un [::state]))

(s/fdef stale-since
  :args (s/cat :records (s/map-of keyword? ::record) :now number? :interval-seconds (s/nilable pos?))
  :ret  (s/nilable number?))
