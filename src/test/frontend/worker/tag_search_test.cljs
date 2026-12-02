(ns frontend.worker.tag-search-test
  (:require [cljs.test :refer [deftest is testing]]
            [frontend.common.search-fuzzy :as fuzzy]))

(deftest fuzzy-search-takes-data-first
  (testing "fuzzy-search scores items, not the query string"
    (let [classes [{:block/title "English"} {:block/title "Japanese"}]
          text (fn [c] (:block/title c))
          matched (fuzzy/fuzzy-search classes "English" {:extract-fn text :limit 10})]
      (is (= ["English"] (mapv :block/title matched))
          "the matching item is returned")
      (is (seq matched) "a non-empty result set is produced"))))
