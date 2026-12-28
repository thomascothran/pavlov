(ns tech.thomascothran.pavlov.model.check.monitor
  "Check safety bthreads as monitors over an LTS built without them.

  A safety bthread that only observes cannot change which events the program
  selects. It can be left out while the state space is explored, and then run
  over the finished graph.

  Each top-level safety bthread, with the children it spawns, is one monitor:
  a small behavioral program of its own. A monitor is checked by a
  breadth-first search over pairs of `[lts node, monitor state]`. Monitors are
  searched one at a time, so their states add up where composing them into the
  program would multiply them.

  A monitor's step depends only on its state and the event, so steps are
  memoized. The bthreads run once per distinct `[monitor state, event]`, not
  once per edge, and an event the monitor does not observe costs a table
  lookup.

  ## What a monitor may do

  - wait on events
  - request events with `:invariant-violated true`
  - be `:hot`
  - spawn children that do the same

  Anything else changes the program, so its LTS would be wrong. A monitor that
  blocks, or requests any other event, in any state it can reach is an error
  (`:interfering-bthreads` in the `ex-data`).

  ## Violations

  A requested violation is reported in the state it is first requested in, and
  the monitor then steps past it. Neither the program nor the other monitors
  see the event."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.model.check.instance-key :refer [interning-instance-key]]
            [tech.thomascothran.pavlov.model.check.liveness :as liveness]
            [tech.thomascothran.pavlov.search.spawn :as spawn])
  (:import [java.util ArrayList HashMap]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Indexed LTS

(defn- index-lts
  "`lts` with its events interned to dense ids, so that edges can be walked
  without hashing events. `:out` maps a node id to an array of its edges, and
  `:out-events` to an array of the matching event ids."
  [{:keys [nodes edges]}]
  (let [event-ids (HashMap.)
        event-list (ArrayList.)
        n (count nodes)
        out (object-array n)
        out-events (object-array n)]
    (doseq [[from from-edges] (group-by :from edges)]
      (aset out from (object-array from-edges))
      (aset out-events from
            (int-array
             (map (fn [{e :event}]
                    (or (.get event-ids e)
                        (let [id (.size event-list)]
                          (.put event-ids e id)
                          (.add event-list e)
                          id)))
                  from-edges))))
    {:out out
     :out-events out-events
     :events (object-array event-list)
     :hot-nodes (boolean-array (map #(boolean (:hot (nodes %))) (range n)))}))

;; ---------------------------------------------------------------------------
;; Stepping a monitor

(defn- interferes?
  [bid]
  (or (seq (bid/block bid))
      (seq (bid/block-where bid))
      (some #(not (get % :invariant-violated)) (bid/request bid))))

(defn- check-passive!
  [monitor-name {:keys [bthread->bid]}]
  (when-let [[bthread-name bid] (some (fn [[_ bid :as entry]]
                                        (when (interferes? bid) entry))
                                      bthread->bid)]
    (throw (ex-info
            (str "Safety bthread " (pr-str monitor-name) " is not a passive "
                 "monitor" (when (not= monitor-name bthread-name)
                             (str " (its child " (pr-str bthread-name) ")"))
                 ": it blocks, or requests an event without "
                 ":invariant-violated. Move it to :bthreads or "
                 ":environment-bthreads, or use {:safety-mode :composed}.")
            {:interfering-bthreads #{monitor-name}
             :bthread-name bthread-name
             :bid bid}))))

(defn- step
  "Step `[bp-state saved]` by `e`. Returns the same pair if no bthread in the
  monitor observes `e`."
  [{:keys [registry instance-key]} [bp-state saved :as mstate] e]
  (let [woken (notification/bthreads-to-notify bp-state e)]
    (if (empty? woken)
      mstate
      (let [_ (graph/restore-bthread-states! (:name->bthread bp-state) saved)
            next-state (state/step bp-state e woken)
            next-state (spawn/mark next-state
                                   (spawn/step-error! registry bp-state woken
                                                      next-state))
            next-state (graph/with-instance-keys next-state bp-state
                         instance-key)]
        [next-state
         (graph/save-bthread-states (:name->bthread next-state))]))))

(defn- pending
  "The violations a monitor state requests, as `[event next-mstate-fn]`."
  [stepper [bp-state saved :as mstate]]
  (if (spawn/error bp-state)
    (let [[e _] (spawn/error-successor bp-state)]
      [[e (constantly nil)]])
    (mapv (fn [e]
            [e #(when-not (event/terminal? e)
                  (step stepper mstate e))])
          (selection/selectable-events bp-state))))

(defn- make-monitor
  "A stepper that interns monitor states to dense ids.

  `:initial` is an outcome and `:step!` a function from a monitor state id and
  event id to an outcome. An outcome is a Long, the id of the next state, or
  `{:violations [[event id] ...] :ids [...]}` when violations were requested
  on the way: each violation with the state that requested it, and the states
  the monitor can be in after them."
  [monitor-name bthread ^objects events opts]
  (let [registry (spawn/make-registry)
        instance-key (interning-instance-key)
        stepper {:registry registry :instance-key instance-key}
        ids (HashMap.)
        mstates (ArrayList.)
        tables (ArrayList.)
        intern! (fn [[bp-state saved :as mstate]]
                  ;; The event that led here does not matter to a monitor.
                  (let [k (graph/state-key (dissoc bp-state :last-event) saved)]
                    (or (.get ids k)
                        (let [id (long (.size mstates))]
                          (check-passive! monitor-name bp-state)
                          (.put ids k id)
                          (.add mstates mstate)
                          (.add tables (object-array (alength events)))
                          id))))
        settle (fn [mstate]
                 (loop [queue [(intern! mstate)]
                        seen #{}
                        violations []
                        settled []]
                   (if-let [id (peek queue)]
                     (if (seen id)
                       (recur (pop queue) seen violations settled)
                       (let [steps (pending stepper (.get mstates id))]
                         (if (seq steps)
                           (recur (into (pop queue)
                                        (keep (fn [[_ next!]]
                                                (some-> (next!) intern!)))
                                        steps)
                                  (conj seen id)
                                  (into violations
                                        (map (fn [[e]] [e id]))
                                        steps)
                                  settled)
                           (recur (pop queue) (conj seen id) violations
                                  (conj settled id)))))
                     (if (seq violations)
                       {:violations violations :ids settled}
                       (first settled)))))
        init-state (state/init {monitor-name bthread} opts)
        init-state (spawn/mark init-state
                               (spawn/init-error! registry
                                                  {monitor-name bthread}
                                                  init-state))
        init-state (graph/with-instance-keys init-state nil instance-key)
        initial (settle [init-state
                         (graph/save-bthread-states
                          (:name->bthread init-state))])]
    {:mstates mstates
     :initial initial
     :step! (fn [mstate-id event-id]
              (let [^objects table (.get tables (int mstate-id))]
                (or (aget table (int event-id))
                    (let [mstate (.get mstates (int mstate-id))
                          next-mstate (step stepper mstate
                                            (aget events (int event-id)))
                          outcome (if (identical? mstate next-mstate)
                                    mstate-id
                                    (settle next-mstate))]
                      (aset table (int event-id) outcome)
                      outcome))))}))

;; ---------------------------------------------------------------------------
;; Search

(defn- explore
  "Breadth-first search of the pairs `[lts node, monitor state]`.

  Pairs are numbered in discovery order. `:pair-edges` holds, for each
  expanded pair, an array of its successor pair ids that is parallel to the
  node's edges in `:out`. After a violation the monitor can go on in any number
  of states, so there the entry is a vector of pair ids."
  [{:keys [^objects out ^objects out-events]} root max-pairs
   {:keys [^ArrayList mstates initial step!]}]
  (let [pair-ids (HashMap.)
        nodes (ArrayList.)
        mstate-ids (ArrayList.)
        parents (ArrayList.)
        violations (ArrayList.)
        seen-violations (java.util.HashSet.)
        node-count (alength out)
        discover! (fn [node mstate-id parent]
                    (let [k (+ (long node) (* (long mstate-id) node-count))]
                      (or (.get pair-ids k)
                          (let [id (long (.size nodes))]
                            (.put pair-ids k id)
                            (.add nodes node)
                            (.add mstate-ids mstate-id)
                            (.add parents parent)
                            id))))
        ;; Returns the ids of the pairs entered by an outcome.
        enter! (fn [node outcome parent]
                 (if (map? outcome)
                   (do (doseq [[_ mstate-id :as violation] (:violations outcome)]
                         (when (.add seen-violations [node violation])
                           (.add violations {:event (first violation)
                                             :node node
                                             :mstate-id mstate-id
                                             :parent parent})))
                       (mapv #(discover! node % parent) (:ids outcome)))
                   (discover! node outcome parent)))
        _ (enter! root initial nil)
        pair-edges (ArrayList.)]
    (loop [i 0]
      (cond
        (>= i (.size nodes))
        {:nodes nodes :mstate-ids mstate-ids :mstates mstates
         :parents parents :violations violations :pair-edges pair-edges
         :truncated false}

        (and max-pairs (>= i (long max-pairs)))
        {:nodes nodes :mstate-ids mstate-ids :mstates mstates
         :parents parents :violations violations :pair-edges pair-edges
         :truncated true}

        :else
        (let [node (.get nodes i)
              mstate-id (.get mstate-ids i)
              ^objects edges (aget out (int node))
              ^ints event-ids (aget out-events (int node))
              n (if edges (alength edges) 0)
              succs (object-array n)]
          (dotimes [j n]
            (let [edge (aget edges j)]
              (aset succs j (enter! (:to edge)
                                    (step! mstate-id (aget event-ids j))
                                    [i edge]))))
          (.add pair-edges succs)
          (recur (inc i)))))))

(defn- path-events
  "The events from the root to the end of `parent`, a `[pair-id edge]`."
  [^ArrayList parents parent]
  (loop [parent parent
         path ()]
    (if-let [[pair-id edge] parent]
      (recur (.get parents (int pair-id)) (conj path (:event edge)))
      (vec path))))

(defn- node-payload
  "The payload of an LTS node with the monitor's bids and states added."
  [lts node [{:keys [bthread->bid]} saved]]
  (-> (get-in lts [:nodes node])
      (update :bthread->bid merge bthread->bid)
      (update :saved-bthread-states merge saved)
      (update :hot #(boolean (or % (some bid/hot (vals bthread->bid)))))))

(defn- hot-mstate?
  [[{:keys [bthread->bid]} _]]
  (boolean (some bid/hot (vals bthread->bid))))

(defn- pair-lts
  "The explored pairs as an LTS, for the liveness check."
  [lts {:keys [^objects out]}
   {:keys [^ArrayList nodes ^ArrayList mstate-ids ^ArrayList mstates
           ^ArrayList pair-edges]}]
  (let [hot (mapv hot-mstate? mstates)]
    {:root 0
     :truncated false
     :nodes (into {}
                  (map (fn [i]
                         [i {:hot (or (nth hot (.get mstate-ids (int i)))
                                      (get-in lts [:nodes (.get nodes (int i)) :hot]))}]))
                  (range (.size nodes)))
     :edges (into []
                  (mapcat
                   (fn [i]
                     (let [^objects edges (aget out (int (.get nodes (int i))))
                           ^objects succs (.get pair-edges (int i))]
                       (mapcat (fn [j]
                                 (let [e (:event (aget edges (int j)))
                                       succ (aget succs (int j))]
                                   (map (fn [to] {:from i :to to :event e})
                                        (if (vector? succ) succ [succ]))))
                               (range (alength succs))))))
                  (range (.size pair-edges)))}))

(defn- hot-pairs
  "An array of whether each pair is hot, from the program or the monitor."
  ^booleans [^booleans hot-nodes {:keys [^ArrayList nodes ^ArrayList mstate-ids
                                         ^ArrayList mstates]}]
  (let [hot-mstates (boolean-array (map hot-mstate? mstates))
        n (.size nodes)
        hot (boolean-array n)]
    (dotimes [i n]
      (aset hot i (or (aget hot-nodes (int (.get nodes i)))
                      (aget hot-mstates (int (.get mstate-ids i))))))
    hot))

(defn- violates-liveness?
  "Whether a hot pair has no successors (it is terminal or deadlocked), or
  there is a cycle of hot pairs. Finds cycles by repeatedly removing the hot
  pairs that no remaining hot pair leads to."
  [^booleans hot ^ArrayList pair-edges]
  (let [n (alength hot)
        in-degrees (int-array n)
        do-succs (fn [i f]
                   (let [^objects succs (.get pair-edges (int i))]
                     (dotimes [j (alength succs)]
                       (let [succ (aget succs j)]
                         (if (vector? succ) (run! f succ) (f succ))))))]
    (or (loop [i 0]
          (when (< i n)
            (or (and (aget hot i)
                     (zero? (alength ^objects (.get pair-edges i))))
                (recur (inc i)))))
        (let [stack (java.util.ArrayDeque.)]
          (dotimes [i n]
            (when (aget hot i)
              (do-succs i #(aset in-degrees (int %) (inc (aget in-degrees (int %)))))))
          (dotimes [i n]
            (when (and (aget hot i) (zero? (aget in-degrees i)))
              (.push stack i)))
          (loop [removed 0]
            (if-let [i (.poll stack)]
              (do (do-succs i (fn [succ]
                                (let [d (dec (aget in-degrees (int succ)))]
                                  (aset in-degrees (int succ) d)
                                  (when (and (zero? d) (aget hot (int succ)))
                                    (.push stack succ)))))
                  (recur (inc removed)))
              (< removed (count (filter true? hot)))))))))

(defn- find-liveness-violation
  "The first liveness violation of the program and this monitor together."
  [lts indexed {:keys [^ArrayList nodes ^ArrayList mstate-ids
                       ^ArrayList mstates pair-edges] :as explored}]
  (when (and (some hot-mstate? mstates)
             (violates-liveness? (hot-pairs (:hot-nodes indexed) explored)
                                 pair-edges))
    (when-let [{:keys [node-id path-edges cycle-edges]}
               (liveness/liveness-violation (pair-lts lts indexed explored))]
      (let [->node #(.get nodes (int %))
            ->edge #(-> % (update :from ->node) (update :to ->node))]
        (cond-> {:node-id (->node node-id)
                 :path-edges (mapv ->edge path-edges)
                 :state (node-payload lts (->node node-id)
                                      (.get mstates (int (.get mstate-ids (int node-id)))))}
          cycle-edges (assoc :cycle-edges (mapv ->edge cycle-edges)))))))

(defn- run-monitor
  [lts indexed monitor-name bthread {:keys [max-nodes liveness?] :as opts}]
  (let [monitor (make-monitor monitor-name bthread (:events indexed)
                              (select-keys opts [:event-matcher]))
        {:keys [^ArrayList mstates parents violations truncated] :as explored}
        (explore indexed (:root lts) max-nodes monitor)]
    {:truncated truncated
     :pairs (count (:nodes explored))
     :safety-violations
     (mapv (fn [{:keys [event node mstate-id parent]}]
             {:event event
              :path (path-events parents parent)
              :state (node-payload lts node (.get mstates (int mstate-id)))})
           violations)
     :liveness-violation
     (when (and liveness? (not truncated) (not (:truncated lts)))
       (find-liveness-violation lts indexed explored))}))

(defn check-monitors
  "Run each of `safety-bthreads`, a map of `{bthread-name bthread}`, as a
  monitor over `lts`, which must have been built without them.

  Options:
  - `:max-nodes` - the most `[lts node, monitor state]` pairs to explore for
    each monitor
  - `:event-matcher` - as for `graph/->lts`
  - `:liveness?` - whether to look for liveness violations (default true).
    The first one found is returned.

  Returns `{:safety-violations [...] :liveness-violation ... :truncated bool
  :pairs {bthread-name count}}`. Throws if a monitor is not passive."
  [lts safety-bthreads opts]
  (let [indexed (index-lts lts)]
    (reduce-kv
     (fn [acc monitor-name bthread]
       (let [result (run-monitor lts indexed monitor-name bthread
                                 (assoc opts :liveness?
                                        (and (get opts :liveness? true)
                                             (nil? (:liveness-violation acc)))))]
         (-> acc
             (update :safety-violations into (:safety-violations result))
             (update :liveness-violation #(or % (:liveness-violation result)))
             (update :truncated #(or % (:truncated result)))
             (assoc-in [:pairs monitor-name] (:pairs result)))))
     {:safety-violations [] :liveness-violation nil :truncated false :pairs {}}
     safety-bthreads)))
