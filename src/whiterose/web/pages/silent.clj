(ns whiterose.web.pages.silent
  "The silent devices below the cards: seen online in the window, with no
  lookup in it (`whiterose.signal.silent-devices`)."
  (:require [whiterose.device.series :as device-series]
            [whiterose.time :as time]
            [whiterose.web.pages.card :as card]
            [whiterose.web.ui :as ui :refer [hint]]))

(defn- silent-row
  "A silent device: its name, marks, addresses and tags (the card features'
  marks and pills, `whiterose.web.pages.card/parts`), when it was last seen
  online and when it last looked anything up."
  [{:keys [key last-seen last-lookup] :as device} v {:keys [zone features] :as ctx}]
  (let [id    (ui/dom-id "silent-" key)
        draw  #(card/parts features % device (assoc ctx :v v :id id :dated? false))
        pills (draw :pill)]
    [:li {:id id :data-filter (device-series/search-text device)}
     [:div.lead
      [:div.title
       (card/device-name device id :h3.name)
       (draw :mark)]
      (card/sub-line device id)
      (card/merged-line device zone id)
      (when (seq pills)
        [:div.pills pills])]
     [:p.seen
      [:span "Last seen online " [:span.when (ui/nbsp (time/fmt-time zone last-seen))]]
      [:span "Last lookup "
       (if last-lookup
         [:span.when (ui/nbsp (time/fmt-time zone last-lookup))]
         (hint (ui/hint-id id "never") [:span.when "never"] "No lookup from it in whiterose's history"))]]]))

(defn silent-section
  "The devices seen online in the window that sent Pi-hole no lookup in it."
  [devices v ctx]
  (when (seq devices)
    [:section#silent.silent {:aria-labelledby "silent-title"}
     [:h2#silent-title "Silent devices" [:span.count (str " · " (ui/fmt-num (count devices)))]]
     [:p.note "Seen online in this period, but no DNS lookup from them reached Pi-hole. They may use
               hard-coded DNS servers or send DNS somewhere other than Pi-hole, so whiterose cannot see
               what they reach; or they looked nothing up."]
     [:ul (map #(silent-row % v ctx) devices)]]))
