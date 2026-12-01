(ns frontend.components.journal
  (:require [frontend.components.page :as page]
            [frontend.db.hooks :as db-hooks]
            [frontend.state :as state]
            [frontend.ui :as ui]
            [frontend.util :as util]
            [logseq.shui.hooks :as hooks]
            [io.factorhouse.hsx.core :as hsx]))

(defonce ^:private journal-item-height-by-key* (atom {}))

(def ^:private default-journal-height 640)

(def ^:private overscan-px
  "Extra pixels rendered beyond each viewport edge.

  Sized to cover one tall journal row on either side; journal rows are measured
  at up to ~2000px while the viewport is ~650px, so a smaller margin still
  leaves a blank viewport during a fast scroll."
  1600)

(defn- height-estimates
  "Per-index heights for the virtualizer, using each row's measured height when
  one is cached and the default otherwise.

  Without this the virtualizer has no idea how tall an unrendered row is. It
  falls back to a single probe height while rows vary by more than an order of
  magnitude (measured rows here range from ~500px to ~1650px), so the offsets
  it computes for far-off rows drift by thousands of pixels. That drift is what
  leaves a blank viewport after scrolling: the list believes it is showing rows
  that are actually rendered far above or below the visible window."
  [repo journal-uuids]
  (mapv (fn [journal-uuid]
          (or (get @journal-item-height-by-key* [repo journal-uuid])
              default-journal-height))
        journal-uuids))

(defn- journal-placeholder
  []
  [:div.journal-item-placeholder.animate-pulse.p-6
   {:aria-hidden true}
   [:div.h-8.w-48.rounded.bg-secondary]
   [:div.mt-8.h-5.w-full.rounded.bg-secondary]
   [:div.mt-3.h-5.rounded.bg-secondary {:class "w-2/3"}]])

(hsx/defc journal-content
  [journal-uuid]
  (or (page/journal-page journal-uuid {:journals? true})
      (journal-placeholder)))

(defn- row-style
  "Inline min-height for a row that shows a placeholder: its own last
   measured height when one is cached, the default otherwise."
  [cached-height]
  {:min-height (or cached-height default-journal-height)})

(hsx/defc journal-placeholder-item
  "A row during a scroll: a placeholder, hook-free, pinned to the row's last
   measured height so the list stays steady. Subscribes to nothing, so a row
   that scrolls past queues no snapshot load."
  [journal-uuid last?]
  (let [cached-height (get @journal-item-height-by-key* [(state/get-current-repo) journal-uuid])]
    [:div.journal-item.content.relative
     (cond-> {:style (row-style cached-height)}
       last? (assoc :class "journal-last-item"))
     (journal-placeholder)]))

(hsx/defc journal-rendered-item
  "A row that renders its journal. The row is pinned to its cached height
   while its snapshot is still loading and a cached height exists; a settled
   snapshot, `:missing` and `:error` included, releases the pin and lets the
   content set the height. The `ResizeObserver` measures this same box for as
   long as the row is settled and mounted, so the cache holds real row heights,
   content plus the row's padding, and follows the sub-tree as it fills in."
  [journal-uuid last?]
  (let [repo (state/get-current-repo)
        cache-key [repo journal-uuid]
        *item-ref (hooks/use-ref nil)
        cached-height (get @journal-item-height-by-key* cache-key)
        settled? (db-hooks/use-block-prefetch [journal-uuid])
        pinned? (and (not settled?) (some? cached-height))]
    (hooks/use-effect!
     (fn []
       (when-let [node (and settled? (hooks/deref *item-ref))]
         (let [observer
               (js/ResizeObserver.
                #(let [height (js/Math.round
                               (.-height (.getBoundingClientRect node)))]
                   (when (pos? height)
                     (swap! journal-item-height-by-key*
                            assoc cache-key height))))]
           (.observe observer node)
           #(.disconnect observer))))
     [repo journal-uuid settled?])
    [:div.journal-item.content.relative
     (cond-> {:ref *item-ref}
       last? (assoc :class "journal-last-item")
       pinned? (assoc :style (row-style cached-height)))
     (journal-content journal-uuid)]))

(hsx/defc journal-item
  "Render this row's journal once its snapshot has settled enough to paint.

  The decision lives here rather than in the list's `:item-content` callback so
  it can subscribe: reading the snapshot in the callback was not reactive, so a
  row could only leave its placeholder when the parent re-rendered for some
  other reason, and the list leaned on scroll state to poke it."
  [journal-uuid last? scrolling?]
  (let [status (db-hooks/use-block-status journal-uuid)
        ;; `:missing` and `:error` also stop the placeholder: only a block that
        ;; is still loading is worth masking while the list scrolls.
        loading? (= :loading status)]
    (if (or (not loading?) (not scrolling?))
      (journal-rendered-item journal-uuid last?)
      (journal-placeholder-item journal-uuid last?))))

(hsx/defc all-journals
  []
  (let [journal-uuids (vec (db-hooks/use-resource [:journals]))
        [scrolling? set-scrolling!] (hooks/use-state false)
        repo (state/get-current-repo)
        ;; Re-derived whenever a row reports a new measured height, so the
        ;; virtualizer's size tree follows real content instead of drifting.
        estimates (height-estimates repo journal-uuids)]
    (when (seq journal-uuids)
      (if (util/rtc-test-without-virtualization?)
        [:div#journals.h-full
         (map-indexed
          (fn [idx journal-uuid]
            ^{:key (str "journal-" journal-uuid)}
            [journal-item journal-uuid
             (= (inc idx) (count journal-uuids))
             false])
          journal-uuids)]
        [:div#journals.h-full
         (ui/virtualized-list
          {:custom-scroll-parent (util/app-scroll-container-node)
           :data (to-array journal-uuids)
           ;; Render past both viewport edges. Journal rows are tall (a busy day
           ;; measured ~2000px against a ~650px viewport), so without overscan a
           ;; fast scroll leaves the viewport empty until the next row mounts.
           :increase-viewport-by {:top overscan-px :bottom overscan-px}
           :height-estimates estimates
           :compute-item-key (fn [_idx journal-uuid]
                               (str "journal-" journal-uuid))
           :is-scrolling set-scrolling!
           :item-content (fn [idx journal-uuid]
                           (journal-item journal-uuid
                                         (= (inc idx) (count journal-uuids))
                                         scrolling?))})]))))
