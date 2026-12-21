(ns tech.thomascothran.pavlov.bprogram.state
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection.defaults :as selection-defaults]))

(defn next-event
  "The winning bid will request a new event"
  [state]
  (selection-defaults/select-event (get state :event-selector) state))

(defn- merge-event->bthreads
  [previous new]
  (merge-with #(into (or %1 #{}) %2)
              previous new))

(defn- merge-notification-results
  [state {:keys [bthread->bid waits requests blocks]}]
  (let [spawned-names (keys bthread->bid)]
    (-> state
        (update :bthread->bid merge bthread->bid)
        (update :waits merge-event->bthreads waits)
        (update :requests merge-event->bthreads requests)
        (update :blocks merge-event->bthreads blocks)
        (update :wait-where-index where-index/update-index nil bthread->bid spawned-names :wait-where)
        (update :block-where-index where-index/update-index nil bthread->bid spawned-names :block-where))))

(defn- bid-events
  "Read the events contributing to one index through the Bid protocol."
  [bid index-key]
  ((case index-key
     :requests bid/request
     :waits bid/wait-on
     :blocks bid/block)
   bid))

(defn- remove-bthread-from-index-key
  "Remove one bthread from one index key's membership set.

  Empty memberships are removed so the blocks index can also serve directly as
  the set of currently blocked event types. Unaffected keys remain structurally
  shared."
  [event->bthreads k bthread-name]
  (if-let [bthread-names (get event->bthreads k)]
    (let [remaining (disj bthread-names bthread-name)]
      (if (seq remaining)
        (assoc event->bthreads k remaining)
        (dissoc event->bthreads k)))
    event->bthreads))

(defn- remove-bthread-bids-from-event-index
  "Remove names only from keys named by their old bids.

  This is the incremental replacement for scanning and reconstructing every
  key in an event index on each transition. `cleared-key` is skipped when
  `clear-key?` is true, because the caller has already removed it."
  ([event->bthreads bthread->bid bthread-names index-key]
   (remove-bthread-bids-from-event-index event->bthreads
                                         bthread->bid
                                         bthread-names
                                         index-key
                                         nil
                                         false))
  ([event->bthreads bthread->bid bthread-names index-key
    cleared-key clear-key?]
   (if (seq event->bthreads)
     (let [key-of (notification/index-key-fn index-key)]
       (reduce (fn [index bthread-name]
                 (if-let [old-bid (get bthread->bid bthread-name)]
                   (reduce (fn [index entry]
                             (let [k (key-of entry)]
                               (if (and clear-key? (= cleared-key k))
                                 index
                                 (remove-bthread-from-index-key
                                  index k bthread-name))))
                           index
                           (bid-events old-bid index-key))
                   index))
               event->bthreads
               bthread-names))
     event->bthreads)))

(defn- deregister-active-bthreads
  "Remove active bthreads being replaced by same-named spawned children from
  all lifecycle-owned state indexes, bids, and priority tiers."
  [state bthread-names]
  (if (seq bthread-names)
    (let [bthread->bid (get state :bthread->bid)]
      (-> state
          (update :waits remove-bthread-bids-from-event-index
                  bthread->bid bthread-names :waits)
          (update :requests remove-bthread-bids-from-event-index
                  bthread->bid bthread-names :requests)
          (update :blocks remove-bthread-bids-from-event-index
                  bthread->bid bthread-names :blocks)
          (update :wait-where-index where-index/update-index
                  bthread->bid nil bthread-names :wait-where)
          (update :block-where-index where-index/update-index
                  bthread->bid nil bthread-names :block-where)
          (update :bthreads-by-priority
                  priority/remove-priorities
                  bthread->bid
                  bthread-names)
          (update :requests-by-priority
                  priority/remove-request-priorities
                  bthread->bid
                  bthread-names)
          (update :name->bthread #(reduce dissoc % bthread-names))
          (update :bthread->bid #(reduce dissoc % bthread-names))))
    state))

(defn- retire-bthread-names
  [state retired-bthread-names]
  (if (seq retired-bthread-names)
    (update state :name->bthread #(reduce dissoc % retired-bthread-names))
    state))

(defn- initialize-spawned-bthreads
  "Remove retired names from `:name->bthread` and recursively initialize any
  spawned replacements.

  Callers (`init` and `assemble-next-state`) have already excluded
  `retired-bthread-names` from `:bthread->bid`, the event indexes, and
  `:bthreads-by-priority`, so retiring them only requires removing them from
  `:name->bthread`. When a spawned child reuses the name of a currently active
  bthread, the old active entry is purged from all indexes before merging the
  replacement. Each spawned child enters the priority tier declared by its own
  initial bid (defaulting to `0`)."
  [state spawned-bthreads retired-bthread-names]
  (let [state (retire-bthread-names state retired-bthread-names)]
    (if (seq spawned-bthreads)
      (loop [state state
             spawned-bthreads spawned-bthreads]
        (let [event-matcher (get state :event-matcher)
              {spawned-bids :bthread->bid
               next-spawned :bthreads
               next-retired :retired-bthreads
               :as notification-results}
              (notification/notify-bthreads!
               (cond-> {:name->bthread spawned-bthreads}
                 (some? event-matcher) (assoc :event-matcher event-matcher)))
              bthread->bid (get state :bthread->bid)
              replaced-active (into []
                                    (filter #(contains? bthread->bid %))
                                    (keys spawned-bthreads))
              live-spawned (if (seq next-retired)
                             (reduce dissoc spawned-bthreads next-retired)
                             spawned-bthreads)
              state (-> state
                        (deregister-active-bthreads replaced-active)
                        (update :name->bthread merge live-spawned)
                        (merge-notification-results notification-results)
                        (update :bthreads-by-priority
                                priority/add-priorities
                                spawned-bids)
                        (update :requests-by-priority
                                priority/add-request-priorities
                                spawned-bids))]
          (if (seq next-spawned)
            (recur state next-spawned)
            state)))
      state)))

(defn- update-bthread-bids
  "Update the active bid map for the next state.

  Retired bthreads are removed and changed active bids in `notification-bids`
  are merged in. Unchanged bthreads keep their existing entries untouched.
  Spawned bthreads are initialized separately and merged through the
  spawned-bthread initialization pipeline."
  [old-bthread->bid retired-bthreads notification-bids]
  (let [bids (if (seq retired-bthreads)
               (reduce dissoc old-bthread->bid retired-bthreads)
               old-bthread->bid)]
    (if (seq notification-bids)
      (merge bids notification-bids)
      bids)))

(defn- validate-bthreads!
  [named-bthreads]
  (when-not (map? named-bthreads)
    (throw (ex-info
            (str "bprogram.state/init requires a map of {bthread-name bthread}. "
                 "Use bid :priority or b/with-priority for ordering, "
                 "or tech.thomascothran.pavlov.bprogram.deprecated.state/init "
                 "for legacy vector collections.")
            {:bthreads named-bthreads}))))

(defn- with-next-event
  [state]
  (assoc state :next-event (next-event state)))

(defn init
  "Initiate the state from a map of `{bthread-name bthread}`.

  Optional `opts` map:
  - `:event-selector` - custom `EventSelector` implementation or
    `(fn [state] event-or-nil)` used to select the next unblocked event
    (defaults to `selection.defaults/default-selector`).
  - `:event-matcher` - custom `EventMatcher` implementation used to validate
    and evaluate `:wait-where` / `:block-where` matchers (defaults to
    `tech.thomascothran.pavlov.event.match/default-matcher`)."
  ([named-bthreads]
   (init named-bthreads nil))
  ([named-bthreads opts]
   (validate-bthreads! named-bthreads)
   (let [event-selector (get opts :event-selector)
         event-matcher (get opts :event-matcher)
         init-state (cond-> {:name->bthread named-bthreads}
                      (some? event-matcher)
                      (assoc :event-matcher event-matcher))
         {:keys [bthread->bid waits requests blocks]
          spawned-bthreads :bthreads
          retired-bthreads :retired-bthreads}
         (notification/notify-bthreads! init-state)]
     (-> (cond-> {:bthread->bid bthread->bid
                  :waits (or waits {})
                  :requests (or requests {})
                  :blocks (or blocks {})
                  :wait-where-index (where-index/index-from-bids bthread->bid :wait-where)
                  :block-where-index (where-index/index-from-bids bthread->bid :block-where)
                  :last-event nil
                  :name->bthread named-bthreads
                  :bthreads-by-priority (priority/init-priorities bthread->bid)
                  :requests-by-priority (priority/init-request-priorities bthread->bid)}
           (some? event-selector)
           (assoc :event-selector event-selector)
           (some? event-matcher)
           (assoc :event-matcher event-matcher))
         (initialize-spawned-bthreads spawned-bthreads retired-bthreads)
         with-next-event))))

(defn- reindex-at-key
  "Add each of `bthread-names` back under `k` when one of its `index-key` bid
  entries is indexed under `k`."
  [event->bthreads bthread->bid bthread-names index-key k]
  (let [key-of (notification/index-key-fn index-key)]
    (reduce (fn [index bthread-name]
              (if (some #(= k (key-of %))
                        (bid-events (get bthread->bid bthread-name) index-key))
                (update index k (fnil conj #{}) bthread-name)
                index))
            event->bthreads
            bthread-names)))

(defn- update-event-index
  "Update one event index for a step.

  `changed-bthreads` have their old memberships replaced by
  `notification-index`. `kept-bthreads` keep theirs. When the triggered key is
  cleared, kept bthreads are added back under it."
  [event->bthreads bthread->bid changed-bthreads kept-bthreads
   notification-index index-key triggered-key clear-triggered-key?]
  (let [event->bthreads (if clear-triggered-key?
                          (dissoc event->bthreads triggered-key)
                          event->bthreads)]
    (cond-> (remove-bthread-bids-from-event-index
             event->bthreads
             bthread->bid
             changed-bthreads
             index-key
             triggered-key
             clear-triggered-key?)
      (seq notification-index)
      (merge-event->bthreads notification-index)

      (and clear-triggered-key? (seq kept-bthreads))
      (reindex-at-key bthread->bid kept-bthreads index-key triggered-key))))

(defn- next-event-indexes
  "Incrementally update only event keys affected by triggered bthreads.

  Old memberships come from the triggered bthreads' previous bids, replacement
  memberships come from the notification delta, and every unrelated index key
  remains structurally shared. Triggered bthreads whose bid did not change
  keep their memberships, apart from the triggered key, which is rebuilt:
  the event type for `:waits`, and the event itself for `:requests`.

  Every bthread under a triggered key was triggered, so clearing the key
  cannot drop a bthread that was not notified. On squint, where requests are
  keyed by type, that does not hold, and the requesters the event did not
  satisfy are kept explicitly."
  [state event changed-bthreads unchanged-bthreads
   notification-waits notification-requests notification-blocks]
  (let [bthread->bid (get state :bthread->bid)
        triggered-type (event/type event)
        triggered-request-key #?(:squint triggered-type
                                 :default event)
        unsatisfied-requesters #?(:squint (-> (set (get-in state [:requests triggered-type]))
                                              (as-> reqs
                                                (reduce disj reqs changed-bthreads)
                                                (reduce disj reqs unchanged-bthreads)))
                                  :default nil)]
    {:waits (update-event-index (get state :waits)
                                bthread->bid
                                changed-bthreads
                                unchanged-bthreads
                                notification-waits
                                :waits
                                triggered-type
                                true)
     :requests (update-event-index (get state :requests)
                                   bthread->bid
                                   changed-bthreads
                                   (if (seq unsatisfied-requesters)
                                     (into (set unchanged-bthreads)
                                           unsatisfied-requesters)
                                     unchanged-bthreads)
                                   notification-requests
                                   :requests
                                   triggered-request-key
                                   true)
     :blocks (update-event-index (get state :blocks)
                                 bthread->bid
                                 changed-bthreads
                                 unchanged-bthreads
                                 notification-blocks
                                 :blocks
                                 triggered-type
                                 false)}))

(defn- assemble-next-state
  "Assemble the next program state from a step notification pass.

  This is the single point where a processed event, the notification delta, and
  any newly initialized child bthreads are combined into the next scheduler
  snapshot."
  [{notification-bids :bthread->bid
    notification-waits :waits
    notification-requests :requests
    notification-blocks :blocks
    retired-bthreads :retired-bthreads
    spawned-bthreads :bthreads
    unchanged-bthreads :unchanged-bthreads}
   state
   event
   triggered-bthreads]
  (let [changed-bthreads (if (seq unchanged-bthreads)
                           (reduce disj triggered-bthreads unchanged-bthreads)
                           triggered-bthreads)
        old-bthread->bid (get state :bthread->bid)
        {:keys [waits requests blocks]}
        (next-event-indexes state
                            event
                            changed-bthreads
                            unchanged-bthreads
                            notification-waits
                            notification-requests
                            notification-blocks)

        next-bthread->bid
        (update-bthread-bids old-bthread->bid
                             retired-bthreads
                             notification-bids)

        next-wait-where-index
        (where-index/update-index (get state :wait-where-index)
                                  old-bthread->bid
                                  next-bthread->bid
                                  changed-bthreads
                                  :wait-where)

        next-block-where-index
        (where-index/update-index (get state :block-where-index)
                                  old-bthread->bid
                                  next-bthread->bid
                                  changed-bthreads
                                  :block-where)

        next-priorities
        (priority/step-priorities (get state :bthreads-by-priority)
                                  old-bthread->bid
                                  notification-bids
                                  changed-bthreads)

        next-request-priorities
        (priority/step-request-priorities
         (or (get state :requests-by-priority)
             (priority/init-request-priorities old-bthread->bid))
         old-bthread->bid
         notification-bids
         changed-bthreads)

        next-state
        (assoc state
               :last-event event
               :waits waits
               :requests requests
               :blocks blocks
               :wait-where-index next-wait-where-index
               :block-where-index next-block-where-index
               :bthread->bid next-bthread->bid
               :bthreads-by-priority next-priorities
               :requests-by-priority next-request-priorities)]
    (-> next-state
        (initialize-spawned-bthreads spawned-bthreads retired-bthreads)
        with-next-event)))

(defn step
  "Return the next state based on the event.

  Optionally accepts a precomputed `triggered-bthreads` collection (as
  returned by `notification/bthreads-to-notify`) to avoid recomputing it when
  the caller already has it."
  ([state event]
   (step state event (notification/bthreads-to-notify state event)))
  ([state event triggered-bthreads]
   (let [triggered-bthreads (if (set? triggered-bthreads)
                              triggered-bthreads
                              (set triggered-bthreads))]
     (-> (notification/notify-step! state event triggered-bthreads)
         (assemble-next-state state event triggered-bthreads)))))
