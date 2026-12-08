(ns whiterose.ingest.device-names
  "Names by MAC from the file `WHITEROSE_DEVICE_NAMES_FILE` names, which win
  over Deco nicknames: devices the Deco cannot name (its own units) or names
  of your own. One device per line, its MAC then its name:

      # Deco units
      c0:06:c3:51:a8:54   Main Deco
      60-AB-14-A1-8C-01   Kids' printer

  Blank lines and lines starting with `#` are skipped. The ingest re-reads
  the file on every run, so an edit applies at the next run."
  (:require [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.device.mac :as mac]))

(defn- parse-line
  "[mac name] from a line, or {:problem why}. Never echoes the line."
  [line]
  (let [[m n] (str/split (str/trim line) #"\s+" 2)
        mac   (mac/normalize m)]
    (cond
      (nil? mac)        {:problem "not a MAC address"}
      (str/blank? n)    {:problem "a MAC without a name"}
      :else             [mac (str/trim n)])))

(defn parse
  "{:names {mac name} :problems [\"line 3: not a MAC address\" ...]} from the
  file's text. MACs are normalized; a MAC named twice is a problem."
  [text]
  (reduce (fn [acc [i line]]
            (let [t (str/trim line)]
              (if (or (str/blank? t) (str/starts-with? t "#"))
                acc
                (let [r (parse-line t)
                      n (inc i)]
                  (cond
                    (map? r)                     (update acc :problems conj (str "line " n ": " (:problem r)))
                    (contains? (:names acc) (first r))
                    (update acc :problems conj (str "line " n ": MAC already named above"))
                    :else                        (update acc :names conj r))))))
          {:names {} :problems []}
          (map-indexed vector (str/split-lines (or text "")))))

(defn read-file
  "`parse` of the file at `path`; no path is no names. A file that cannot be
  read is a problem."
  [path]
  (cond
    (str/blank? path)               {:names {} :problems []}
    (not (.canRead (io/file path))) {:names {} :problems ["cannot read the file"]}
    :else                           (parse (slurp path))))

(s/def ::names (s/map-of :whiterose.device.mac/mac string?))
(s/def ::problems (s/coll-of string? :kind vector?))

(s/fdef parse
  :args (s/cat :text (s/nilable string?))
  :ret  (s/keys :req-un [::names ::problems]))
