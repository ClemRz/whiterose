(ns whiterose.web.ui-test
  (:require [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [whiterose.web.ui :as ui]))

(defn- html [hiccup] (str (h/html hiccup)))

(deftest an-icon-is-a-hidden-16-pixel-svg-of-its-paths
  (is (= "<svg aria-hidden=\"true\" class=\"icon\" focusable=\"false\" viewBox=\"0 0 16 16\"><path d=\"m6 3 5 5-5 5\"></path></svg>"
         (html (ui/icon "m6 3 5 5-5 5"))))
  (testing "a class of its own, and paths given as Hiccup drawn as they are"
    (is (= "<svg aria-hidden=\"true\" class=\"icon mark\" focusable=\"false\" viewBox=\"0 0 16 16\"><path d=\"M1 1h2\"></path><path class=\"fill\" d=\"M2 2h1\"></path></svg>"
           (html (ui/icon "mark" ["M1 1h2" [:path.fill {:d "M2 2h1"}]]))))))

(deftest a-nav-link-goes-to-the-view-of-its-query
  (is (= "<a class=\"btn clear\" data-nav=\"\" href=\"/?q=tv\">Clear</a>"
         (html (ui/nav-a :a.btn.clear "?q=tv" "Clear"))))
  (is (= "<a aria-label=\"Next\" class=\"btn\" data-nav=\"\" href=\"/?day=2026-12-02\">›</a>"
         (html (ui/nav-link "?day=2026-12-02" "›" {:aria-label "Next"}))))
  (is (= "<span aria-disabled=\"true\" aria-label=\"Next\" class=\"btn disabled\">›</span>"
         (html (ui/nav-link nil "›" {:aria-label "Next"})))
      "no query: a disabled control, not a link"))

(deftest a-seg-switch-presses-the-current-option-and-hints-each
  (let [out (html (ui/seg-switch :div.seg "Sort devices"
                                 [{:hint-id "hint-a" :query "" :label "A" :title "First"}
                                  {:hint-id "hint-b" :query "?sort=b" :label "B" :title "Second" :current? true}]))]
    (is (= (str "<div aria-label=\"Sort devices\" class=\"seg\" role=\"group\">"
                "<span class=\"hint\"><a aria-describedby=\"hint-a\" class=\"btn\" data-nav=\"\" href=\"/\">A</a>"
                "<span class=\"hint-tip\" id=\"hint-a\" role=\"tooltip\">First</span></span>"
                "<span class=\"hint\"><a aria-current=\"true\" aria-describedby=\"hint-b\" class=\"btn\" data-nav=\"\" href=\"/?sort=b\">B</a>"
                "<span class=\"hint-tip\" id=\"hint-b\" role=\"tooltip\">Second</span></span></div>")
           out))))

(deftest spans-text-says-the-first-three-then-how-many-more
  (let [more #(str "and " % " more")]
    (is (= "" (ui/spans-text [] str ", " more)))
    (is (= "1, 2, 3" (ui/spans-text [1 2 3] str ", " more)) "three: nothing more to say")
    (is (= "1; 2; 3; and 2 more" (ui/spans-text [1 2 3 4 5] str "; " more)))
    (is (= "a, b, c, …" (ui/spans-text [:a :b :c :d] name ", " (constantly "…"))))))

(deftest a-hint-makes-a-non-control-trigger-focusable
  (is (= (str "<span class=\"hint\"><span aria-describedby=\"hint-x\" class=\"you\" tabindex=\"0\">YOU</span>"
              "<span class=\"hint-tip\" id=\"hint-x\" role=\"tooltip\">Yours</span></span>")
         (html (ui/hint "hint-x" [:span.you "YOU"] "Yours"))))
  (is (= "hint-device-86-91-de-5a-d0-f5-tag-0" (ui/hint-id "device-86:91:de:5a:d0:f5" :tag 0))))

(deftest plural-counts-with-thousands-separators
  (is (= "1 lookup" (ui/plural 1 "lookup")))
  (is (= "1,234 lookups" (ui/plural 1234 "lookup")))
  (is (= "2 companies" (ui/plural 2 "company" "companies"))))
