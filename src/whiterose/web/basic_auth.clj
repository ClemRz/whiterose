(ns whiterose.web.basic-auth
  "Optional HTTP Basic authentication for the whole UI.

  The UI shows every device's DNS history, so on a shared network set
  WHITEROSE_UI_PASSWORD (any user name is accepted). Without it the UI is
  open to whoever can reach the port. `/healthz` stays open for monitoring."
  (:require [clojure.string :as str]
            [whiterose.secret :as secret])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util Base64)))

(defn- password-of
  "The password part of an `Authorization: Basic ...` header, or nil."
  [header]
  (when-let [[_ b64] (some->> header (re-matches #"(?i)Basic\s+([A-Za-z0-9+/=]+)"))]
    (try
      (let [decoded (String. (.decode (Base64/getDecoder) ^String b64) StandardCharsets/UTF_8)
            i       (str/index-of decoded ":")]
        (when i (subs decoded (inc i))))
      (catch IllegalArgumentException _ nil))))

(defn authorized?
  "True when `header` carries `password` (a Secret). Constant-time compare."
  [password header]
  (boolean
   (when-let [given (password-of header)]
     (MessageDigest/isEqual (.getBytes given StandardCharsets/UTF_8)
                            (.getBytes (secret/reveal password) StandardCharsets/UTF_8)))))

(defn interceptor
  "Requires the password on every path but /healthz; nil when no password is
  configured."
  [password]
  (when password
    {:name  ::basic-auth
     :enter (fn [{:keys [request] :as ctx}]
              (if (or (= "/healthz" (:uri request))
                      (authorized? password (get-in request [:headers "authorization"])))
                ctx
                (assoc ctx :response {:status  401
                                      :headers {"WWW-Authenticate" "Basic realm=\"whiterose\", charset=\"UTF-8\""
                                                "Content-Type"     "text/plain"}
                                      :body    "Authentication required"})))}))
