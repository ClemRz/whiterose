(ns whiterose.web.pages.toolbar
  "The view's toolbar: the range (Day, Week, Month), the day and the way to
  the previous and next one, Last 24 h, the zoom, and the bar colors'
  legend."
  (:require [clojure.string :as str]
            [whiterose.time.period :as period]
            [whiterose.view.axis :as axis]
            [whiterose.view.range :as vr]
            [whiterose.web.ui :as ui :refer [hint]]))

(def ^:private arrow-left (ui/icon "M10 3 5 8l5 5"))

(def ^:private arrow-right (ui/icon "m6 3 5 5-5 5"))

(defn- legend []
  [:span.legend {:role "group" :aria-label "Bar colors"}
   [:span.key [:i.swatch.blocked] "blocked"]
   [:span.key [:i.swatch.allowed] "allowed"]
   (hint "hint-key-other" [:span.key [:i.swatch.other] "other" [:span.wide " (errors, no answer)"]]
         "Errors, and lookups Pi-hole had no answer for")
   (hint "hint-key-nodata" [:span.key [:i.swatch.nodata] "not fetched"]
         "Not fetched from Pi-hole yet, or before whiterose's history starts: never drawn as zero")])

(def ^:private range-names {:day "Day" :week "Week" :month "Month"})

(def ^:private range-titles
  {:day   "A day, minute by minute"
   :week  "A week, Monday to Sunday, hour by hour"
   :month "A month, day by day"})

(defn- range-switch
  "Day, Week, Month: the same view over another range, the current one
  pressed (a link back to its whole range)."
  [{:keys [range]} links]
  (ui/seg-switch :div.seg.ranges "Range"
                 (for [r vr/ranges]
                   {:hint-id  (ui/hint-id "range" r)
                    :query    (get-in links [:ranges r])
                    :label    (range-names r)
                    :title    (range-titles r)
                    :current? (= r range)})))

(defn toolbar
  "The toolbar of view `v`, its legend only when there are `devices`."
  [{:keys [range mode day today zoomed?] :as v} devices {:keys [zone coverage]}]
  (let [links (vr/links v)
        unit  (str/lower-case (range-names range))
        prev  (period/previous-period range day)
        live? (= :last24 mode)]
    [:nav.toolbar {:aria-label "Time range"}
     [:div.when
      (range-switch v links)
      (ui/nav-link (when-not (period/before-history? range prev zone (:fetched-from coverage)) (:prev-day links))
                   arrow-left {:aria-label (str "Previous " unit)})
      [:form.day {:method "get" :action "/"}
       [:input {:type "date" :name "day" :value (str day) :max (str today)
                :aria-label (case range :day "Day" :week "A day of the week to show" :month "A day of the month to show")}]
       (ui/hidden-inputs (vr/day-form-params v))
       [:noscript [:button.btn {:type "submit"} "Go"]]]
      (ui/nav-link (:next-day links) arrow-right {:aria-label (str "Next " unit)})
      (let [last-24h (ui/nav-a :a (:last-24h links)
                               {:class        (str "btn" (when live? (if zoomed? " within" " on")))
                                :aria-current (when (and live? (not zoomed?)) "true")}
                               "Last 24 h")]
        (if (and live? zoomed?)
          (hint "hint-last-24h" last-24h "Zoomed inside the last 24 h: back to all of it")
          last-24h))
      [:span.range (axis/range-label zone (:from v) (:to v))]
      (when zoomed?
        (list (hint "hint-zoom-out" (ui/nav-link (:zoom-out links) "Zoom out" {:data-key "-"})
                    (list "Twice the time span, or press " [:kbd "-"]))
              (hint "hint-reset-zoom" (ui/nav-link (:reset links) "Reset zoom" nil)
                    (if live? "Back to the whole last 24 h" (str "Back to the whole " unit)))))]
     (when (seq devices) (legend))]))
