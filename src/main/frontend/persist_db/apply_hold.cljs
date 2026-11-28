(ns frontend.persist-db.apply-hold
  "Renderer-side hold that keeps a long remote apply from being treated as a dead worker.
   The hold is cleared as soon as that worker process exits."
  (:require [lambdaisland.glogi :as log]))

(def apply-hold-ms (* 15 60 1000))

(defonce *hold-until (atom 0))
(defonce *worker-exited? (atom false))
(defonce *retrigger (atom nil))

(defn hold-until
  []
  @*hold-until)

(defn reset-hold-state!
  []
  (reset! *hold-until 0)
  (reset! *worker-exited? false)
  (reset! *retrigger nil)
  (when (exists? js/window)
    (set! (.-__logseqApplyHoldUntil js/window) 0)
    (set! (.-__logseqWorkerExited js/window) false))
  nil)

(defn worker-exited?
  []
  (or @*worker-exited?
      (and (exists? js/window)
           (true? (.-__logseqWorkerExited js/window)))))

(defn hold-active?
  []
  (let [until (if (exists? js/window)
                (let [window-until (.-__logseqApplyHoldUntil js/window)]
                  (if (number? window-until) window-until @*hold-until))
                @*hold-until)]
    (and (not (worker-exited?))
         (number? until)
         (pos? until)
         (< (js/Date.now) until))))

(defn- mirror-window! []
  (when (exists? js/window)
    (set! (.-__logseqApplyHoldUntil js/window) @*hold-until)
    (set! (.-__logseqWorkerExited js/window) @*worker-exited?)))

(defn note-apply-hold!
  "A worker SSE `logseq-apply-hold` arrived. Skip replacement until this expires
   or the worker process exits."
  []
  (reset! *worker-exited? false)
  (reset! *hold-until (+ (js/Date.now) apply-hold-ms))
  (mirror-window!)
  (log/info :db-sync/apply-hold {:until @*hold-until})
  nil)

(defn clear-hold!
  []
  (reset! *hold-until 0)
  (when (exists? js/window)
    (set! (.-__logseqApplyHoldUntil js/window) 0))
  nil)

(defn note-worker-exited!
  "The worker process is gone. Drop the hold and ask the renderer to recover."
  []
  (reset! *worker-exited? true)
  (reset! *hold-until 0)
  (mirror-window!)
  (when-let [recover @*retrigger]
    (recover))
  nil)

(defn install-retrigger!
  "Remember the latest recovery call so a worker-exit notification can run it
   after the hold has been cleared."
  [recover-fn]
  (reset! *retrigger recover-fn)
  (when (exists? js/window)
    (set! (.-__logseqRetriggerWorkerRecover js/window) note-worker-exited!))
  nil)

(install-retrigger! nil)
