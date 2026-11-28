(ns frontend.worker.sync.pull-retry-test
  "A pull from hello is remembered until pull/ok. 2.0.2 dropped every later pull
  from that same t, so local-tx stayed behind remote-tx (flush-pending skipped)
  when the reply was lost."
  (:require [cljs.test :refer [async deftest is testing]]
            [frontend.worker.shared-service :as shared-service]
            [frontend.worker.state :as worker-state]
            [frontend.worker.sync :as db-sync]
            [frontend.worker.sync.apply-txs :as sync-apply]
            [frontend.worker.sync.assets :as sync-assets]
            [frontend.worker.sync.client-op :as client-op]
            [frontend.worker.sync.handle-message :as sync-handle-message]
            [promesa.core :as p]))

(def ^:private repo "pull-retry-repo")

(defn- open-ws
  [sent]
  #js {:readyState 1
       :send (fn [raw]
               (swap! sent conj (js->clj (js/JSON.parse raw) :keywordize-keys true)))
       :close (fn [] nil)})

(defn- client
  [ws]
  {:repo repo
   :graph-id "graph-1"
   :ws ws
   :send-queue (atom (p/resolved nil))
   :pending-pull-since (atom nil)
   :pending-pull-sent-at (atom nil)
   :inflight (atom [])
   :online-users (atom [])
   :ws-state (atom :open)
   :reconnect (atom {:attempt 0 :timer nil})
   :stale-kill-timer (atom nil)})

(defn- message
  [data]
  (js/JSON.stringify (clj->js data)))

(deftest hello-pull-is-not-repeated-until-the-reply-is-late-test
  (testing "hello local-tx 6 remote-tx 9 sends one pull; the same t is sent again after 30s"
    (async done
           (let [sent (atom [])
                 now (atom 1000000)
                 remote-tx-prev @sync-apply/*repo->latest-remote-tx
                 original-timeout js/setTimeout
                 sync-client (client (open-ws sent))]
             (set! js/setTimeout (fn [_f _ms] #js {:unref (fn [] nil)}))
             (-> (p/with-redefs [client-op/get-local-tx (constantly 6)
                                 sync-apply/pending-txs (fn [& _] [])
                                 sync-apply/enqueue-flush-pending! (fn [& _] nil)
                                 sync-assets/enqueue-asset-sync! (fn [& _] nil)
                                 shared-service/broadcast-to-clients! (fn [& _] nil)
                                 sync-handle-message/now-ms (fn [] @now)]
                   (sync-handle-message/handle-message!
                    repo sync-client (message {:type "hello" :t 9}))
                   (p/let [_ @(:send-queue sync-client)]
                     (is (= [{:type "pull" :since 6}] @sent))
                     (is (= 6 @(:pending-pull-since sync-client)))
                     (sync-handle-message/handle-message!
                      repo sync-client (message {:type "changed" :t 9}))
                     (p/let [_ @(:send-queue sync-client)]
                       (is (= [{:type "pull" :since 6}] @sent)
                           "a second pull from the same t is not sent while the first can still be answered")
                       (reset! now (+ @now sync-handle-message/pull-reply-timeout-ms))
                       (sync-handle-message/handle-message!
                        repo sync-client (message {:type "changed" :t 9}))
                       (p/let [_ @(:send-queue sync-client)]
                         (is (= [{:type "pull" :since 6}
                                 {:type "pull" :since 6}]
                                @sent))))))
                 (p/catch (fn [error] (is false (str error))))
                 (p/finally (fn []
                              (set! js/setTimeout original-timeout)
                              (reset! sync-apply/*repo->latest-remote-tx remote-tx-prev)
                              (done))))))))

(deftest unanswered-pull-timer-sends-the-pull-again-test
  (async done
         (let [sent (atom [])
               now (atom 1000000)
               timers (atom [])
               remote-tx-prev @sync-apply/*repo->latest-remote-tx
               original-timeout js/setTimeout
               sync-client (client (open-ws sent))]
           (set! js/setTimeout (fn [f ms]
                                 (swap! timers conj {:f f :ms ms})
                                 #js {:unref (fn [] nil)}))
           (-> (p/with-redefs [client-op/get-local-tx (constantly 6)
                               sync-apply/pending-txs (fn [& _] [])
                               sync-apply/enqueue-flush-pending! (fn [& _] nil)
                               sync-assets/enqueue-asset-sync! (fn [& _] nil)
                               shared-service/broadcast-to-clients! (fn [& _] nil)
                               sync-handle-message/now-ms (fn [] @now)]
                 (sync-handle-message/handle-message!
                  repo sync-client (message {:type "hello" :t 9}))
                 (p/let [_ @(:send-queue sync-client)]
                   (is (= 1 (count @timers)))
                   (is (= sync-handle-message/pull-reply-timeout-ms (:ms (first @timers))))
                   (reset! now (+ @now sync-handle-message/pull-reply-timeout-ms))
                   ((:f (first @timers)))
                   (p/let [_ @(:send-queue sync-client)]
                     (is (= [{:type "pull" :since 6}
                             {:type "pull" :since 6}]
                            @sent)))))
               (p/catch (fn [error] (is false (str error))))
               (p/finally (fn []
                            (set! js/setTimeout original-timeout)
                            (reset! sync-apply/*repo->latest-remote-tx remote-tx-prev)
                            (done)))))))

(deftest pull-ok-makes-the-retry-timer-a-no-op-test
  (async done
         (let [sent (atom [])
               now (atom 1000000)
               timers (atom [])
               remote-tx-prev @sync-apply/*repo->latest-remote-tx
               original-timeout js/setTimeout
               sync-client (client (open-ws sent))]
           (set! js/setTimeout (fn [f ms]
                                 (swap! timers conj {:f f :ms ms})
                                 #js {:unref (fn [] nil)}))
           (-> (p/with-redefs [client-op/get-local-tx (constantly 6)
                               sync-apply/pending-txs (fn [& _] [])
                               sync-apply/enqueue-flush-pending! (fn [& _] nil)
                               sync-assets/enqueue-asset-sync! (fn [& _] nil)
                               shared-service/broadcast-to-clients! (fn [& _] nil)
                               sync-handle-message/now-ms (fn [] @now)]
                 (sync-handle-message/handle-message!
                  repo sync-client (message {:type "hello" :t 9}))
                 (p/let [_ @(:send-queue sync-client)]
                   (sync-handle-message/handle-message!
                    repo sync-client (message {:type "pull/ok" :t 6 :txs []}))
                   (is (nil? @(:pending-pull-since sync-client)))
                   (is (nil? @(:pending-pull-sent-at sync-client)))
                   (reset! now (+ @now sync-handle-message/pull-reply-timeout-ms))
                   ((:f (first @timers)))
                   (p/let [_ @(:send-queue sync-client)]
                     (is (= [{:type "pull" :since 6}] @sent)))))
               (p/catch (fn [error] (is false (str error))))
               (p/finally (fn []
                            (set! js/setTimeout original-timeout)
                            (reset! sync-apply/*repo->latest-remote-tx remote-tx-prev)
                            (done)))))))

(deftest ws-close-lets-the-next-pull-through-test
  (async done
         (let [sent (atom [])
               now (atom 1000000)
               remote-tx-prev @sync-apply/*repo->latest-remote-tx
               original-timeout js/setTimeout
               closed-ws #js {:readyState 3 :close (fn [] nil)}
               sync-client (client closed-ws)
               prev-client @worker-state/*db-sync-client]
           (reset! (:pending-pull-since sync-client) 6)
           (reset! (:pending-pull-sent-at sync-client) 1)
           (reset! worker-state/*db-sync-client sync-client)
           (set! js/setTimeout (fn [_f _ms] #js {:unref (fn [] nil)}))
           (-> (p/with-redefs [client-op/get-local-tx (constantly 6)
                               sync-apply/pending-txs (fn [& _] [])
                               sync-apply/enqueue-flush-pending! (fn [& _] nil)
                               sync-assets/enqueue-asset-sync! (fn [& _] nil)
                               shared-service/broadcast-to-clients! (fn [& _] nil)
                               sync-handle-message/now-ms (fn [] @now)]
                 (#'db-sync/attach-ws-handlers! repo sync-client closed-ws "ws://127.0.0.1:8787/sync/graph-1")
                 ((.-onclose closed-ws) #js {})
                 (is (nil? @(:pending-pull-since sync-client)))
                 (let [sync-client' (assoc sync-client :ws (open-ws sent))]
                   (sync-handle-message/handle-message!
                    repo sync-client' (message {:type "changed" :t 9}))
                   (p/let [_ @(:send-queue sync-client')]
                     (is (= [{:type "pull" :since 6}] @sent)))))
               (p/catch (fn [error] (is false (str error))))
               (p/finally (fn []
                            (set! js/setTimeout original-timeout)
                            (reset! worker-state/*db-sync-client prev-client)
                            (reset! sync-apply/*repo->latest-remote-tx remote-tx-prev)
                            (done)))))))
