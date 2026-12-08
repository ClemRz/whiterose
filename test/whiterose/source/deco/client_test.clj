(ns whiterose.source.deco.client-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.source.deco.client :as deco]))

(defn- b64 [s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String s "UTF-8")))

(deftest clients-carry-network-and-group
  (is (= {:mac "60:ab:14:a1:8c:01" :ip "10.0.0.7" :name "A/C" :online? true :connection "wireless"
          :network "iot" :group "616891162"}
         (deco/->client {:mac "60-AB-14-A1-8C-01" :ip "10.0.0.7" :name (b64 "A/C") :online true
                         :wire_type "wireless" :interface "iot" :owner_id "616891162"})))
  (is (nil? (:group (deco/->client {:mac "60-AB-14-A1-8C-01" :owner_id ""})))))

(deftest units-are-named-by-their-nickname
  (is (= "Library" (:name (deco/->node {:mac "m" :custom_nickname (b64 "Library") :nickname "Office"}))))
  (is (= "Office" (:name (deco/->node {:mac "m" :nickname "Office"}))))
  (is (= "m" (:name (deco/->node {:mac "m"})))))

(deftest ssids-by-interface-without-passwords
  (is (= {"main" "home" "guest" "home_guest" "iot" "home_iot"}
         (deco/ssids {:band2_4 {:host {:ssid (b64 "home") :password "x"} :guest {:ssid (b64 "home_guest")}}
                      :band5_1 {:host {:ssid (b64 "home-5g")}}
                      :iot     {:host {:ssid (b64 "home_iot") :password "y"}}})))
  (is (= {} (deco/ssids {}))))
