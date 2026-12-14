(ns whiterose.web.pages.breakdown
  "A device's open domains panel: the selected bar, what it did for the
  first time, its blocked and allowed domains, and the home devices it
  looked up or was looked up by. Its four lists of domains and companies
  carry what `js/domain-lists.js` orders and filters them by: each row's
  place, name, lookups, site and company (`list-row`)."
  (:require [clojure.string :as str]
            [whiterose.domain.info :as domain-info]
            [whiterose.signal.lan-lookups :as lan-lookups]
            [whiterose.time :as time]
            [whiterose.time.period :as period]
            [whiterose.view.range :as vr]
            [whiterose.web.ui :as ui :refer [fmt-num hint plural]])
  (:import (java.time LocalDate ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(defn first-time
  "When a first sighting was: the minute, or only the day once the raw log
  no longer has it."
  [zone {:keys [at exact?]}]
  (if exact?
    (time/fmt-time zone at)
    (time/fmt-day zone at)))

(defn- new-mark
  "The mark on a domain first looked up in the window, its hint `id`."
  [zone sighting id]
  (hint id [:span.new "NEW"] (str "First looked up by this device " (first-time zone sighting))
        {:class "new-hint"}))

(defn- domain-name
  "A domain in a list: a link to the devices that look it up (the pivot),
  which also opens its card (`js/domain-tip.js`). A name that is not a DNS
  name cannot be pivoted to, so it is only focusable, for its card."
  [v domain]
  (if (domain-info/domain? domain)
    (ui/nav-a :a.domain (vr/pivot-query v {:domain domain}) domain)
    [:span.domain {:tabindex "0"} domain]))

(defn- site
  "The site a domain groups under: its registrable domain, or itself."
  [domain]
  (if (domain-info/domain? domain)
    (or (domain-info/parent-domain (str/lower-case domain)) (str/lower-case domain))
    domain))

(defn list-row
  "The `data-*` of a row of a domain list, for `js/domain-lists.js`: its
  place `i` as listed, `name`, lookups `n`, and for a domain its site and
  its company's name, or for a company the domain it was reached `via`."
  [i {:keys [name n domain company via]}]
  (cond-> {:data-i i :data-name name :data-n n}
    domain  (assoc :data-site (site domain))
    company (assoc :data-company company)
    via     (assoc :data-via via)))

(defn- domain-items
  "The `<li>`s of a verdict's domains; `firsts` ({domain sighting}) are
  marked new, their hints' ids starting with `id`, and `names` ({company-id
  name}) name their companies."
  [v domains firsts names zone id]
  (map-indexed (fn [i {:keys [domain company] n :count}]
                 [:li (list-row i {:name domain :n n :domain domain :company (get names company)})
                  (domain-name v domain)
                  (when-let [f (get firsts domain)] (new-mark zone f (ui/hint-id id i)))
                  [:span.n (fmt-num n)]])
               domains))

(defn- domain-list
  "One verdict's column of a breakdown. Reverse lookups (address to name)
  fold into one expandable line."
  [v verdict title {:keys [domains requests] n-domains :count} firsts names zone]
  (let [listed             (count domains)
        {rev true named false} (group-by #(lan-lookups/reverse-lookup? (:domain %)) domains)]
    [:div.domains {:data-list "domains" :data-heading title}
     [:h3 [:i {:class (str "swatch " verdict)}] title
      [:span.count (str " · " (plural n-domains "domain") " · " (plural requests "lookup"))]]
     (if (seq domains)
       [:ol (domain-items v named firsts names zone (str "new-" verdict))
        (when (seq rev)
          [:li.reverse
           [:details
            [:summary [:span (ui/caret false) (str "Reverse lookups (address → name) · " (fmt-num (count rev)))]
             [:span.n (fmt-num (reduce + (map :count rev)))]]
            [:ol (domain-items v rev firsts names zone (str "new-" verdict "-reverse"))]]])]
       [:p.none "None."])
     (when (> n-domains listed)
       [:p.more (str "and " (plural (- n-domains listed) "more domain") ", "
                     (plural (- requests (reduce + (map :count domains))) "lookup"))])]))

(defn- when-text
  "\"Dec 2 10:50\", or \"Dec 2 10:50–11:05\" for a span."
  [zone first-at last-at]
  (let [z #(time/zoned zone %)]
    (if (< (- last-at first-at) 60)
      (time/fmt-time zone first-at)
      (str (time/fmt-time zone first-at) "–"
           (if (= (.toLocalDate ^ZonedDateTime (z first-at)) (.toLocalDate ^ZonedDateTime (z last-at)))
             (.format ^DateTimeFormatter time/hm (z last-at))
             (time/fmt-time zone last-at))))))

(defn- lan-list
  "One direction of a device's home-network lookups: `side` is :to (devices it
  looked up) or :from (devices that looked it up). With `all-approximate?`,
  the rows leave out their own \"(probably)\": a note above says it once."
  [title edges side zone all-approximate?]
  [:div.domains
   [:h3 title [:span.count (str " · " (plural (count edges) "device"))]]
   (if (seq edges)
     [:ol (map-indexed
           (fn [i {:keys [ip count first last] :as e}]
             (let [who (get e (if (= side :to) :to-name :from-name))]
               [:li [:span.who (or who "Unknown device")
                     (when (and who (:approximate? e) (not all-approximate?))
                       (list " "
                             (hint (ui/hint-id "probably" side i) [:span.ip "(probably)"]
                                   "No IP history covers that moment: the device that used this address closest in time")))
                     [:span.ip {:data-copy ip} (str " " ip)]]
                [:span.n (str (when-text zone first last) " · " (fmt-num count) "×")
                 [:span.vh (str " " (if (= 1 count) "lookup" "lookups"))]]]))
           edges)]
     [:p.none "None."])])

(defn- lan-section
  [looked-up looked-up-by zone]
  (let [edges   (concat looked-up looked-up-by)
        named   (filter #(or (:to-name %) (:from-name %)) edges)
        approx? (and (seq named) (every? :approximate? named))]
    (if (empty? edges)
      [:p.lan-none "No home devices looked up by or looking up this device in this window."]
      [:div.lan-lookups
       (when approx?
         [:p.note "(approximate) No IP history covers these moments: each name is the device that used the address closest in time."])
       [:div.lists
        (lan-list "Home devices it looked up" looked-up :to zone approx?)
        (lan-list "Looked up by" looked-up-by :from zone approx?)]
       [:p.note "Lookups of home addresses (who is 192.168.x.y?) other than its own: a device reaching
                for another one, or mapping the network. Intent, not traffic."]])))

(def ^:private firsts-limit
  "First sightings listed per kind in a breakdown."
  100)

(def ^:private verdict-words
  {:blocked        "blocked"
   :allowed        "allowed"
   :other          "other (error, no answer)"
   :partly-blocked "partly blocked"})

(defn- verdict-mark
  "A first sighting's verdict as a swatch, named for screen readers, its hint
  `id` saying whether it is its first lookup's, or its first day's once the
  raw log no longer has it."
  [{:keys [verdict exact?]} id]
  (let [words (verdict-words verdict)]
    (hint id [:i {:class (str "swatch " (name verdict)) :role "img" :aria-label words}]
          (str (if exact? "First lookup " "First day ") words))))

(defn- first-list
  "One kind of first sighting in a breakdown: [:li]s of `items` by `label`,
  each after its verdict, whose hint ids start with `id`; `row` is what
  `list-row` takes of an item, `kind` what the list holds (\"domains\" or
  \"companies\"), `limit` how many it lists (nil: all)."
  [title kind items label row limit zone id]
  [:div.domains {:data-list kind :data-heading title}
   [:h3 title [:span.count (str " · " (fmt-num (count items)))]]
   [:ol (map-indexed (fn [i {n :count :as item}]
                       [:li (list-row i (row item))
                        [:span.first (verdict-mark item (ui/hint-id id i)) (label item)]
                        [:span.n (str (first-time zone item) " · " (fmt-num n) "×")
                         [:span.vh (if (= 1 n) " lookup" " lookups")]]])
                     (cond->> items limit (take limit)))]
   (when (and limit (> (count items) limit))
     [:p.more (str "and " (fmt-num (- (count items) limit)) " more")])])

(defn- firsts-section
  "What the device did for the first time in the window: joined the network,
  looked up domains, reached TrackerDB companies, each list cut to `limit`
  (nil: all)."
  [{:keys [domains companies device records-began?]} names v zone limit]
  (list
   (when records-began?
     [:p.note "whiterose's records begin in this window: what a device did in their first 24 hours
               is not marked new, as it was most likely there before."])
   (when device
     [:p.first-device [:span.new "NEW"] (str " First seen on the network " (time/fmt-time zone device))])
   (when (or (seq domains) (seq companies))
     [:div.firsts
      [:div.lists
       (first-list "First looked up" "domains" domains
                   (fn [{:keys [domain]}] (domain-name v domain))
                   (fn [{:keys [domain company] n :count}] {:name domain :n n :domain domain :company (get names company)})
                   limit zone "first-domain")
       (first-list "Companies first reached" "companies" companies
                   (fn [{:keys [name domain company]}]
                     [:span.who
                      (hint (ui/hint-id "company" company)
                            (ui/nav-a :a (vr/pivot-query v {:company company}) name)
                            (str "Devices that reached " name))
                      [:span.ip (str " via " domain)]])
                   (fn [{:keys [name domain] n :count}] {:name name :n n :company name :via domain})
                   limit zone "first-company")]])))

(def ^:private order-icon
  "Lines shortening downwards, a funnel's shape: order and filter."
  (ui/icon "M2.5 4h11M4.5 8h7M6.5 12h3"))

(def ^:private orders
  "The orders of the lists, the first as the server lists them."
  [["listed" "As listed"] ["busiest" "Busiest"] ["az" "A–Z"] ["site" "Site"] ["company" "Company"]])

(defn- cut?
  "Whether one of the lists of `domains` and `firsts` is cut to its first
  rows."
  [domains firsts]
  (or (> (:count (:blocked domains) 0) (count (:domains (:blocked domains))))
      (> (:count (:allowed domains) 0) (count (:domains (:allowed domains))))
      (> (count (:domains firsts)) firsts-limit)
      (> (count (:companies firsts)) firsts-limit)))

(defn- list-tools
  "The control that orders and filters the four lists at once, in the
  page only (`js/domain-lists.js`): without JavaScript it is hidden
  (`needs-js`) and the lists stay as listed. When a list is cut, it is
  `data-cut` and the page fetches every row (`GET /domain-lists`) to order
  and filter, again when `lists-key` changes; its status line says while it
  does, or when it could not. The `<template>` holds the caret of the groups
  it draws."
  [domains firsts lists-key]
  (let [pop "list-tools-pop"]
    [:div.list-tools.needs-js (when (cut? domains firsts) {:data-cut "true" :data-lists-key lists-key})
     (hint "hint-list-tools"
           [:button.btn.tools-toggle {:type "button" :aria-expanded "false" :aria-controls pop
                                      :aria-label "Order and filter the lists"}
            order-icon]
           "Order and filter the lists")
     [:div.tools-pop {:id pop :hidden true :role "group" :aria-label "Order and filter the lists"}
      [:fieldset.orders
       [:legend "Order"]
       (for [[value label] orders]
         [:label [:input {:type "radio" :name "list-order" :value value :checked (= "listed" value)}] label])]
      [:input.list-filter {:type "search" :placeholder "Domain or company" :aria-label "Filter the lists by domain or company"
                           :autocomplete "off" :spellcheck "false"}]
      [:p.cut {:role "status" :hidden true}]
      [:template.caret (ui/caret false)]]]))

(defn- verdict-lists
  "The blocked and allowed lists side by side, the domains first looked up
  in `firsts` marked new."
  [domains firsts names v zone]
  (let [by-domain (into {} (map (juxt :domain identity)) (:domains firsts))]
    [:div.lists
     (domain-list v "blocked" "Blocked" (:blocked domains) by-domain names zone)
     (domain-list v "allowed" "Allowed" (:allowed domains) by-domain names zone)]))

(defn- bar-text
  "A selected bar or range of bars: its days (\"Dec 2\", \"Dec 2–Dec 4\")
  when it is whole days, else its start and end and how long it lasts
  (\"Dec 2 10:00–11:00 (1 h)\")."
  [zone from to]
  (let [{:keys [days spans]} (period/split-days zone from to)
        day   #(.format ^DateTimeFormatter time/short-day (LocalDate/parse %))
        span  (- to from)]
    (if (and (seq days) (empty? spans))
      (if (= 1 (count days)) (day (first days)) (str (day (first days)) "–" (day (peek days))))
      (str (when-text zone from (if (> span 60) to from))
           (when (> span 60)
             (if (and (>= span 3600) (zero? (mod span 3600)))
               (str " (" (quot span 3600) " h)")
               (str " (" (quot span 60) " min)")))))))

(defn breakdown-panel
  "The open device's domains panel (`whiterose.web.handlers` loads its
  `breakdown`) for view `v`."
  [{:keys [domains firsts company-names lists-key log-from from to looked-up looked-up-by daily? lost? untyped? since]} v zone]
  [:div.breakdown
   (list-tools domains firsts lists-key)
   (when (:sel v)
     [:p.selection
      [:span (str "Bar " (bar-text zone from to) " only")]
      (ui/nav-a :a.btn.clear (:unsel (vr/links v)) "Whole window")])
   (when lost?
     [:p.note (if daily?
                (str "Lookups before " (time/fmt-time zone log-from) " are kept as daily counts only: domains are"
                     " listed for this window's whole days, not for the hours around them.")
                (str "Domains are kept for the configured retention; lookups before "
                     (time/fmt-time zone log-from) " are no longer listed."))])
   (when untyped?
     [:p.note (str "PTR lookups are told apart from " (time/fmt-time zone since)
                   " on: domains of the days before it are not listed under Names only.")])
   (firsts-section firsts company-names v zone firsts-limit)
   (verdict-lists domains firsts company-names v zone)
   (lan-section looked-up looked-up-by zone)])

(defn domain-lists
  "The open device's four lists (`whiterose.web.handlers` loads them uncut)
  for view `v`, every row listed: what `js/domain-lists.js` orders and
  filters in place of the panel's cut lists, taking each list's `<ol>` by
  its heading."
  [{:keys [domains firsts company-names]} v zone]
  [:div.breakdown
   (firsts-section firsts company-names v zone nil)
   (verdict-lists domains firsts company-names v zone)])
