(ns whiterose.web.response
  "The Ring responses the handlers send: HTML, JSON, a redirect, a complete
  SSE stream of Datastar events. None is cached (`Cache-Control:
  no-store`): every one is about the history as it is now, or about the
  session."
  (:require [jsonista.core :as json]
            [starfederation.datastar.clojure.api.sse :as sse]
            [starfederation.datastar.clojure.protocols :as d*-protocols])
  (:import (java.util.concurrent.locks ReentrantLock)))

(def ^:private no-store {"Cache-Control" "no-store"})

(defn html
  "An HTML response of `body` (a string), with extra `headers`."
  ([status body] (html status body nil))
  ([status body headers]
   {:status  status
    :headers (merge {"Content-Type" "text/html; charset=utf-8"} no-store headers)
    :body    body}))

(defn json
  "A JSON response of `body` (data, written as JSON)."
  [status body]
  {:status  status
   :headers (merge {"Content-Type" "application/json"} no-store)
   :body    (json/write-value-as-string body)})

(defn redirect
  "A 303 to `location`, with extra `headers`."
  ([location] (redirect location nil))
  ([location headers]
   {:status 303 :headers (merge {"Location" location} no-store headers) :body ""}))

(defn- event-buffer
  "An SSE generator writing events, in wire format, into `sb`."
  [^StringBuilder sb]
  (let [lock (ReentrantLock.)]
    (reify d*-protocols/SSEGenerator
      (send-event! [_ event-type data-lines opts]
        (sse/write-event! sb event-type data-lines opts)
        true)
      (get-lock [_] lock)
      (close-sse! [_] true)
      (sse-gen? [_] true))))

(defn sse
  "A complete SSE response whose events `write!` sends to the generator it
  is given (`starfederation.datastar.clojure.api/patch-elements!` and
  the like)."
  [write!]
  (let [sb (StringBuilder.)]
    (write! (event-buffer sb))
    {:status  200
     :headers (merge {"Content-Type" "text/event-stream"} no-store)
     :body    (str sb)}))
