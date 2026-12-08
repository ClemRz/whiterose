(ns whiterose.store.sql
  "What the store namespaces share to build and read SQL: rows as plain
  maps, lists of `?` for `IN (...)` and `VALUES`, and the size of the
  chunks a long list of values is bound in."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [next.jdbc.result-set :as rs]))

(def as-maps
  "next.jdbc options returning rows as maps with unqualified, lower-case
  keys (`{:device \"...\" :n 3}`)."
  {:builder-fn rs/as-unqualified-lower-maps})

(def chunk-size
  "Values bound in one statement at most when a list is read or written in
  chunks: well under SQLite's limit on bound parameters."
  400)

(defn placeholders
  "\"?,?,?\": `n` parameters, for `IN (...)`."
  [n]
  (str/join "," (repeat n "?")))

(defn value-rows
  "\"(?, ?),(?, ?)\": `n` rows of `width` parameters, for `VALUES`."
  [n width]
  (str/join "," (repeat n (str "(" (str/join ", " (repeat width "?")) ")"))))

(s/fdef placeholders
  :args (s/cat :n nat-int?)
  :ret  string?)

(s/fdef value-rows
  :args (s/cat :n nat-int? :width pos-int?)
  :ret  string?)
