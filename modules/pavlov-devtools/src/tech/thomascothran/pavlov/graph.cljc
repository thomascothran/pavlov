(ns tech.thomascothran.pavlov.graph
  "Labeled Transition System (LTS) construction for behavioral program analysis
  and visualization.

  `->lts` takes a map of `{bthread-name bthread}` and explores reachable states,
  merging states reached via different paths into single nodes so convergence
  and cycles are visible.

  ## Nodes

  In the LTS graph, nodes are bprogram states. Each node includes:

  - the saved state of all active bthreads
  - the bids proffered by bthreads and their priority tiers

  ## Edges & Bid Priority Tiers

  Edges are the events that transition from one state to the next.

  Ordering between competing bids is expressed via numeric `:priority` on bids
  (higher number = higher priority, default `0`) or via
  `tech.thomascothran.pavlov.bthread/with-priority`.

  At each state, selection finds the highest priority tier that has at least
  one unblocked requested event (falling through higher tiers whose bids are
  all blocked or wait-only). All unblocked requested events from bids in that
  winning tier become outgoing branches. Within a single bid, a set `:request`
  branches across all unblocked events in the set, whereas an ordered sequence
  selects its first unblocked event.

  Requiring this namespace also loads `tech.thomascothran.pavlov.defaults`, so
  plain map bthreads, bids, and events work out of the box."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread-map :as bthread-map]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.search.spawn :as spawn])
  #?(:clj (:import [clojure.lang PersistentQueue])))

;; ---------------------------------------------------------------------------
;; State space exploration
;;
;; Bthreads are stateful objects shared by every explored state, so each
;; state carries a snapshot of the bthread states (`saved`) that is restored
;; before stepping from it.

(defn- save-bthread-states
  [name->bthread]
  (persistent!
   (reduce-kv (fn [saved bthread-name bthread]
                (assoc! saved bthread-name (b/state bthread)))
              (transient {})
              name->bthread)))

(defn- restore-bthread-states!
  ([name->bthread saved]
   (run! (fn [[bthread-name bthread]]
           (when (contains? saved bthread-name)
             (b/set-state bthread (get saved bthread-name))))
         name->bthread))
  ([name->bthread saved bthread-names]
   (run! (fn [bthread-name]
           (when (contains? saved bthread-name)
             (b/set-state (get name->bthread bthread-name)
                          (get saved bthread-name))))
         bthread-names)))

(defn- state-key-bids
  "Drop each bid's `:bthreads` from the state key.

  Spawns happen in the same notification pass that produced the bid, so a
  stored bid has already spawned. Live children are identified by their own
  saved states, and keeping `:bthreads` would split states that differ only in
  which children a stateless spawner last started. Returns `bthread->bid`
  itself when no bid spawns, so the key shares structure with the node payload."
  [bthread->bid]
  (if (some (fn [[_ bid]] (and (map? bid) (bid/bthreads bid))) bthread->bid)
    (update-vals bthread->bid
                 (fn [bid]
                   (if (and (map? bid) (bid/bthreads bid))
                     (dissoc bid :bthreads)
                     bid)))
    bthread->bid))

(defn- state-key
  "Identity of an explored state: whether it was entered by a terminal event,
  the bthread snapshots, the current bids, and any reused-instance error."
  [bp-state saved]
  [(get (:last-event bp-state) :terminal)
   saved
   (state-key-bids (:bthread->bid bp-state))
   (spawn/error bp-state)])

(defn- ->node-value
  "Node payload. Excludes path-dependent and non-serializable fields such as
  `:last-event` and `:name->bthread`."
  [bp-state saved]
  (let [bthread->bid (:bthread->bid bp-state)]
    {:bthread->bid bthread->bid
     :bthreads-by-priority (:bthreads-by-priority bp-state)
     :saved-bthread-states saved
     :requests (:requests bp-state)
     :waits (:waits bp-state)
     :blocks (:blocks bp-state)
     :hot (boolean (some bid/hot (vals bthread->bid)))}))

(defn- successors
  "Return [[event next-bp-state next-saved] ...] for every selectable event.

  Stepping only notifies the bthreads woken by the event, so between events
  only those bthreads are restored, and the next snapshot only re-reads them.
  A step that spawns or retires bthreads falls back to a full restore and a
  full snapshot.

  A step that reuses a bthread instance leads to a state marked with the
  error; see `tech.thomascothran.pavlov.search.spawn`."
  [registry bp-state saved]
  (cond
    (spawn/error bp-state)
    (let [[e next-bp-state] (spawn/error-successor bp-state)]
      [[e next-bp-state saved]])

    (event/terminal? (:last-event bp-state))
    []

    :else
    (let [name->bthread (:name->bthread bp-state)
          events (selection/prioritized-events (get bp-state :requests-by-priority
                                                    (:bthreads-by-priority bp-state))
                                               (:bthread->bid bp-state)
                                               ;; Keys are the blocked event types
                                               (:blocks bp-state))]
      (restore-bthread-states! name->bthread saved)
      (loop [events (seq events)
             dirty nil
             out (transient [])]
        (if-let [e (first events)]
          (let [_ (cond
                    (= :all dirty) (restore-bthread-states! name->bthread saved)
                    (some? dirty) (restore-bthread-states! name->bthread saved dirty))
                woken (notification/bthreads-to-notify bp-state e)
                next-bp-state (state/step bp-state e woken)
                next-bp-state (spawn/mark next-bp-state
                                          (spawn/step-error! registry bp-state
                                                             woken next-bp-state))
                [next-saved dirty]
                (if (identical? name->bthread (:name->bthread next-bp-state))
                  [(reduce (fn [m bthread-name]
                             (assoc m bthread-name
                                    (b/state (get name->bthread bthread-name))))
                           saved
                           woken)
                   woken]
                  [(save-bthread-states (:name->bthread next-bp-state)) :all])]
            (recur (next events)
                   dirty
                   (conj! out [e next-bp-state next-saved])))
          (persistent! out))))))

(defn ->lts
  "Return a Labeled Transition System (LTS) for the supplied bthreads.

  Unlike `->graph`, uses state identifiers as node IDs rather than event paths.
  This means states reached via different paths are merged into single nodes,
  making convergence visible in the graph.

  Returns a map with:
    :root      - Identifier of the initial state
    :nodes     - Map of state-identifier -> node data
    :edges     - Vector of {:from id, :to id, :event e}
    :truncated - true if exploration was cut short by limits

  `bthreads` should be a map of `{bthread-name bthread}` (legacy sequences of
  `[bthread-name bthread]` pairs are coerced with `(into {} ...)`).

  Node data contains:
    :bthread->bid        - Map of bthread name to current bid
    :bthreads-by-priority - Descending map of `{priority #{bthread-names}}`
    :saved-bthread-states - Internal bthread state snapshots
    :requests            - Map of requested event -> requesting bthreads
    :waits               - Map of event type -> waiting bthreads
    :blocks              - Map of event type -> blocking bthreads
    :hot                 - True when any active bthread is hot

  Options:
    :max-nodes - Maximum nodes to explore before stopping (default: 1,000)

  Example:
    (->lts {:a bthread-a :b bthread-b})
    ;; => {:root root-id :nodes {...} :edges [...] :truncated false}

    (->lts bthreads {:max-nodes 100})
    ;; => {:root root-id :nodes {...} :edges [...] :truncated true}"
  ([bthreads] (->lts bthreads {:max-nodes 100}))
  ([bthreads {:keys [max-nodes] :as _opts}]
   ;; Breadth-first search that deduplicates states when they are discovered.
   ;; Node ids are dense and assigned in discovery order. A node's payload is
   ;; rewritten each time the node is reached, so the last path to reach it
   ;; wins (states that differ only in `:bthreads` share a node).
   (let [bthreads (bthread-map/coerce "graph/->lts" bthreads)
         registry (spawn/make-registry)
         root-state (state/init bthreads)
         root-state (spawn/mark root-state
                                (spawn/init-error! registry bthreads root-state))
         root-saved (save-bthread-states (:name->bthread root-state))
         !ids (volatile! (transient {}))
         id-of (fn [k] (get @!ids k))
         intern! (fn [k]
                   (let [id (count @!ids)]
                     (vswap! !ids assoc! k id)
                     id))
         root-id (intern! (state-key root-state root-saved))
         over-limit? (fn [nodes] (and max-nodes (>= (count nodes) max-nodes)))
         result (fn [nodes edges truncated?]
                  {:root root-id
                   :nodes (persistent! nodes)
                   :edges (persistent! edges)
                   :truncated truncated?})]
     (loop [queue (conj #?(:clj PersistentQueue/EMPTY
                           :cljs cljs.core/PersistentQueue.EMPTY)
                        [root-id root-state root-saved])
            nodes (transient {})
            edges (transient [])]
       (if-let [[id bp-state saved] (peek queue)]
         (if (over-limit? nodes)
           (result nodes edges true)
           (let [nodes (assoc! nodes id (->node-value bp-state saved))
                 queue (pop queue)
                 succs (successors registry bp-state saved)]
             (if (over-limit? nodes)
               ;; This node reached the limit, so it is not expanded. The
               ;; result is truncated if anything is left unexplored.
               (result nodes edges
                       (boolean
                        (or (seq queue)
                            (some (fn [[_ next-bp-state next-saved]]
                                    (nil? (id-of (state-key next-bp-state next-saved))))
                                  succs))))
               (let [[queue nodes edges]
                     (reduce
                      (fn [[queue nodes edges] [e next-bp-state next-saved]]
                        (let [k (state-key next-bp-state next-saved)
                              known-id (id-of k)
                              to (or known-id (intern! k))]
                          [(if known-id
                             queue
                             (conj queue [to next-bp-state next-saved]))
                           (assoc! nodes to (->node-value next-bp-state next-saved))
                           (conj! edges {:from id :to to :event e})]))
                      [queue nodes edges]
                      succs)]
                 (recur queue nodes edges)))))
         (result nodes edges false))))))
