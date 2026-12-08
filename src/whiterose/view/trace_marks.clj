(ns whiterose.view.trace-marks
  "The one format of the marks a device's trace draws, as `<wr-chart>`
  reads them from its data attributes (`data-picks`, `data-unusual`,
  `data-quiet`, `data-retries`): entries joined by `;`, the fields of an
  entry by `|`, its label last (\"from|to|label;...\" for a span,
  \"at|kind|label;...\" for a pick). `js/chart/marks.js` reads them back with
  `parsePicks` and `parseSpans`.

  A field never holds a separator: each `;` or `|` in it is written as a
  space, so a label cannot split its entry. Pure."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]))

(defn- field [x]
  (str/replace (if (keyword? x) (name x) (str x)) #"[;|]" " "))

(defn encode
  "The attribute value of `entries`, each a sequence of fields (numbers,
  keywords by name, strings): \"1|2|a label;3|4|another\"; \"\" for none."
  [entries]
  (str/join ";" (map #(str/join "|" (map field %)) entries)))

(defn encode-spans
  "The attribute value of `spans` ({:from :to}), each labeled by `label`
  (a function of the span): \"from|to|label;...\"."
  [label spans]
  (encode (map (juxt :from :to label) spans)))

(s/def ::field (s/or :number number? :keyword keyword? :string string?))
(s/def ::from number?)
(s/def ::to number?)

(s/fdef encode
  :args (s/cat :entries (s/coll-of (s/coll-of ::field)))
  :ret  string?)

(s/fdef encode-spans
  :args (s/cat :label ifn? :spans (s/coll-of (s/keys :req-un [::from ::to])))
  :ret  string?)
