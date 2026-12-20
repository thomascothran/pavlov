(ns tech.thomascothran.pavlov.search
  (:refer-clojure :exclude [ancestors])
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread-map :as bthread-map]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.search.interner :as interner]
            [tech.thomascothran.pavlov.search.spawn :as spawn])
  #?(:clj (:import [clojure.lang PersistentQueue])))

;; helper functions

(defn- save-bthread-states
  "Save the current state of all bthreads."
  [bp-state]
  (let [name->bthread (:name->bthread bp-state)]
    (into {}
          (map (fn [[name bthread]]
                 (let [bt-state (b/state bthread)]
                   [name bt-state])))
          name->bthread)))

(defn- restore-bthread-states
  "Restore bthread states from a saved snapshot."
  [bp-state saved-states]
  (let [name->bthread (:name->bthread bp-state)]
    (doseq [[name bthread] name->bthread]
      (when (contains? saved-states name)
        (b/set-state bthread (get saved-states name))))
    bp-state))

(defprotocol StateNavigator
  (root [_] "Returns an initial value")
  (succ [_ state] "returns (seq {:state s' :event e})")
  (identifier [_ state] "hash/keyword for caching"))

(defn bfs-seq [nav]
  (letfn [(step [frontier seen]
            (lazy-seq
             (when-let [s (peek frontier)]
               (let [frontier' (pop frontier)
                     sid (identifier nav s)]
                 (if (contains? seen sid)
                   (step frontier' seen)
                   (cons s
                         (step (into frontier' (map :state (succ nav s)))
                               (conj seen sid))))))))]
    (step (conj #?(:clj PersistentQueue/EMPTY
                   :cljs cljs.core/PersistentQueue.EMPTY)
                (root nav)) #{})))

(defn bfs-reduce
  "Breadth-first traversal of NAV.
   f   – (fn [acc state])        ;; combine into an accumulator
   init – initial accumulator
   Returns the final accumulator, or a (reduced …) early-exit value."
  [nav f init]
  (loop [queue (conj #?(:clj PersistentQueue/EMPTY
                        :cljs cljs.core/PersistentQueue.EMPTY)
                     (root nav))
         seen #{}
         acc init]
    (if (seq queue)
      (let [s (peek queue)
            queue (pop queue)
            sid (identifier nav s)]
        (if (contains? seen sid) ; duplicate, skip
          (recur queue seen acc)
          (let [acc' (f acc s)]
            (if (reduced? acc') ; found error → stop
              @acc'
              (recur (reduce conj queue (map :state (succ nav s)))
                     (conj seen sid)
                     acc')))))
      acc))) ; frontier empty → done

(defn dfs-seq [nav]
  (letfn [(step [stack seen]
            (lazy-seq
             (when-let [[s & rest] (seq stack)]
               (let [sid (identifier nav s)]
                 (if (contains? seen sid)
                   (step rest seen)
                   (cons s
                         (step (into (mapv :state (succ nav s)) rest)
                               (conj seen sid))))))))]
    (step [(root nav)] #{})))

(defn dfs-reduce
  "Depth-first traversal of NAV.
     f  – (fn [acc state])      ;; combine into an accumulator
     init – initial accumulator
   Returns  (f ... (f init s0) ... sN)  or a reduced value if
   `f` calls (reduced …) (e.g. when we detect a violation)."
  [nav f init]
  (loop [stack [(root nav)]
         seen #{}
         acc init]
    (if (empty? stack)
      acc
      (let [s (peek stack)
            stack (pop stack)
            sid (identifier nav s)]
        (if (seen sid) ; already explored
          (recur stack seen acc) ; skip
          (let [acc' (f acc s)]
            (if (reduced? acc') ; early exit
              @acc'
              ;; push children lazily, **one at a time**
              (recur (reduce conj stack (map :state (succ nav s)))
                     (conj seen sid)
                     acc')))))))) ; finished

(defn- bids->state-key-bids
  "Drop a bid's `:bthreads` from the state key.

  Spawns happen in the same notification pass that produced the bid: the
  children are registered before the state is returned, so any bid stored in
  `:bthread->bid` has already spawned. Live children are identified by their
  own entries in the saved bthread states, and ended children no longer
  affect behavior. Keeping `:bthreads` would split states that differ only in
  which children a stateless spawner last started.

  This relies on stored bids never being re-read for `:bthreads`. If spawning
  is ever deferred, this must change."
  [bids]
  (update-vals bids
               (fn [bid]
                 (if (and (map? bid) (bid/bthreads bid))
                   (dissoc bid :bthreads)
                   bid))))

(defn- wrapped->state-key
  [wrapped]
  (let [bp-state (get wrapped :bprogram/state)
        saved-states (get wrapped :saved-bthread-states)
        bthread->bid (-> (get bp-state :bthread->bid)
                         bids->state-key-bids)
        last-event-terminal (get-in bp-state [:last-event :terminal])]
    [last-event-terminal saved-states bthread->bid (spawn/error bp-state)]))

(defn- intern-identifier!
  [interner-state wrapped]
  (let [[updated-interner result]
        (interner/intern @interner-state (wrapped->state-key wrapped))]
    (vreset! interner-state updated-interner)
    (:id result)))

(defn- compute-successor-templates
  "Compute path-independent successor templates for a wrapped state.

  Templates cache the event and next scheduler snapshot, but not the caller's
  path, so the same semantic state can be revisited from multiple paths without
  corrupting navigation history.

  A step that reuses a bthread instance leads to a state marked with the
  error; see `tech.thomascothran.pavlov.search.spawn`."
  [interner-state registry wrapped]
  (let [saved-bthread-states (:saved-bthread-states wrapped)
        state (:bprogram/state wrapped)
        bthread->bid (get state :bthread->bid)
        requests-by-priority (get state :requests-by-priority
                                  (get state :bthreads-by-priority))
        branches (selection/prioritized-events requests-by-priority
                                               bthread->bid
                                               (get state :blocks {}))]
    (mapv (fn [event]
            (restore-bthread-states state saved-bthread-states)
            (let [notified (notification/bthreads-to-notify state event)
                  next-state (state/step state event notified)
                  next-state (spawn/mark next-state
                                         (spawn/step-error! registry state
                                                            notified next-state))
                  next-saved-bthread-states (save-bthread-states next-state)]
              {:event event
               :next-state next-state
               :next-saved-bthread-states next-saved-bthread-states
               :next-identifier
               (intern-identifier!
                interner-state
                {:bprogram/state next-state
                 :saved-bthread-states next-saved-bthread-states})}))
          branches)))

(defn- materialize-successors
  "Attach the caller's path to cached successor templates."
  [path successor-templates]
  (mapv (fn [successor-template]
          (let [event (:event successor-template)
                next-state (:next-state successor-template)
                next-saved-bthread-states (:next-saved-bthread-states successor-template)
                next-identifier (:next-identifier successor-template)]
            {:state {:bprogram/state next-state
                     :path (conj path event)
                     :saved-bthread-states next-saved-bthread-states
                     ::identifier next-identifier}
             :event event}))
        successor-templates))

(defn make-navigator
  "Create a StateNavigator for the behavioral program."
  [all-bthreads]
  ;; Initialize the state first, which advances bthreads
  (let [all-bthreads (bthread-map/coerce "search/make-navigator" all-bthreads)
        registry (spawn/make-registry)
        initial-state (state/init all-bthreads)
        initial-state (spawn/mark initial-state
                                  (spawn/init-error! registry all-bthreads
                                                     initial-state))
        ;; Save bthread states AFTER init has advanced them
        saved-initial-states (save-bthread-states initial-state)
        interner-state (volatile! (interner/make))
        initial-identifier (intern-identifier!
                            interner-state
                            {:bprogram/state initial-state
                             :saved-bthread-states saved-initial-states})
        successor-cache (atom {})]
    (reify StateNavigator
      (root [_]
        ;; Wrap state with path tracking and saved bthread states
        {:bprogram/state initial-state
         :path []
         :saved-bthread-states saved-initial-states
         ::identifier initial-identifier})

      (succ [this wrapped]
        (cond
          (spawn/error (:bprogram/state wrapped))
          (let [[e next-state] (spawn/error-successor (:bprogram/state wrapped))
                next-wrapped {:bprogram/state next-state
                              :path (conj (:path wrapped) e)
                              :saved-bthread-states (:saved-bthread-states wrapped)}]
            [{:state (assoc next-wrapped ::identifier
                            (intern-identifier! interner-state next-wrapped))
              :event e}])

          (event/terminal? (get-in wrapped [:bprogram/state :last-event]))
          []

          :else
          (let [path (:path wrapped)
                sid (identifier this wrapped)
                successor-templates (or (get @successor-cache sid)
                                        (let [templates (compute-successor-templates
                                                         interner-state
                                                         registry
                                                         wrapped)]
                                          (swap! successor-cache assoc sid templates)
                                          templates))]
            (materialize-successors path successor-templates))))

      (identifier [_ wrapped]
        (or (::identifier wrapped)
            (intern-identifier! interner-state wrapped))))))
