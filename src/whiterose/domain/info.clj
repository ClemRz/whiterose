(ns whiterose.domain.info
  "What a domain is for, from the imported TrackerDB, for the tooltip of a
  device's domain lists. Nothing is sent anywhere: the tooltip's search links
  are only followed when clicked, and are not offered for local names."
  (:require [clojure.string :as str]
            [whiterose.store.trackerdb :as trackerdb]))

(def ^:private local-suffixes [".local" ".lan" ".home" ".internal" ".localdomain" ".localhost"])

(defn domain?
  "Whether `s` looks like a DNS name. Pure."
  [s]
  (boolean (and (string? s) (<= 1 (count s) 253)
                (re-matches #"(?i)[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)*\.?" s))))

(defn local-note
  "What `domain` is when it names something on the home network (a search
  would reveal it), or nil for a public name. Pure."
  [domain]
  (cond
    (str/ends-with? domain ".in-addr.arpa")          "A reverse lookup: a device asking which name an IPv4 address has."
    (str/ends-with? domain ".ip6.arpa")              "A reverse lookup: a device asking which name an IPv6 address has."
    (= domain "_dns.resolver.arpa")                  "A device discovering encrypted DNS (DDR) on its resolver."
    (str/ends-with? domain ".arpa")                  "An infrastructure name (.arpa)."
    (some #(str/ends-with? domain %) local-suffixes) "A name on your local network."
    (not (str/includes? domain "."))                 "A local (single-label) name."
    (re-matches #"[0-9.]+" domain)                   "An IP address."
    :else nil))

(defn parent-domain
  "The registrable domain of `domain` by a simple rule (no public suffix
  list): the last two labels, or three when the second-level label is a
  short one under a country code (`bbc.co.uk`). nil when it is `domain`. Pure."
  [domain]
  (let [labels (str/split domain #"\.")
        n      (count labels)
        keep   (if (and (>= n 3) (= 2 (count (last labels))) (<= (count (nth labels (- n 2))) 3)) 3 2)]
    (when (> n keep)
      (str/join "." (take-last keep labels)))))

(defn info
  "{:domain :parent :local :tracker :source} for `domain`: `:local` explains a
  home-network name (and means: do not offer a web search); `:tracker` is
  what TrackerDB says (nil when it does not list the domain); `:source` the
  loaded TrackerDB ({:imported-at}), nil when none is."
  [ds domain]
  (let [domain (str/lower-case (str/replace domain #"\.$" ""))
        note   (local-note domain)]
    (cond-> {:domain domain
             :source (some-> (trackerdb/import-info ds) (#(hash-map :imported-at (:imported_at %))))}
      note       (assoc :local note)
      (not note) (assoc :parent  (parent-domain domain)
                        :tracker (trackerdb/lookup ds domain)))))
