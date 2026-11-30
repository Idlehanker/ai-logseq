(ns logseq.db-sync.transact-log-facts-test
  "A rejected upload must leave the facts needed to diagnose it in the log."
  (:require [cljs.test :refer [deftest is testing]]
            [logseq.db-sync.worker.handler.sync :as sync]))

(deftest error-log-facts-keeps-nested-ex-info-cause-test
  (let [entity-id :logseq.kv/recycle-last-gc-at
        cause (ex-info (str "Nothing found for entity id " entity-id)
                       {:error :entity-id/missing :entity-id entity-id})
        error (ex-info "tx entry apply failed"
                       {:type :db-sync/tx-entry-failed :successful-tx-ids []}
                       cause)
        facts (#'sync/error-log-facts error)]
    (testing "every level of an ex-info chain is recorded"
      (is (= 2 (count facts))))
    (testing "the failing entity is recorded, not just an opaque object"
      (is (= entity-id (-> facts second :data :entity-id)))
      (is (= :entity-id/missing (-> facts second :data :error)))
      (is (re-find #"Nothing found for entity id" (-> facts second :message))))
    (testing "the rejection envelope is recorded"
      (is (= :db-sync/tx-entry-failed (-> facts first :data :type))))))

(deftest error-log-facts-follows-native-error-cause-test
  (testing "a native js/Error carries .cause, which ex-cause does not read"
    (let [inner (js/Error. "Nothing found for entity id :logseq.kv/recycle-last-gc-at")
          outer (js/Error. "tx entry apply failed")]
      (set! (.-cause outer) inner)
      (let [facts (#'sync/error-log-facts outer)]
        (is (= 2 (count facts))
            (str "cause chain dropped: " (pr-str facts)))
        (is (= "tx entry apply failed" (-> facts first :message)))
        (is (re-find #"Nothing found for entity id" (-> facts second :message)))))))

(deftest error-log-facts-handles-cyclic-cause-test
  (testing "a self-referencing cause does not loop forever"
    (let [a (js/Error. "a")
          b (js/Error. "b")]
      (set! (.-cause a) b)
      (set! (.-cause b) a)
      (let [facts (#'sync/error-log-facts a)]
        (is (<= (count facts) 8))
        (is (= "a" (-> facts first :message)))))))

(deftest tx-entry-log-facts-identifies-the-batch-entry-test
  (let [tx-id (random-uuid)
        facts (#'sync/tx-entry-log-facts {:tx-id tx-id :outliner-op :save-block}
                                         [{:a 1} {:a 2} {:a 3}])]
    (is (= tx-id (:tx-id facts)))
    (is (= :save-block (:outliner-op facts)))
    (is (= 3 (:tx-count facts)))))
