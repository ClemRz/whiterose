(ns whiterose.config.secret
  "A wrapper for credentials that never prints its value.

  Config values read with `#secret` are `Secret`s: logging a config map, an
  `ex-info` data map or a REPL result shows `#whiterose/secret[redacted]`. Code
  that needs the value calls `reveal` at the last moment (building a login
  request), so the plain string never sits in long-lived state."
  (:require [clojure.string :as str]))

(deftype Secret [^String value]
  Object
  (toString [_] "#whiterose/secret[redacted]")
  (equals [_ other] (and (instance? Secret other) (= value (.-value ^Secret other))))
  (hashCode [_] (hash value)))

(defmethod print-method Secret [_ ^java.io.Writer w]
  (.write w "#whiterose/secret[redacted]"))

(defn secret
  "Wrap `value` as a Secret, or nil when it is nil or blank."
  [value]
  (when-not (str/blank? value)
    (->Secret value)))

(defn secret?
  [x]
  (instance? Secret x))

(defn reveal
  "The plain value of Secret `s` (nil for nil)."
  ^String [s]
  (some-> ^Secret s .-value))
