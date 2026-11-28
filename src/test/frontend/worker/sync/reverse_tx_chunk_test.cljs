(ns frontend.worker.sync.reverse-tx-chunk-test
  (:require [cljs.test :refer [deftest is]]
            [frontend.worker.sync.apply-txs :as sync-apply]))

(deftest large-reverse-transact-chunks-only-on-the-temp-conn
  (is (= :once (sync-apply/reverse-tx-transact-plan 1 true)))
  (is (= :once (sync-apply/reverse-tx-transact-plan 20000 true)))
  (is (= :chunk (sync-apply/reverse-tx-transact-plan 20001 true)))
  (is (= :chunk (sync-apply/reverse-tx-transact-plan 401789 true)))
  (is (= :fallback (sync-apply/reverse-tx-transact-plan 401789 false)))
  (is (= :once (sync-apply/reverse-tx-transact-plan 10 false))))
