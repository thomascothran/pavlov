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

  Two states are the same node when the same bthreads have equal saved states
  and equal bids. Data that a bthread closed over is not compared. Pass it as
  state instead, e.g. with the `:initial-state` of `b/scenario`.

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
  (:require [tech.thomascothran.pavlov.bthread-map :as bthread-map]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.search.automaton :as automaton]))

;; ---------------------------------------------------------------------------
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

  Two states are the same node when the same bthreads have equal saved states
  and equal bids. Data that a bthread closed over is not compared. Pass it as
  state instead, e.g. with the `:initial-state` of `b/scenario`.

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
  (:require [tech.thomascothran.pavlov.bthread-map :as bthread-map]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.search.automaton :as automaton]))

;; ---------------------------------------------------------------------------
(defn ^:no-doc explore
  "Explore the state space of `bthreads`, for `exploration->lts` or
  `exploration->outline`. Takes the options of `->lts`."
  [bthreads opts]
  (automaton/explore (bthread-map/coerce "graph/->lts" bthreads) opts))

(defn- ->lts-with
  [describe-node {:keys [states edges truncated]}]
  {:root 0
   :nodes (persistent!
           (reduce (fn [nodes state]
                     (assoc! nodes (count nodes) (describe-node state)))
                   (transient {})
                   states))
   :edges edges
   :truncated truncated})

(defn ^:no-doc exploration->lts
  "The LTS of an exploration."
  [exploration]
  (->lts-with automaton/describe exploration))

(defn ^:no-doc exploration->outline
  "The LTS of an exploration, with only `:hot` in each node. Describing every
  node in full can take longer than exploring them."
  [exploration]
  (->lts-with (fn [state] {:hot (automaton/hot? state)}) exploration))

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

  States that differ only in which children a bid last spawned share a node, so
  the bids in `:bthread->bid` leave out `:bthreads`. Live children have entries
  of their own.

  A step function runs once per bthread state and event, and its result is
  reused, so it must be deterministic. Bthreads are told apart by name, state
  and bid, so data that makes one spawned child differ from another belongs in
  its state.

  Options:
    :max-nodes     - Maximum nodes to explore before stopping. Defaults to 100
                     when no options are given, and to no limit otherwise.
    :event-matcher - Optional EventMatcher for `:wait-where` and `:block-where`

  Example:
    (->lts {:a bthread-a :b bthread-b})
    ;; => {:root root-id :nodes {...} :edges [...] :truncated false}

    (->lts bthreads {:max-nodes 100})
    ;; => {:root root-id :nodes {...} :edges [...] :truncated true}"
  ([bthreads] (->lts bthreads {:max-nodes 100}))
  ([bthreads opts]
   (exploration->lts (explore bthreads opts))))
