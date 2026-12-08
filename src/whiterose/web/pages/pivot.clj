(ns whiterose.web.pages.pivot
  "The bar above a pivot's cards: the devices that reach its domain or
  company, and what their traces count."
  (:require [whiterose.time :as time]
            [whiterose.view-range :as vr]
            [whiterose.web.ui :as ui]))

(defn pivot-verb
  "\"looked up example.com\" or \"reached Google\"."
  [{:keys [target name]}]
  (str (if (:domain target) "looked up " "reached ") name))

(defn pivot-bar
  "What a pivot shows: the devices that reach its target, how many, the way
  back to every device, and what its traces count."
  [v {:keys [target name known? log-from]} devices {:keys [zone]}]
  [:div.pivot
   [:h2.pivot-what
    (if (:domain target)
      (list "Devices that looked up " [:span.target name])
      (list "Devices that reached " name))
    [:span.count (str " · " (ui/plural (count devices) "device"))]]
   (ui/nav-a :a.btn.clear (vr/query v dissoc :domain :company) "All devices")
   (if known?
     [:p.note (str "Each trace counts only the lookups of "
                   (if (:domain target) "this domain" (str "the domains TrackerDB lists for " name))
                   ". First and last are since whiterose's records began.")]
     [:p.note (str "“" name "” is not a company in the loaded TrackerDB.")])
   (when (or (nil? log-from) (< (first (:base v)) log-from))
     [:p.note (if log-from
                (str "Lookups before " (time/fmt-time zone log-from)
                     " are kept as daily counts only: their minutes are hatched.")
                "No lookup is kept to the minute: the traces are hatched.")])])
