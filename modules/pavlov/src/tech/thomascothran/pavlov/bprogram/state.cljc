(ns tech.thomascothran.pavlov.bprogram.state
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bthread.proto :as bthread]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection
             :as event-selection]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]))

(defn next-event
  "The winning bid will request a new event"
  [state]
  (let [bthreads-by-priority (get state :bthreads-by-priority)
        bthreads->bid (get state :bthread->bid)
        blocked-event-types (get state :blocks {})]
    (event-selection/prioritized-event
     bthreads-by-priority
     bthreads->bid
     blocked-event-types)))

(defn- merge-event->bthreads
  [previous new]
  (merge-with #(into (or %1 #{}) %2)
              previous new))

(defn- notification-spawned-name->bthread
  "Read the child bthreads emitted by a notification pass.

  This keeps the notification result shape named at the call site so state
  transitions read in terms of lifecycle events rather than raw map keys."
  [notification-results]
  (get notification-results :bthreads))

(defn- notification-parent->child-bthread-names
  "Read the parent-to-child spawn links from a notification pass.

  State uses these links to preserve spawn ordering semantics separately from
  the spawned bthread instances themselves."
  [notification-results]
  (get notification-results :parent->child-bthreads))

(defn- notification-retired-bthread-names
  "Read the bthreads that should be deregistered after a notification pass.

  Notification determines lifecycle outcome for notified bthreads, while state
  owns removing them from registries, indexes, and priority bookkeeping."
  [notification-results]
  (get notification-results :retired-bthreads))

(defn- notification-index-delta
  "Read only the bid/event-index updates from a notification pass.

  Spawn bookkeeping is handled on a separate path, so this helper marks the
  portion of notification output that can be merged directly into state."
  [notification-results]
  (dissoc notification-results
          :bthreads
          :parent->child-bthreads
          :retired-bthreads
          :unchanged-bthreads))

(defn- splice-bthread-priorities
  "Given an existing list of bthread priorities,
  add the child bthreads in directly after their
  parents."
  [bthread-priorities parent->child-bthreads]
  (reduce (fn [acc curr-bthread-name]
            (if-let [child-bthread-names
                     (get parent->child-bthreads
                          curr-bthread-name)]
              (into acc (into [curr-bthread-name] child-bthread-names))
              (conj acc curr-bthread-name)))
          (if (sequential? bthread-priorities) [] #{})
          bthread-priorities))

;; Here, we can put the bthreads in order of priority
(defn- merge-notification-results
  [state {:keys [bthread->bid waits requests blocks]}]
  (-> state
      (update :bthread->bid merge bthread->bid)
      (update :waits merge-event->bthreads waits)
      (update :requests merge-event->bthreads requests)
      (update :blocks merge-event->bthreads blocks)))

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

(defn- update-bthread-registry
  "Merge newly available bthreads into the registry.

  State currently treats registration as additive, whether the bthreads came
  from the initial program definition or from a spawn during execution."
  [state bthreads]
  (update state :name->bthread merge (into {} bthreads)))

(defn- remove-bthread-names-from-priorities
  "Drop bthread names from the priority structure without changing its kind.

  Ordered bprograms must stay ordered vectors, while equal-priority bprograms
  must stay sets."
  [bthreads-by-priority removed-bthread-names]
  (let [removed-bthread-names (or removed-bthread-names #{})]
    (into (if (sequential? bthreads-by-priority) [] #{})
          (remove removed-bthread-names)
          bthreads-by-priority)))

(defn- update-bthread-priorities
  "Apply the current priority bookkeeping for spawned bthreads.

  Priority updates remain separate from registry updates because spawn order is
  a distinct concern from name lookup, and later lifecycle changes will likely
  need to adjust them independently."
  [state spawned-bthreads parent->child-bthreads]
  (if (seq spawned-bthreads)
    (let [spawned-bthread-names (into #{} (map first) spawned-bthreads)]
      (update state
              :bthreads-by-priority
              (fn [bthreads-by-priority]
                (into (if (sequential? bthreads-by-priority) [] #{})
                      (distinct)
                      (-> bthreads-by-priority
                          ;; Keep spawning parents as priority anchors, including
                          ;; a parent that replaces itself under the same name.
                          (remove-bthread-names-from-priorities
                           (reduce disj spawned-bthread-names
                                   (keys parent->child-bthreads)))
                          (splice-bthread-priorities parent->child-bthreads))))))
    state))

(defn- deregister-bthread-names
  "Remove terminated bthreads from all lifecycle-owned state indexes.

  A bthread is not fully gone until it has been removed from lookup by name,
  scheduling priority bookkeeping, active bids, and the event indexes that can
  otherwise keep it reachable on later steps."
  [state retired-bthread-names]
  (let [retired-bthread-names (or retired-bthread-names #{})]
    (if (seq retired-bthread-names)
      (let [bthread->bid (get state :bthread->bid)]
        (-> state
            (update :waits remove-bthread-bids-from-event-index
                    bthread->bid retired-bthread-names :waits)
            (update :requests remove-bthread-bids-from-event-index
                    bthread->bid retired-bthread-names :requests)
            (update :blocks remove-bthread-bids-from-event-index
                    bthread->bid retired-bthread-names :blocks)
            (update :name->bthread #(apply dissoc % retired-bthread-names))
            (update :bthread->bid #(apply dissoc % retired-bthread-names))
            (update :bthreads-by-priority
                    remove-bthread-names-from-priorities
                    retired-bthread-names)))
      state)))

(def ^:private reused-bthread-instance
  :tech.thomascothran.pavlov.bthread/reused-bthread-instance)

(defn- stateless-bthread?
  "A plain map is its own bid and its own state, so it keeps no state of its
  own and the same map may be spawned any number of times.

  Compares by identity rather than with `map?`, because on squint every
  object, including a `reify`, is a map."
  [bthread]
  (or (nil? bthread)
      (identical? bthread (bthread/state bthread))))

(defn- reused-bthread-error
  "A bthread that requests the terminal error event for reusing an instance."
  [child-name parent-name]
  {:request
   #{{:type reused-bthread-instance
      :bthread-name child-name
      :parent parent-name
      :message (str "Bthread " (pr-str child-name)
                    ", spawned by " (pr-str parent-name)
                    ", is an instance that has already been used. "
                    "A bthread in :bthreads must be a new instance each time "
                    "it is spawned, because a reused instance carries on from "
                    "where it was. Create it in a function step, e.g. "
                    "(fn [_] {:bid {:bthreads {" (pr-str child-name)
                    " (make-child)}}}), not in a literal step or a def.")
      :invariant-violated true
      :terminal true}}})

(defn- replace-reused-bthreads
  "Replace each spawned bthread that is not a new instance with a bthread that
  requests a terminal `reused-bthread-instance` error event.

  A new instance has nil state until it is first notified. A spawned instance
  that already has state, or that appears twice in the same spawn, would carry
  on from where it was instead of starting at its first bid."
  [spawned-bthreads parent->child-bthreads]
  (let [seen #?(:clj (java.util.IdentityHashMap.)
                :default (js/Map.))
        seen! (fn [bthread]
                #?(:clj (some? (.put ^java.util.IdentityHashMap seen bthread true))
                   :default (if (.has seen bthread)
                              true
                              (do (.set seen bthread true) false))))
        parent-of (fn [child-name]
                    (some (fn [[parent-name child-names]]
                            (when (contains? child-names child-name)
                              parent-name))
                          parent->child-bthreads))]
    (reduce (fn [spawned [child-name child]]
              (if (or (stateless-bthread? child)
                      (and (nil? (bthread/state child))
                           (not (seen! child))))
                spawned
                (assoc spawned child-name
                       (reused-bthread-error child-name
                                             (parent-of child-name)))))
            spawned-bthreads
            spawned-bthreads)))

(defn- initialize-spawned-bthreads
  "Retire old instances and recursively initialize their spawned replacements.

  Compute child priorities while parent anchors still exist, then remove old
  lifecycle entries before registering children. Retirement applies only to the
  notification pass that produced it, never to a replacement in a later pass.

  A spawned bthread must be a new instance; see `replace-reused-bthreads`."
  [state spawned-bthreads parent->child-bthreads retired-bthread-names]
  (if (seq spawned-bthreads)
    (let [spawned-bthreads (replace-reused-bthreads spawned-bthreads
                                                    parent->child-bthreads)
          notification-results (notification/notify-bthreads!
                                {:name->bthread spawned-bthreads})
          next-spawned-bthreads
          (notification-spawned-name->bthread notification-results)
          next-parent->child-bthreads
          (notification-parent->child-bthread-names notification-results)
          next-retired-bthread-names
          (notification-retired-bthread-names notification-results)
          spawned-bthread-names (into #{} (map first) spawned-bthreads)
          retired-bthread-names (set retired-bthread-names)
          priorities (:bthreads-by-priority
                      (update-bthread-priorities state spawned-bthreads
                                                 parent->child-bthreads))
          state (-> state
                    (deregister-bthread-names
                     (into retired-bthread-names spawned-bthread-names))
                    (update-bthread-registry spawned-bthreads)
                    (assoc :bthreads-by-priority
                           (remove-bthread-names-from-priorities
                            priorities
                            (reduce disj retired-bthread-names spawned-bthread-names)))
                    (merge-notification-results
                     (notification-index-delta notification-results)))]
      (recur state next-spawned-bthreads next-parent->child-bthreads
             next-retired-bthread-names))
    (deregister-bthread-names state retired-bthread-names)))

(defn- update-bthread-bids
  "Rebuild the active bid map for the next state.

  Step updates replace bids for triggered bthreads with the bids reported by the
  current notification pass. Spawned bthreads are initialized separately and
  merged through the spawned-bthread initialization pipeline."
  [state triggered-bthreads notification-bids]
  (-> (get state :bthread->bid)
      (#(apply dissoc % triggered-bthreads))
      (into notification-bids)))

(defn- initial-bthread-priorities
  [named-bthreads]
  (if (map? named-bthreads)
    (into #{} (map first) named-bthreads)
    (into [] (map first) named-bthreads)))

(defn- initial-state
  [named-bthreads]
  {:bthread->bid {}
   :waits {}
   :requests {}
   :blocks {}
   :last-event nil
   :name->bthread (into {} named-bthreads)
   :bthreads-by-priority (initial-bthread-priorities named-bthreads)})

(defn- merge-initial-notification-results
  [state notification-results]
  (merge state
         (notification-index-delta notification-results)))

(defn- initialize-startup-bthreads
  [state notification-results]
  (initialize-spawned-bthreads
   state
   (notification-spawned-name->bthread notification-results)
   (notification-parent->child-bthread-names notification-results)
   (notification-retired-bthread-names notification-results)))

(defn- with-next-event
  [state]
  (assoc state :next-event (next-event state)))

(defn init
  "Initiate the state"
  [named-bthreads]
  (let [state (initial-state named-bthreads)
        notification-results (notification/notify-bthreads! state)]
    (-> state
        (merge-initial-notification-results notification-results)
        (initialize-startup-bthreads notification-results)
        with-next-event)))

(defn- triggered-bthreads
  "Identify the bthreads that advance in response to the current event.

  These names drive all step-time state replacement: event indexes are updated,
  current bids are replaced, and later lifecycle changes will use the same seam
  for deregistration semantics."
  [state event]
  (let [event-type (event/type event)
        waiting (get-in state [:waits event-type])]
    (into (if (set? waiting) waiting (set waiting))
          (notification/requesting-bthreads state event))))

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
  [state event triggered-bthreads unchanged-bthreads
   notification-waits notification-requests notification-blocks]
  (let [bthread->bid (get state :bthread->bid)
        triggered-type (event/type event)
        triggered-request-key #?(:squint triggered-type
                                 :default event)
        unsatisfied-requesters #?(:squint (reduce disj
                                                  (set (get-in state [:requests triggered-type]))
                                                  triggered-bthreads)
                                  :default nil)
        changed-bthreads (if (seq unchanged-bthreads)
                           (reduce disj triggered-bthreads unchanged-bthreads)
                           triggered-bthreads)]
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
    unchanged-bthreads :unchanged-bthreads
    :keys [parent->child-bthreads]}
   state
   event]
  (let [triggered-bthreads (triggered-bthreads state event)
        {:keys [waits requests blocks]}
        (next-event-indexes state
                            event
                            triggered-bthreads
                            unchanged-bthreads
                            notification-waits
                            notification-requests
                            notification-blocks)

        next-bthread->bid
        (update-bthread-bids state
                             triggered-bthreads
                             notification-bids)

        next-state
        (assoc state
               :last-event event
               :waits waits
               :requests requests
               :blocks blocks
               :bthread->bid next-bthread->bid)]
    (-> next-state
        (initialize-spawned-bthreads spawned-bthreads parent->child-bthreads
                                     retired-bthreads)
        with-next-event)))

(defn step
  "Return the next state based on the event"
  [state event]
  (-> (notification/notify-step! state event)
      (assemble-next-state state event)))
