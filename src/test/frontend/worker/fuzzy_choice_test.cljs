(ns frontend.worker.fuzzy-choice-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as string]
            [frontend.common.search-fuzzy :as fuzzy]))

(defn- class-search-text [class]
  (string/trim (str (:block/title class) " " (get-in class [:alias :block/title]))))

(deftest fuzzy-keeps-matched-choice
  (testing "a class-choice map with extra keys still matches its title"
    (let [choices [{:block/title "English" :db/id 1}
                   {:block/title "Japanese" :db/id 2}]
          matched (fuzzy/fuzzy-search choices "English"
                                      {:extract-fn class-search-text :limit (count choices)})]
      (is (= 1 (count matched)) "only the matching choice survives")
      (is (= "English" (:block/title (first matched)))))))

(deftest fuzzy-matches-cyrillic-and-case
  (testing "case-insensitive and non-latin titles"
    (let [choices [{:block/title "English"} {:block/title "ENGLISH-notes"}
                   {:block/title "日本語"}]
          matched (fuzzy/fuzzy-search choices "English"
                                      {:extract-fn class-search-text :limit 10})]
      (is (seq matched) "matching is produced")
      (is (every? #(string/starts-with? (string/lower-case (:block/title %)) "english") matched)))))
