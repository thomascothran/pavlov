(ns tech.thomascothran.pavlov.model.check
  "Model checking for behavioral programs.

  This namespace provides exhaustive state-space exploration to verify
  behavioral programs. It detects bugs that might only occur in specific
  execution paths or event orderings.

  ## Quick Start

  ```clojure
  (require '[tech.thomascothran.pavlov.model.check :as check])
  (require '[tech.thomascothran.pavlov.bthread :as b])
  (require '[tech.thomascothran.pavlov.event :as e])

  ;; Check a simple program for deadlocks
  (check/check
    {:bthreads {:my-bthread (b/scenario [{:request #{:hello}}
                                     {:request #{{:type :done :terminal true}}}])}})
  ;; => nil (no violations found)
  ```

  ## The `check` Function

  The main entry point. It builds a Labeled Transition System (LTS) graph
  from your bthreads and analyzes it for violations.

  ### Configuration Options

  | Key | Type | Default | Description |
  |-----|------|---------|-------------|
  | `:bthreads` | map | required | Map of `{name bthread}` under test |
  | `:safety-bthreads` | map | nil | Map of safety bthreads (default priority `##Inf`) |
  | `:environment-bthreads` | map | nil | Map of environment bthreads (default priority `0`) |
  | `:check-deadlock?` | bool | true | Whether to detect deadlocks |
  | `:check-livelock?` | bool | true | Whether to detect livelocks (infinite loops) |
  | `:possible` | set | nil | Event types that must be reachable on at least one path |
  | `:possible-where` | coll | nil | Collection of `[event-type matcher]` clauses that must each match at least one reachable event |
  | `:event-matcher` | EventMatcher | nil | Optional `tech.thomascothran.pavlov.event.match.proto/EventMatcher` |
  | `:max-nodes` | int | nil | Limit state space exploration |
  | `:safety-mode` | keyword | `:composed` | `:composed` explores safety bthreads as part of the program; `:monitored` runs them over the finished LTS |

  ### Return Values

  Returns `nil` if no violations found. Otherwise returns a categorized map
  with only non-empty categories:

  ```clojure
  {:livelocks [{:path [...] :cycle [...]}]
   :liveness-violation {:node-id ... :path-edges [...] :state {...}}
   :impossible #{:event-a :event-b}
   :impossible-where [[:account/withdraw {:account-id \"acct-42\"}]]
   :safety-violations [{:event {...} :path [...] :state {...}}]
   :deadlocks [{:path [...] :state {...}}]
   :truncated true}  ;; optional flag when max-nodes exceeded
  ```

  - `:livelocks` — Programs stuck in infinite loops
  - `:liveness-violation` — A hot state obligation that is not met. If there are
    multiple unmet hot state obligations, only one is returned
  - `:impossible` — Requested possible event types were not found in the fully explored LTS
  - `:impossible-where` — Requested `[event-type matcher]` clauses did not match any event on any explored edge
  - `:safety-violations` — Invariants violated
  - `:deadlocks` — Programs stuck, no events possible
  - `:truncated` — Boolean flag when exploration hit `:max-nodes` limit

  ## Violation Types

  ### Deadlock Detection

  A deadlock occurs when no events can be selected and no terminal event
  has occurred. The program is stuck.

  ```clojure
  ;; This will deadlock - requests event then has nothing to do
  (check/check
    {:bthreads {:stuck (b/scenario [{:request #{:something}}])}})
  ;; => {:deadlocks [{:path [:something], :state {...}}]}
  ```

  To mark successful completion, use `:terminal true`:

  ```clojure
  ;; This terminates successfully - no deadlock
  (check/check
    {:bthreads {:ok (b/scenario [{:request #{{:type :done :terminal true}}}])}})
  ;; => nil
  ```

  ### Livelock Detection

  A livelock occurs when the program runs forever in a cycle without
  ever reaching a terminal state.

  ```clojure
  ;; Infinite ping-pong loop - never terminates
  (check/check
    {:bthreads {:loop (b/round-robin [{:request #{:ping}}
                                      {:request #{:pong}}])}})
  ;; => {:livelocks [{:path [], :cycle [:ping :pong]}]}
  ```

  Disable with `:check-livelock? false` if cycles are intentional.

  ### Safety Violations

  Use safety bthreads to assert invariants. When they detect a bad state,
  they emit an event with `:invariant-violated true`.

  ```clojure
  (check/check
    {:bthreads {:worker (b/scenario [{:request #{:work}}
                                 {:request #{:work}}  ;; oops, double work
                                 {:request #{{:type :done :terminal true}}}])}
     :safety-bthreads
     {:no-double-work
      (b/scenario [{:wait-on #{:work}}
                   {:wait-on #{:work}}
                   {:request #{{:type :double-work-error
                                :invariant-violated true}}}])}})
  ;; => {:safety-violations [{:event {:type :double-work-error, ...}, :path [...], :state {...}}]}
  ```

  The checker also reports a spawned bthread instance that was spawned before,
  on any explored path, as a
  `:pavlov/reused-bthread-instance` safety
  violation. Build spawned bthreads in function steps; see
  `tech.thomascothran.pavlov.search.spawn`.

  ### Hot-State Liveness

  Liveness is expressed behaviorally with `:hot true` on bids. A violation
  exists when execution terminates while hot, deadlocks while hot, or can stay
  in hot states forever.

  ```clojure
  ;; After :start-order, payment becomes a hot obligation.
  ;; Because nothing can produce :payment here, the program deadlocks while hot.
  (check/check
    {:bthreads {:order (b/scenario [{:request #{:start-order}}])
                :await-payment (b/scenario [{:wait-on #{:start-order}}
                                         {:wait-on #{:payment}
                                          :hot true}])}})
  ;; => {:liveness-violation {:node-id ...,
  ;;                          :path-edges [...],
  ;;                          :state {...}}
  ;;     :deadlocks [{:path [:start-order], :state {...}}]}
  ```

  ### Possibility Checks

  Use `:possible` to assert that some event can occur on at least one reachable
  execution.

  ```clojure
  ;; Assert: payment must be POSSIBLE (at least one path has it)
  (check/check
    {:bthreads {:path-a (b/scenario [{:request #{:payment}}
                                 {:request #{{:type :done-a :terminal true}}}])
                :path-b (b/scenario [{:request #{:skip}}
                                 {:request #{{:type :done-b :terminal true}}}])}
     :possible #{:payment}})
  ;; => nil (satisfied - path-a has payment)
  ```

  ## Environment Bthreads & Priority

  Use `:environment-bthreads` to simulate collaborators, external inputs, or
  nondeterministic choices. The model checker explores all possibilities.

  `:environment-bthreads` default to priority `0` so they interleave freely
  with `:bthreads` (matching in-bthread synchronous IO adapters and sibling
  domain modules). When an environment bthread models events entering via
  `tech.thomascothran.pavlov.bprogram/submit-event!` or `pavlov.io`
  subscribers, wrap it with `(b/with-priority bp/external-priority bt)`
  (or `(update-vals stubs #(b/with-priority bp/external-priority %))`) so
  domain cascades complete their super-step before those external events are
  selected.

  `:safety-bthreads` are automatically given default priority `##Inf` so a
  triggered `:invariant-violated` request cannot be starved by higher-priority
  domain bthreads. While a safety bthread only waits or blocks, `##Inf` has no
  effect on selection. Bthread names must be disjoint across `:bthreads`,
  `:environment-bthreads`, and `:safety-bthreads`.

  ```clojure
  (check/check
    {:bthreads
     {:handler
      (b/scenario
       [{:wait-on #{:success :failure}}
        (fn [{:keys [event]}]
          {:bid {:request (if (= :success (e/type event))
                            #{{:type :done :terminal true}}
                            #{:retry})}})
        {:request #{{:type :done :terminal true}}}])}
     :environment-bthreads
     {:external-api (b/scenario [{:request #{:success :failure}}])}})
  ```

  ## Multiple Violations

  Fix violations in this recommended order (most severe first):

  1. **Livelocks** — Most severe (pegs CPU at 100%)
  2. **Liveness violation** — An unmet hot-state obligation
  3. **Safety violations** — Bad states reached
  4. **Deadlocks** — Programs stuck

  ## Performance

  The model checker explores all reachable states. Use `:max-nodes` to
  limit exploration for large state spaces:

  ```clojure
  (check/check
    {:bthreads {...}
     :max-nodes 10000})
  ;; => {:truncated true}
  ;;    if limit reached without finding violations
  ;; Or: {:deadlocks [...], :truncated true}
  ;;    if violations found before truncation
  ```

  ### Monitored safety bthreads

  By default, safety bthreads are part of the explored program, so each one is
  stepped on every edge and its states multiply the program's states. With
  `:safety-mode :monitored`, the LTS is built without them, and each is then
  run over it separately:

  ```clojure
  (check/check
    {:bthreads {...}
     :safety-bthreads {...}
     :safety-mode :monitored})
  ```

  The safety bthreads must be passive: they may wait, be hot, spawn, and
  request `:invariant-violated` events. If one blocks or requests anything
  else, `check` throws. Results differ from `:composed` in these ways:

  - A violation is reported as soon as it is requested. In `:composed`, a
    violation requested by a *spawned* safety bthread has priority `0` and can
    be starved by higher-priority bids.
  - A violation that the program's terminal event causes is reported. In
    `:composed`, nothing is selected after a terminal event, so it is missed.
  - A `:terminal` violation ends its safety bthread, not the program, so
    failures after it are reported too.
  - Spawned bthreads that captured different values are different states. In
    `:composed`, they are merged when they are at the same step with the same
    bid, so some of the program's behavior can go unexplored. See
    `tech.thomascothran.pavlov.model.check.instance-key`.
  - Safety bthreads do not see each other's events, and the program does not
    see theirs.
  - Hot states of different safety bthreads are not combined. A cycle in which
    each safety bthread cools down at some point is not a violation, even if
    one of them is hot in every state.
  - `:max-nodes` limits the LTS, and each safety bthread's run over it.

  See `tech.thomascothran.pavlov.model.check.monitor`.

  ## Best practices

  Model checks are dissimilar to traditional unit tests in the sense that you will have *one*
  model check running in a test that tests *all* the scenarios for that group of bthreads.

  ### The Workflow

  The following structure can be used for tests:

  1. Decide what bthreads you want to test
  2. Specify initiating events in a single request, establishing top-level branches
     in the execution graph and kicking things off
  3. Specify positive scenarios and validate they occur with possibility checks
  4. Specify safety properties as their own bthreads
  5. Specify hot-state obligations with `:hot true` where progress is required

  ### One branching request for all initiating events

  This *requires* having *one* bthread with *one* bid that requests the initiating events
  in a set - causing this to be the initial branch point.

  ### Positive Scenarios

  Specify all the desired positive scenarios with a bthread for each scenario. These will
  use `b/bid` with `:wait-on` events. `b/bid` can be used either with maps or functions.

  The final bid will `:request` an event unique to the scenario which will then be used
  with possibility checks to guarantee the scenario reached completion.
  "
  (:require [clojure.set :as set]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread-map :as bthread-map]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.internal :as match-internal]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.graph.algo :as algo]
            [tech.thomascothran.pavlov.model.check.instance-key :refer [interning-instance-key]]
            [tech.thomascothran.pavlov.model.check.livelock :as livelock]
            [tech.thomascothran.pavlov.model.check.liveness :as liveness]
            [tech.thomascothran.pavlov.model.check.monitor :as monitor]))

(defn- validate-disjoint-bthreads!
  [categories]
  (let [by-name
        (reduce (fn [acc [k bthreads]]
                  (reduce (fn [acc' bthread-name]
                            (update acc' bthread-name (fnil conj []) k))
                          acc
                          (keys bthreads)))
                {}
                categories)
        conflicts (into {} (filter (fn [[_ ks]] (> (count ks) 1))) by-name)]
    (when (seq conflicts)
      (throw (ex-info
              (str "Duplicate bthread names across model check categories: "
                   (pr-str (vec (keys conflicts))))
              {:conflicts conflicts})))))

(defn assemble-bthreads
  "Validate and merge `:bthreads`, `:environment-bthreads`, and `:safety-bthreads`
  from a model-check config into a single `{bthread-name bthread}` map.

  - Each supplied category should be a map (or nil); legacy sequences of
    `[bthread-name bthread]` pairs are coerced with `(into {} ...)` at equal
    default priority `0`.
  - Bthread names must be disjoint across categories.
  - `:safety-bthreads` are wrapped with `(b/with-priority ##Inf bt)` so that
    once a safety bthread triggers and requests an `:invariant-violated` event,
    higher-priority domain bthreads cannot starve the violation.
  - `:bthreads` and `:environment-bthreads` keep their own bid priorities
    (default `0`). Wrap queued external/IO stubs with
    `(b/with-priority bp/external-priority bt)` (or `update-vals` on a map)."
  [{:keys [bthreads environment-bthreads safety-bthreads]}]
  (let [bthreads (bthread-map/coerce :bthreads bthreads {:allow-nil? true})
        environment-bthreads (bthread-map/coerce :environment-bthreads environment-bthreads {:allow-nil? true})
        safety-bthreads (bthread-map/coerce :safety-bthreads safety-bthreads {:allow-nil? true})]
    (validate-disjoint-bthreads! [[:bthreads bthreads]
                                  [:environment-bthreads environment-bthreads]
                                  [:safety-bthreads safety-bthreads]])
    (let [wrapped-safety (when safety-bthreads
                           (reduce-kv (fn [acc k bt]
                                        (assoc acc k (b/with-priority ##Inf bt)))
                                      {}
                                      safety-bthreads))]
      (merge (or bthreads {})
             environment-bthreads
             wrapped-safety))))

(defn- path-tree
  "A delayed shortest-path tree of `lts`, built at most once per check and only
  when a witness is needed."
  [lts]
  (delay (algo/shortest-path-tree (algo/lts->outgoing-index lts) (:root lts))))

(defn- find-path
  "Find a shortest path from root to target node in the LTS graph.
  Returns a vector of full events, or nil if no path exists."
  [tree target-id]
  (some->> (algo/tree-path @tree target-id)
           (mapv :event)))

(defn- find-safety-violations
  "Scan LTS edges for all safety violations.
  Returns a vector of violation maps (without :type key)."
  [lts tree]
  (let [{:keys [edges nodes]} lts]
    (vec (for [{:keys [from to event]} edges
               :when (get event :invariant-violated)]
           (let [path (find-path tree from) ;; Path to the node BEFORE the violation
                 state (get nodes to)]
             {:event event
              :path path
              :state state})))))

(defn- terminal-nodes
  "Find all terminal nodes in the LTS.
  Returns a set of node IDs."
  [lts]
  (->> (:edges lts)
       (filter #(get-in % [:event :terminal]))
       (map :to)
       set))

(defn- find-deadlocks
  "Find all deadlocks in the LTS graph.
  A deadlock is a leaf node that is not a terminal node.
  Returns a vector of deadlock maps (without :type key)."
  [lts tree config]
  (when (not= false (:check-deadlock? config))
    (let [{:keys [edges nodes]} lts
          ;; Find all nodes that have outgoing edges
          nodes-with-outgoing (into #{} (map :from edges))
          ;; Find terminal nodes
          terminal-node-ids (terminal-nodes lts)
          ;; Find leaf nodes (no outgoing edges)
          leaf-nodes (remove nodes-with-outgoing (keys nodes))
          ;; Deadlock = leaf node that is not terminal
          deadlock-nodes (remove terminal-node-ids leaf-nodes)]
      ;; Return ALL deadlocks as a vector
      (vec (for [deadlock-id deadlock-nodes]
             (let [path (find-path tree deadlock-id)
                   state (get nodes deadlock-id)]
               {:path (mapv e/type path)
                :state state}))))))

(defn- find-impossible-events
  "Return the subset of `:possible` events that do not appear on any explored edge."
  [lts config]
  (when-let [possible (get config :possible)]
    (let [events (into #{}
                       (comp (map :event)
                             (map e/type))
                       (get lts :edges))]
      (set/difference possible events))))

(defn- validate-possible-where!
  [possible-where event-matcher]
  (when (some? possible-where)
    (when-not (and (not (map? possible-where))
                   (or (set? possible-where)
                       (sequential? possible-where)))
      (throw (ex-info ":possible-where must be a vector, sequence, or set of [event-type matcher] clauses"
                      {:possible-where possible-where})))
    (let [match-opts (when (some? event-matcher)
                       {:event-matcher event-matcher})]
      (doseq [clause possible-where]
        (when-not (and (vector? clause) (= 2 (count clause)))
          (throw (ex-info "Each :possible-where clause must be a [event-type matcher] 2-element vector"
                          {:clause clause
                           :possible-where possible-where})))
        (let [[et m] clause]
          (when-some [problem (match/where-map-problem {et m} match-opts)]
            (throw (ex-info "Invalid :possible-where clause"
                            {:clause clause
                             :problem problem}))))))))

(defn- find-impossible-where-events
  "Return a vector of `[event-type matcher]` clauses from `:possible-where`
  that do not match any event on any explored edge, or `nil` when all match."
  [lts config]
  (when-let [possible-where (get config :possible-where)]
    (let [event-matcher (or (:event-matcher config) match/default-matcher)
          edges (get lts :edges)
          unmatched
          (into []
                (remove (fn [[et m]]
                          (some (fn [{:keys [event]}]
                                  (and (= et (e/type event))
                                       (match-internal/safe-matches? event-matcher m event nil et)))
                                edges)))
                possible-where)]
      (when (seq unmatched)
        unmatched))))

(comment
  (-> (graph/->lts
       {:a->c (b/scenario [{:request #{:a}}
                       {:request #{:b}}
                       {:request #{:c}}])})
      (find-impossible-events {:possible #{:d}})))

(defn- validate-safety-mode!
  [safety-mode]
  (when-not (contains? #{nil :composed :monitored} safety-mode)
    (throw (ex-info ":safety-mode must be :composed or :monitored"
                    {:safety-mode safety-mode}))))

(defn check
  "Model check a behavioral program for safety violations.

  Explores the state space once, checking for:
  - Livelocks (cycles with no path to terminal, unless :check-livelock? is false)
  - Liveness violation (hot terminal, hot deadlock, or hot cycle). Returns at most 1
  - Safety violations (events with :invariant-violated true)
  - Deadlocks (unless :check-deadlock? is false)

  Parameters:
  - config: map with keys:
    :bthreads - map of {bthread-name bthread} under test
    :safety-bthreads - optional map of safety bthreads (wrapped at priority ##Inf)
    :environment-bthreads - optional map of environment bthreads (default priority 0;
      wrap with b/with-priority + bp/external-priority for queued inputs)
    :check-livelock? - if true, detect livelocks (default: true)
    :check-deadlock? - if true, detect deadlocks (default: true)
    :possible (optional) - a set of event types that must be possible
    :possible-where (optional) - a vector, sequence, or set of
      [event-type matcher] clauses that must each match at least one reachable
      event
    :event-matcher (optional) - custom EventMatcher implementation passed to
      graph/->lts and :possible-where evaluation
    :max-nodes - maximum nodes to explore (optional)
    :safety-mode - :composed (default) explores :safety-bthreads as part of
      the program; :monitored runs them over an LTS built without them. See
      `Monitored safety bthreads` in the namespace docs.

  Returns:
  - nil if no violations found
  - A map with non-empty result categories:
    {:livelocks [{:path [...] :cycle [...]}]
     :liveness-violation {:node-id ... :path-edges [...] :state {...}} ;; at most 1
     :impossible #{:event-a :event-b} ;; impossible event types
     :impossible-where [[:account/withdraw {:account-id \"acct-42\"}]]
     :safety-violations [{:event ... :path [...] :state {...}}]
     :deadlocks [{:path [...] :state {...}}]
     :truncated true}  ;; optional flag when max-nodes exceeded"
  [config]
  (validate-possible-where! (:possible-where config) (:event-matcher config))
  (validate-safety-mode! (:safety-mode config))
  (let [monitored? (= :monitored (:safety-mode config))
        ;; Assembled even when monitored, for its validation
        all-bthreads (assemble-bthreads config)
        program-bthreads (if monitored?
                           (assemble-bthreads (dissoc config :safety-bthreads))
                           all-bthreads)
        ;; Build LTS graph
        lts-opts (cond-> {}
                   (:max-nodes config) (assoc :max-nodes (:max-nodes config))
                   (some? (:event-matcher config)) (assoc :event-matcher (:event-matcher config)))
        lts (graph/->lts program-bthreads
                         (cond-> lts-opts
                           ;; Composed safety bthreads can keep apart states
                           ;; that differ in what a spawned bthread captured.
                           ;; Without them, the state key has to.
                           monitored? (assoc :instance-key (interning-instance-key))))
        program-liveness-violation (liveness/liveness-violation lts)
        monitored (when monitored?
                    (monitor/check-monitors
                     lts
                     (bthread-map/coerce :safety-bthreads
                                         (:safety-bthreads config)
                                         {:allow-nil? true})
                     (assoc lts-opts
                            :liveness? (nil? program-liveness-violation))))
        truncated? (or (:truncated lts) (:truncated monitored))
        tree (path-tree lts)

        ;; Collect all violations (each find-* returns a vector)
        livelocks (livelock/find-livelocks lts config)
        ;; Don't report liveness violations if truncated (likely false positives)
        liveness-violation  (when-not truncated?
                              (or program-liveness-violation
                                  (:liveness-violation monitored)))
        safety-violations (into (find-safety-violations lts tree)
                                (:safety-violations monitored))
        ;; Don't report deadlocks if truncated (likely false positives)
        deadlocks (when-not truncated?
                    (find-deadlocks lts tree config))

        ;; Don't report impossible events if truncated (likely false negatives)
        impossible (when-not truncated?
                     (find-impossible-events lts config))
        impossible-where (when-not truncated?
                           (find-impossible-where-events lts config))

        ;; Build categorized result map - only include non-empty categories
        result (cond-> nil
                 (seq impossible) (assoc :impossible impossible)
                 (seq impossible-where) (assoc :impossible-where impossible-where)
                 (seq livelocks) (assoc :livelocks livelocks)
                 (seq liveness-violation) (assoc :liveness-violation liveness-violation)
                 (seq safety-violations) (assoc :safety-violations safety-violations)
                 (seq deadlocks) (assoc :deadlocks deadlocks)
                 truncated? (assoc :truncated true))]

    ;; Return nil if no violations and not truncated
    (when result (vary-meta result assoc :lts lts))))
