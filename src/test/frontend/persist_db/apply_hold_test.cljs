(ns frontend.persist-db.apply-hold-test
  (:require [cljs.test :refer [deftest is]]
            [frontend.persist-db.apply-hold :as apply-hold]))

(deftest hold-stays-inactive-until-the-worker-asks-for-it
  (apply-hold/reset-hold-state!)
  (is (false? (apply-hold/hold-active?)))
  (apply-hold/note-apply-hold!)
  (is (true? (apply-hold/hold-active?)))
  (is (false? (apply-hold/worker-exited?)))
  (apply-hold/clear-hold!)
  (is (false? (apply-hold/hold-active?))))

(deftest worker-exit-clears-the-hold-and-retriggers-recovery
  (let [calls (atom 0)]
    (apply-hold/reset-hold-state!)
    (apply-hold/install-retrigger! #(swap! calls inc))
    (apply-hold/note-apply-hold!)
    (is (true? (apply-hold/hold-active?)))
    (apply-hold/note-worker-exited!)
    (is (true? (apply-hold/worker-exited?)))
    (is (false? (apply-hold/hold-active?)))
    (is (= 1 @calls))))
