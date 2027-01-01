(ns tech.thomascothran.pavlov.graph-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.set]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.model.check.liveness :as liveness]
            [tech.thomascothran.pavlov.nav :as pnav]
            [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]))

(defn make-bthreads-two-step
  []
  {:first (b/bids [{:request #{:a}}
                   {:request #{:b}}])})

(defn make-branching-bthreads
  []
  {:chooser (b/bids [{:request #{:branch/a :branch/b :branch/c}}])
   :branch-b (b/on :branch/b (constantly {:request #{:branch/b-1}}))
   :branch-c-advance (b/on :branch/c (constantly {:request #{:branch/c-1}}))
   :branch-c-finish (b/on :branch/c-1 (constantly {:request #{:branch/c-2}}))})

(defn make-bthreads-simple-linear
  "Create a single bthread that requests :a then :b then completes."
  []
  {:simple (b/bids [{:request #{:a}}
                    {:request #{:b}}])})

(defn make-bthreads-simple-branch
  "Create a bthread that requests either :a or :b (branching choice)."
  []
  {:chooser (b/bids [{:request #{:a :b}}])})

(defn make-bthreads-branch-and-converge
  "Create bthreads that branch on :a/:b then converge to same state."
  []
  {:brancher (b/bids [{:request #{:a :b}}]) ;; offers :a or :b
   :finisher (b/bids [{:wait-on #{:a :b}} ;; waits for either
                      {:request #{:done}}])})

(defn make-bthreads-post-convergence-branch
  "Branch, converge, then branch again."
  []
  {:brancher (b/bids [{:request #{:a :b}}]) ;; first branch
   :post-converge (b/bids [{:wait-on #{:a :b}} ;; wait for first branch
                           {:request #{:x :y}}])})

(defn make-bthreads-cycle
  "Create a bthread that infinitely loops requesting :a."
  []
  {:looper (b/repeat {:request #{:a}})})

(defn make-bthreads-many-steps
  "Create a bthread that goes through 20 sequential steps."
  []
  (let [steps (vec (for [i (range 20)]
                     (if (even? i)
                       {:request #{:a}}
                       {:request #{:b}})))]
    {:stepper (b/bids steps)}))

(defn make-lts-losing-edges-bug-repro
  "Minimal reproduction case for the LTS node/edge consistency bug.

  This scenario includes:
  - A stateful bthread that accumulates state
  - A blocked terminal event from another bthread
  - The stateful bthread requests a non-blocked event that should be selectable

  The bug manifests when edge identifiers reference nodes that don't exist
  in the :nodes map."
  []
  {:init
   (b/bids [{:request #{{:type :start}}}])

   :stateful-worker
   (let [default-bid {:wait-on #{:work-done}}]
     (b/thread [state event]
       :pavlov/init
       [nil default-bid]
       :work-done
       [(inc (or state 0)) {:request #{{:type :work-result}}}]
       [state default-bid]))

   :do-work
   (b/on :start (fn [_] {:request #{{:type :work-done}}}))

   :terminal-requester
   (b/on :start (fn [_] {:request #{{:type :blocked-terminal :terminal true}}}))

   :blocker
   {:block #{:blocked-terminal}}

   :test-terminal
   (b/bids [{:wait-on #{:start}}
            {:wait-on #{:work-done}}
            {:wait-on #{:work-result}}
            {:request #{{:type :test-passed :terminal true}}}])})

(defn make-spawned-environment-liveness-bug-repro
  []
  {::scenario
   (b/bids [{:wait-on #{:c}}
            {:request #{{:type ::done
                         :terminal true}}}])

   ::init
   (b/bids [{:request #{:a}}
            {:request #{:b}}
            (fn [_]
              {:bthreads
               {::create
                (b/bids [{:request #{:c}}])}})])})

(comment
  (tap> (pnav/root (make-branching-bthreads))))

(deftest lts-simple-linear-flow
  (testing "LTS has edges for :a and :b events in sequence"
    (let [lts (graph/->lts (make-bthreads-simple-linear))
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          b-edge (first (filter #(= :b (:event %)) edges))]
      (is (some? a-edge)
          "Should have an edge for event :a")
      (is (some? b-edge)
          "Should have an edge for event :b")
      (is (= (:to a-edge) (:from b-edge))
          "The :a edge should connect to the :b edge (two-step flow)")))

  (testing "LTS has nodes map with all edge endpoints"
    (let [lts (graph/->lts (make-bthreads-simple-linear))
          nodes (:nodes lts)
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          b-edge (first (filter #(= :b (:event %)) edges))]
      (is (map? nodes)
          "Should have a :nodes map")
      (is (contains? nodes (:from a-edge))
          "The :from node of edge :a should exist in :nodes")
      (is (contains? nodes (:to a-edge))
          "The :to node of edge :a should exist in :nodes")
      (is (contains? nodes (:to b-edge))
          "The :to node of edge :b should exist in :nodes")))

  (testing "LTS node values contain minimal state data"
    (let [lts (graph/->lts (make-bthreads-simple-linear))
          nodes (:nodes lts)
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          ;; Get a node value to inspect
          node-value (get nodes (:to a-edge))]

      (is (map? node-value)
          "Node value should be a map")

      (is (not (empty? node-value))
          "Node value should not be empty")

      ;; Verify required keys are present
      (is (contains? node-value :bthread->bid)
          "Node should contain :bthread->bid key")

      (is (contains? node-value :bthreads-by-priority)
          "Node should contain :bthreads-by-priority key")

      (is (contains? node-value :saved-bthread-states)
          "Node should contain :saved-bthread-states key")

      (is (contains? node-value :requests)
          "Node should contain :requests key (derived map)")

      (is (contains? node-value :waits)
          "Node should contain :waits key (derived map)")

       (is (contains? node-value :blocks)
           "Node should contain :blocks key (derived map)")

       (is (contains? node-value :hot)
           "Node should contain :hot key")

       ;; Verify unwanted keys are NOT present (flattened structure)
       (is (not (contains? node-value :path))
           "Node should NOT contain :path key (multiple paths can lead to same node)")

      (is (not (contains? node-value :last-event))
          "Node should NOT contain :last-event key")

      (is (not (contains? node-value :next-event))
          "Node should NOT contain :next-event key")

      (is (not (contains? node-value :name->bthread))
          "Node should NOT contain :name->bthread key")

      (is (not (contains? node-value :bprogram/state))
          "Node should NOT contain :bprogram/state key (structure is now flattened)")))

  (testing "LTS has a :root key identifying the initial state"
    (let [lts (graph/->lts (make-bthreads-simple-linear))
          nodes (:nodes lts)
          edges (:edges lts)
          root (:root lts)]

      (is (some? root)
          "LTS should have a :root key")

      (is (contains? nodes root)
          "The :root value should be one of the node identifiers")

      (is (not-any? #(= root (:to %)) edges)
          "The :root node should have no incoming edges"))))

(deftest lts-simple-branch-flow
  (testing "LTS has branching edges for :a and :b from same state"
    (let [lts (graph/->lts (make-bthreads-simple-branch))
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          b-edge (first (filter #(= :b (:event %)) edges))]
      (is (some? a-edge)
          "Should have an edge for event :a")
      (is (some? b-edge)
          "Should have an edge for event :b")
      (is (= (:from a-edge) (:from b-edge))
          "Both :a and :b edges should branch from the same state"))))

(deftest lts-branches-on-unordered-bthreads
  (testing "LTS should branch on unordered bthreads"
    (let [bthreads {:a (b/bids [{:request #{:a}}])
                    :b (b/bids [{:request #{:b}}])}
          lts (graph/->lts bthreads)]
      (is (= 4 (count (:edges lts)))))))

(deftest lts-branch-and-converge
  (testing "LTS branches on :a/:b then converges to same state"
    (let [lts (graph/->lts (make-bthreads-branch-and-converge))
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          b-edge (first (filter #(= :b (:event %)) edges))
          done-edge (first (filter #(= :done (:event %)) edges))]

      ;; Verify all edges exist
      (is (some? a-edge)
          "Should have an edge for event :a")
      (is (some? b-edge)
          "Should have an edge for event :b")
      (is (some? done-edge)
          "Should have an edge for event :done")

      ;; Verify branching from same state
      (is (= (:from a-edge) (:from b-edge))
          "Both :a and :b edges should branch from the same initial state")

      ;; Verify convergence to same state (KEY assertion!)
      (is (= (:to a-edge) (:to b-edge))
          "Both :a and :b edges should converge to the same state")

      ;; Verify :done edge connects through converged state
      (is (= (:from done-edge) (:to a-edge))
          "The :done edge should originate from the converged state"))))

(deftest lts-post-convergence-branching
  (testing "LTS branches, converges, then branches again"
    (let [lts (graph/->lts (make-bthreads-post-convergence-branch))
          edges (:edges lts)
          a-edge (first (filter #(= :a (:event %)) edges))
          b-edge (first (filter #(= :b (:event %)) edges))
          x-edge (first (filter #(= :x (:event %)) edges))
          y-edge (first (filter #(= :y (:event %)) edges))]

      ;; Verify first branch edges exist
      (is (some? a-edge)
          "Should have an edge for event :a")
      (is (some? b-edge)
          "Should have an edge for event :b")

      ;; Verify :a and :b converge to same state
      (is (= (:to a-edge) (:to b-edge))
          "Both :a and :b edges should converge to the same state")

      ;; Verify post-convergence branch edges exist
      (is (some? x-edge)
          "Should have an edge for event :x")
      (is (some? y-edge)
          "Should have an edge for event :y")

      ;; Verify :x and :y branch from the converged state
      (is (= (:from x-edge) (:to a-edge))
          "The :x edge should branch from the converged state")
      (is (= (:from y-edge) (:to a-edge))
          "The :y edge should branch from the converged state (same as :x)")
      (is (= (:from x-edge) (:from y-edge))
          "Both :x and :y should branch from the same converged state"))))

(deftest lts-cycle
  (testing "LTS completes without hanging on cyclic bthread"
    (let [lts (graph/->lts (make-bthreads-cycle))]
      (is (some? lts)
          "LTS should complete and return a result")))

  (testing "LTS has a self-loop edge for repeated event"
    (let [lts (graph/->lts (make-bthreads-cycle))
          edges (:edges lts)
          a-edges (filter #(= :a (:event %)) edges)]
      (is (seq a-edges)
          "Should have at least one edge for event :a")

      ;; Check if any edge is a self-loop
      (let [self-loop (first (filter #(= (:from %) (:to %)) a-edges))]
        (is (some? self-loop)
            "Should have a self-loop edge where :from equals :to"))))

  (testing "LTS cycle creates minimal node set"
    (let [lts (graph/->lts (make-bthreads-cycle))
          nodes (:nodes lts)]
      (is (map? nodes)
          "Should have a :nodes map")
      ;; With a pure cycle, we should have a very small number of nodes
      ;; (initial state + one or two states in the cycle)
      (is (<= (count nodes) 3)
          "Cyclic bthread should create minimal nodes (not infinitely many)"))))

(deftest lts-max-nodes-limit
  (testing "LTS respects :max-nodes limit"
    (let [lts (graph/->lts (make-bthreads-many-steps) {:max-nodes 10})
          nodes (:nodes lts)]
      (is (<= (count nodes) 10)
          "Should not exceed max-nodes limit")))

  (testing "LTS returns :truncated true when limit is hit"
    (let [lts (graph/->lts (make-bthreads-many-steps) {:max-nodes 10})]
      (is (= true (:truncated lts))
          "Should indicate truncation when max-nodes limit is hit")))

  (testing "LTS returns :truncated false when limit is not hit"
    (let [lts (graph/->lts (make-bthreads-simple-linear))] ;; small graph, no limit
      (is (= false (:truncated lts))
          "Should indicate no truncation when exploration completes normally"))))

(deftest lts-node-edge-consistency
  (testing "All edge :from identifiers exist in :nodes"
    (let [lts (graph/->lts (make-lts-losing-edges-bug-repro))
          nodes (:nodes lts)
          edges (:edges lts)
          from-ids (set (map :from edges))
          missing-from (remove #(contains? nodes %) from-ids)]
      (is (empty? missing-from)
          (str "Edge :from identifiers not found in :nodes: " (vec missing-from)))))

  (testing "All edge :to identifiers exist in :nodes"
    (let [lts (graph/->lts (make-lts-losing-edges-bug-repro))
          nodes (:nodes lts)
          edges (:edges lts)
          to-ids (set (map :to edges))
          missing-to (remove #(contains? nodes %) to-ids)]
      (is (empty? missing-to)
          (str "Edge :to identifiers not found in :nodes: " (vec missing-to)))))

  (testing "The :root identifier exists in :nodes"
    (let [lts (graph/->lts (make-lts-losing-edges-bug-repro))
          nodes (:nodes lts)
          root (:root lts)]
      (is (contains? nodes root)
          (str "Root identifier " root " not found in :nodes"))))

  (testing "Node identifiers in edges match node identifiers in :nodes (identity check)"
    (let [lts (graph/->lts (make-lts-losing-edges-bug-repro))
          nodes (:nodes lts)
          edges (:edges lts)
          edge-ids (into #{} (concat (map :from edges) (map :to edges)))
          node-ids (set (keys nodes))
          ;; Find any edge IDs that don't appear in node-ids
          missing-ids (clojure.set/difference edge-ids node-ids)]
      (is (empty? missing-ids)
          (str "Edge identifiers not found in :nodes map keys: " (vec missing-ids)))))

  (testing "Every node with outgoing edges is correctly identified as non-leaf"
    ;; This test replicates the deadlock detection logic to verify
    ;; that the LTS graph is consistent for model checking
    (let [lts (graph/->lts (make-lts-losing-edges-bug-repro))
          {:keys [edges nodes]} lts
          ;; Find all nodes that have outgoing edges (as deadlock detection does)
          nodes-with-outgoing (into #{} (map :from edges))
          ;; Find terminal nodes
          terminal-node-ids (->> edges
                                 (filter #(get-in % [:event :terminal]))
                                 (map :to)
                                 set)
          ;; Find leaf nodes (no outgoing edges according to edge :from values)
          leaf-nodes (remove nodes-with-outgoing (keys nodes))
          ;; Deadlock = leaf node that is not terminal
          deadlock-nodes (remove terminal-node-ids leaf-nodes)]
      ;; In a correctly functioning program that terminates successfully,
      ;; there should be no false deadlocks
      (is (empty? deadlock-nodes)
          (str "False deadlock detected due to LTS node/edge inconsistency. "
               "Deadlock nodes: " (count deadlock-nodes) ". "
               "This indicates edge :from identifiers don't match node keys.")))))

(deftest test-graph-with-different-bthread-constructors-doesnt-throw
  (testing "if the state of a bthread is unserializable, it throws"
    (let [plain-map {:block #{:z}}
          bids (b/bids [{:request #{:a}}
                        (fn [_] {:request
                                 #{{:type :b}}})])
          round-robin
          (b/round-robin
           [(b/on :a (fn [_] {:request #{:f}}))
            (b/on :b (fn [_] #{:g}))])

          after-all (b/after-all #{:a :b :f}
                                 (fn [_] {:request #{:z}}))
          step (b/step (fn [state evt]
                         (if evt
                           [:started {:block #{:x}
                                      :request #{:q}}]
                           [state {:block #{:y}}])))
          lts (graph/->lts {:plain-map plain-map
                            :bids bids
                            :step step
                            :round-robin round-robin
                            :after-all after-all})]
      (is lts))))

(deftest test-spawning-bthreads
  (let [bthread-a (b/bids [(fn [_]
                             {:bthreads {:bthread-b (b/bids [{:request #{:b}}])}
                              :request #{:d}
                              :priority 1})])
        bthread-c (b/bids [{:wait-on #{:b}}
                           {:request #{:c}}])
        bthread-d (b/bids [{:wait-on #{:e}}
                           {:request #{:e}}])
        graph (graph/->lts {:bthread-a bthread-a
                            :bthread-c bthread-c
                            :bthread-d bthread-d})]
    (is (= 4 (count (get graph :nodes))))
    (is (= #{:b :c :d}
           (into #{}
                 (map :event)
                 (get graph :edges))))))

(deftest lts-includes-terminal-path-through-spawned-environment-bthread
  (testing "LTS should include the spawned :c edge and terminal ::done edge"
    (let [lts (graph/->lts (make-spawned-environment-liveness-bug-repro))
          edge-types (mapv :event (:edges lts))]
      (is (some #(= :c %) edge-types)
          "Spawned environment bthread should contribute a :c edge to the LTS")
      (is (some #(= ::done (:type %)) edge-types)
          "Scenario should be able to reach terminal ::done in the LTS"))))

(defn- make-stateless-spawner-program
  "An environment picks :x or :y twice. A stateless spawner starts one child
  per event, named after the event type, built by `make-child`."
  [make-child]
  {::env (b/bids [{:request #{:x :y}}
                  {:request #{:x :y}}])
   ::spawner (b/step (fn [_ e]
                       [nil (cond-> {:wait-on #{:x :y}}
                              e (assoc :bthreads
                                       {[::child (event/type e)]
                                        (make-child)}))]))})

(deftest lts-ignores-spawned-bthreads-in-state-identity
  (testing "States that differ only in which ended children a bid spawned are the same node"
    (let [lts (graph/->lts (make-stateless-spawner-program #(b/bids [])) {})
          root-successors (into #{} (comp (filter #(= (:root lts) (:from %)))
                                          (map :to))
                                (:edges lts))]
      (is (= 1 (count root-successors))
          "after :x and after :y are the same state")
      (is (= 3 (count (:nodes lts)))
          "root, after one event, after two events"))))

(deftest lts-distinguishes-live-spawned-bthreads
  (testing "Children that are still running keep states distinct"
    (let [lts (graph/->lts (make-stateless-spawner-program
                            #(b/bids [{:wait-on #{:never}}]))
                           {})
          root-successors (into #{} (comp (filter #(= (:root lts) (:from %)))
                                          (map :to))
                                (:edges lts))]
      (is (= 2 (count root-successors))
          "after :x a [::child :x] runs; after :y a [::child :y] runs"))))

(deftest lts-interleaves-same-type-requests-with-different-data
  (testing "Selecting one order advances only the customer who requested it"
    (let [customer (fn [i] (b/bids [{:request #{{:type :order-food :customer i}}}
                                    {:request #{{:type :served :customer i}}}]))
          lts (graph/->lts (into {} (map (juxt identity customer)) (range 3)) {})
          root-events (into #{} (comp (filter #(= (:root lts) (:from %)))
                                      (map :event))
                            (:edges lts))]
      (is (= #{{:type :order-food :customer 0}
               {:type :order-food :customer 1}
               {:type :order-food :customer 2}}
             root-events))
      (is (= 27 (count (:nodes lts)))
          "Each of 3 customers is independently waiting, ordered, or served"))))

(deftest lts-branches-only-within-highest-unblocked-priority-tier
  (testing "Higher priority tier preempts lower tier while branching within the winning tier"
    (let [lts (graph/->lts {:hi-a (b/bids [{:request #{:a} :priority 10}])
                            :hi-b (b/bids [{:request #{:b} :priority 10}])
                            :lo (b/bids [{:request #{:c} :priority 0}])}
                           {})
          root-events (into #{} (comp (filter #(= (:root lts) (:from %)))
                                      (map :event))
                            (:edges lts))
          root-node (get-in lts [:nodes (:root lts)])]
      (is (= #{:a :b} root-events))
      (is (= {10 #{:hi-a :hi-b} 0 #{:lo}}
             (:bthreads-by-priority root-node)))))

  (testing "When every request in a higher tier is blocked, LTS falls through to the next tier"
    (let [lts (graph/->lts {:hi (b/bids [{:request #{:blocked-hi} :priority 10}])
                            :blocker {:block #{:blocked-hi}}
                            :lo (b/bids [{:request #{:fallback} :priority 0}])}
                           {})
          root-events (into #{} (comp (filter #(= (:root lts) (:from %)))
                                      (map :event))
                            (:edges lts))]
      (is (= #{:fallback} root-events))))

  (testing "Legacy vector of [name bthread] pairs is coerced via into {} at equal priority"
    (let [lts (graph/->lts [[:a (b/bids [{:request #{:a}}])]
                            [:b (b/bids [{:request #{:b}}])]]
                           {})
          root-events (into #{} (comp (filter #(= (:root lts) (:from %)))
                                      (map :event))
                            (:edges lts))]
      (is (= #{:a :b} root-events))))

  (testing "Malformed non-pair vector collections are still rejected"
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                 (graph/->lts [:not-a-pair])))))

(deftest lts-deduplicates-co-requested-events-in-winning-tier
  (let [lts (graph/->lts {:a (b/bids [{:request #{:tick}}])
                          :b (b/bids [{:request #{:tick}}])}
                         {})
        root-edges (filter #(= (:root lts) (:from %)) (:edges lts))]
    (is (= 1 (count root-edges))
        "Two equal-priority bthreads requesting :tick should produce 1 edge, not 2")
    (is (= :tick (:event (first root-edges))))))

(defrecord PriorityFieldRecordBid [request priority]
  bid/Bid
  (request [_] request)
  (wait-on [_] #{})
  (block [_] #{})
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] priority))

(defrecord NilPriorityRecordBid [request]
  bid/Bid
  (request [_] request)
  (wait-on [_] #{})
  (block [_] #{})
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] nil))

(deftest lts-converges-for-with-priority-custom-record-bids
  (doseq [[label make-bid]
          [[:priority-field #(->PriorityFieldRecordBid #{:tick} nil)]
           [:nil-priority #(->NilPriorityRecordBid #{:tick})]]]
    (testing (str "record bid variant " label)
      (let [cyclic (b/with-priority 5
                     (b/step (fn [state _]
                               (let [next-state (if (= :a state) :b :a)]
                                 [next-state (make-bid)]))))
            lts (graph/->lts {:cyclic cyclic} {:max-nodes 20})]
        (is (not (:truncated lts))
            "Value equality on wrapped custom record bids must allow LTS convergence")
        (is (= 2 (count (:nodes lts))))))))

(deftest lts-converges-for-shift-priority-plain-maps-and-custom-record-bids
  (testing "stateless constant plain map bthread converges in LTS"
    (let [wrapped (b/shift-priority -10 {:request #{:tick} :priority 2})
          lts (graph/->lts {:ticker wrapped} {:max-nodes 20})
          root-node (get (:nodes lts) (:root lts))]
      (is (identical? wrapped (b/state wrapped)))
      (is (not (:truncated lts)))
      (is (= 1 (count (:nodes lts))))
      (is (= {-8 #{:ticker}} (:bthreads-by-priority root-node)))))

  (doseq [[label make-bid expected-priority]
          [[:plain-map-omitted (fn [] {:request #{:tick}}) -5]
           [:plain-map-explicit (fn [] {:request #{:tick} :priority 10}) 5]
           [:priority-field-nil #(->PriorityFieldRecordBid #{:tick} nil) -5]
           [:priority-field-explicit #(->PriorityFieldRecordBid #{:tick} 10) 5]
           [:nil-priority #(->NilPriorityRecordBid #{:tick}) -5]]]
    (testing (str "cyclic bthread bid variant " label)
      (let [cyclic (b/shift-priority -5
                     (b/step (fn [state _]
                               (let [next-state (if (= :a state) :b :a)]
                                 [next-state (make-bid)]))))
            lts (graph/->lts {:cyclic cyclic} {:max-nodes 20})
            root-node (get (:nodes lts) (:root lts))]
        (is (not (:truncated lts))
            "Value equality on shift-priority bids must allow LTS convergence")
        (is (= 2 (count (:nodes lts))))
        (is (= {expected-priority #{:cyclic}}
               (:bthreads-by-priority root-node))))))

  (testing "shifted multi-tier subsystem preserves deterministic tier order in LTS"
    (let [lts (graph/->lts {:validation (b/shift-priority -1000000
                                          (b/bids [{:request #{:validate} :priority 10}]))
                            :normal (b/shift-priority -1000000
                                      (b/bids [{:request #{:work}}]))
                            :fallback (b/shift-priority -1000000
                                        (b/bids [{:request #{:fallback} :priority -10}]))}
                           {:max-nodes 20})
          path (loop [node (:root lts)
                      events []]
                 (if-let [edge (first (filter #(= node (:from %)) (:edges lts)))]
                   (recur (:to edge) (conj events (:event edge)))
                   events))]
      (is (not (:truncated lts)))
      (is (= [:validate :work :fallback] path)))))

(deftest lts-supports-wait-where-block-where-and-converges
  (testing "block-where prunes matching events and node payload keeps matchers on :bthread->bid only"
    (let [lts (graph/->lts
               {:sender (b/bids [{:request #{{:type :wire/send :amount 25000 :dual-approved? false}
                                             {:type :wire/send :amount 500 :dual-approved? false}
                                             {:type :wire/send :amount 25000 :dual-approved? true}}}])
                :compliance {:block-where {:wire/send [:and
                                                       [:> :amount 10000]
                                                       [:not {:dual-approved? true}]]}}
                :watcher {:wait-where {:wire/send {:dual-approved? true}}}}
               {:max-nodes 20})
          root-node (get (:nodes lts) (:root lts))
          root-events (set (map :event (filter #(= (:root lts) (:from %)) (:edges lts))))]
      (is (not (:truncated lts)))
      (is (= #{{:type :wire/send :amount 500 :dual-approved? false}
               {:type :wire/send :amount 25000 :dual-approved? true}}
             root-events))
      (is (not (contains? root-node :wait-where)))
      (is (not (contains? root-node :block-where)))
      (is (= {:wait-where {:wire/send {:dual-approved? true}}}
             (get-in root-node [:bthread->bid :watcher])))
      (is (= {:block-where {:wire/send [:and
                                        [:> :amount 10000]
                                        [:not {:dual-approved? true}]]}}
             (get-in root-node [:bthread->bid :compliance])))))

  (testing "pure EDN matchers converge in cyclic LTS without state explosion"
    (let [cyclic (b/step
                  (fn [st _]
                    (if (= :a st)
                      [:b {:request #{{:type :ping :n 1}}
                           :wait-where {:ping {:n 1}}
                           :block-where {:ping [:> :n 10]}}]
                      [:a {:request #{{:type :ping :n 2}}
                           :wait-where {:ping {:n 2}}
                           :block-where {:ping [:> :n 10]}}])))
          lts (graph/->lts {:cyclic cyclic} {:max-nodes 20})]
      (is (not (:truncated lts)))
      (is (= 2 (count (:nodes lts)))))))

#?(:clj
   (deftest lts-of-a-bthread-that-respawns-itself-is-finite
     (letfn [(looper [data]
               (b/scenario [{:wait-on #{:tick}}
                            (fn [_] {:bid {:bthreads {:looper (looper data)}}})]))]
       (let [lts (graph/->lts {:ticker {:request #{:tick}}
                               :looper (looper {:on [:tick]})}
                              {:max-nodes 50})]
         (is (not (:truncated lts)))
         (is (= 1 (count (:nodes lts)))
             "each replacement is the same as the bthread it replaces")))))

(deftest lts-bids-leave-out-spawned-children
  (let [child #(b/bids [{:wait-on #{:never}}])
        bids (->> (graph/->lts
                   {:env (b/bids [{:request #{:go}}])
                    :parent (b/step (fn [_ event]
                                      [nil (cond-> {:wait-on #{:go}}
                                             event (assoc :bthreads {:child (child)}))]))}
                   {})
                  :nodes vals (map :bthread->bid))]
    (is (some #(contains? % :child) bids) "the child is live in some node")
    (is (not-any? #(contains? (:parent %) :bthreads) bids))))
