(ns tech.thomascothran.pavlov.explorer.wayfinding.destinations
  "Shortest witness trace resolution for \"Jump to\" destinations."
  (:require [tech.thomascothran.pavlov.explorer.wayfinding.index :as idx]
            [tech.thomascothran.pavlov.graph.algo :as algo]))

(defn- path-fps
  [edges]
  (mapv :fingerprint edges))

(defn- shortest-edge-path
  "Shortest path from `tree`'s root that ends by taking one of `candidate-edges`,
  or nil when none of their source nodes are in `tree`."
  [tree candidate-edges]
  (let [paths (keep (fn [{:keys [from] :as edge}]
                      (when-let [prefix (algo/tree-path tree from)]
                        (conj prefix edge)))
                    candidate-edges)]
    (when (seq paths)
      (first (sort-by (juxt count (comp pr-str path-fps)) paths)))))

(defn- shortest-node-path
  "Shortest path from `tree`'s root to one of `candidate-nodes`, or nil."
  [tree candidate-nodes]
  (let [paths (keep #(algo/tree-path tree %) candidate-nodes)]
    (when (seq paths)
      (first (sort-by (juxt count (comp pr-str path-fps)) paths)))))

(defn- find-cycle-member
  "Walk inside `cycle-nodes` from `start` until a node repeats and return it."
  [out cycle-nodes start]
  (loop [u start
         seen #{}]
    (if (contains? seen u)
      u
      (when-let [nxt (some #(when (contains? cycle-nodes (:to %)) (:to %))
                           (get out u))]
        (recur nxt (conj seen u))))))

(defn- shortest-self-loop
  "Shortest non-empty edge path inside `allowed-nodes` from `entry` back to
  `entry`, or nil."
  [out allowed-nodes entry]
  (let [first-edges (filter #(contains? allowed-nodes (:to %)) (get out entry))]
    (loop [queue (into clojure.lang.PersistentQueue/EMPTY
                       (map (fn [e] [(:to e) [e]]) first-edges))
           seen (into #{} (map :to) first-edges)]
      (when-let [[node path] (peek queue)]
        (if (= node entry)
          path
          (let [next-edges (filter (fn [{:keys [to]}]
                                     (and (contains? allowed-nodes to)
                                          (or (= to entry)
                                              (not (contains? seen to)))))
                                   (get out node))]
            (recur (into (pop queue) (map (fn [e] [(:to e) (conj path e)]) next-edges))
                   (into seen (map :to) next-edges))))))))

(defn- hot-cycle-witness
  "Shortest path from `tree`'s root into a hot cycle and around it once back to
  its entry node, or nil if no hot cycle is reachable."
  [out hot-cycle-nodes tree]
  (when (seq hot-cycle-nodes)
    (when-let [entry-prefix (shortest-node-path tree hot-cycle-nodes)]
      (let [first-hot (if (seq entry-prefix)
                        (:to (peek entry-prefix))
                        (some #(when (nil? (val %)) (key %)) tree))
            cycle-entry (find-cycle-member out hot-cycle-nodes first-hot)
            to-entry (when cycle-entry (algo/tree-path tree cycle-entry))
            loop-edges (when cycle-entry (shortest-self-loop out hot-cycle-nodes cycle-entry))]
        (when (and to-entry (seq loop-edges))
          (into to-entry loop-edges))))))

(defn- here-target
  [trace]
  {:trace trace :steps 0 :scope :here :here? true})

(defn- resolve-target
  "Pick a shortest trace for a destination, preferring continuation from the
  current position (`here-tree`) and falling back to `root-tree`."
  [{:keys [trace here-tree root-tree]} find-fn]
  (if-let [from-here (find-fn here-tree)]
    (if (empty? from-here)
      (here-target trace)
      {:trace (into trace (path-fps from-here))
       :steps (count from-here)
       :scope :here
       :here? false})
    (when-let [from-root (find-fn root-tree)]
      {:trace (path-fps from-root)
       :steps (count from-root)
       :scope :start
       :here? false})))

(defn- follow-trace
  [out root trace]
  (reduce (fn [n fp]
            (:to (first (filter #(= fp (:fingerprint %)) (get out n)))))
          root
          trace))

;; ---------------------------------------------------------------------------
;; Per-category destination builders

(defn- violation-destinations
  [{:keys [trace last-edge] :as ctx} violation-edges]
  (->> violation-edges
       (group-by (juxt :type :requested-by))
       (sort-by (comp pr-str key))
       (keep (fn [[[ev-type reporters] edges]]
               (let [at-here? (and (:violation? last-edge)
                                   (= ev-type (:type last-edge))
                                   (= reporters (:requested-by last-edge)))
                     resolved (if at-here?
                                (here-target trace)
                                (resolve-target ctx #(shortest-edge-path % edges)))]
                 (when resolved
                   (assoc resolved
                          :kind :violation
                          :label (pr-str ev-type)
                          :detail "Rule violation"
                          :bthreads reporters)))))
       vec))

(defn- hot-finish-destinations
  [{:keys [nodes node trace last-edge] :as ctx} hot-finish-edges]
  (->> hot-finish-edges
       (group-by :type)
       (sort-by (comp pr-str key))
       (keep (fn [[ev-type edges]]
               (let [at-here? (and (:terminal? last-edge)
                                   (= ev-type (:type last-edge))
                                   (idx/hot-node? nodes node))
                     resolved (if at-here?
                                (here-target trace)
                                (resolve-target ctx #(shortest-edge-path % edges)))]
                 (when resolved
                   (let [target-node (if at-here? node (:to (first edges)))]
                     (assoc resolved
                            :kind :unfulfilled
                            :label (pr-str ev-type)
                            :detail "Finishes with an unfulfilled promise"
                            :bthreads (idx/hot-bthreads-at nodes target-node)))))))
       vec))

(defn- hot-stopped-destinations
  [{:keys [nodes check-deadlock?] :as ctx} hot-stopped-nodes]
  (->> hot-stopped-nodes
       (group-by #(idx/hot-bthreads-at nodes %))
       (sort-by (comp pr-str key))
       (keep (fn [[bts node-ids]]
               (when-let [resolved (resolve-target ctx #(shortest-node-path % node-ids))]
                 (assoc resolved
                        :kind :unfulfilled
                        :label (if check-deadlock?
                                 "Stuck with an unfulfilled promise"
                                 "Stopped with an unfulfilled promise")
                        :detail "Unfulfilled promise"
                        :bthreads bts))))
       vec))

(defn- hot-cycle-destinations
  [{:keys [root nodes out trace position] :as ctx} hot-cycle-nodes]
  (let [at-hot-cycle? (boolean (some #(and (= :unfulfilled (:kind %))
                                           (= :cycle (:reason %)))
                                     (:banners position)))
        resolved (cond
                   at-hot-cycle? (here-target trace)
                   (seq hot-cycle-nodes)
                   (resolve-target ctx #(hot-cycle-witness out hot-cycle-nodes %)))]
    (if resolved
      [(assoc resolved
              :kind :unfulfilled
              :label "Looping with an unfulfilled promise"
              :detail "Hot cycle"
              :bthreads (if at-hot-cycle?
                          (mapv :bthread (:promises position))
                          (idx/hot-bthreads-at nodes (follow-trace out root (:trace resolved)))))]
      [])))

(defn- cold-stuck-destinations
  [ctx cold-stuck-nodes]
  (if-let [resolved (and (seq cold-stuck-nodes)
                         (resolve-target ctx #(shortest-node-path % cold-stuck-nodes)))]
    [(assoc resolved
            :kind :stuck
            :label "Stuck state (deadlock)"
            :detail "No further choices before finishing")]
    []))

(defn- ending-destinations
  [{:keys [nodes node trace last-edge] :as ctx} clean-finish-edges]
  (->> clean-finish-edges
       (group-by :type)
       (sort-by (comp pr-str key))
       (keep (fn [[ev-type edges]]
               (let [at-here? (and (:terminal? last-edge)
                                   (= ev-type (:type last-edge))
                                   (not (idx/hot-node? nodes node)))
                     resolved (if at-here?
                                (here-target trace)
                                (resolve-target ctx #(shortest-edge-path % edges)))]
                 (when resolved
                   (assoc resolved
                          :kind :finish
                          :label (pr-str ev-type)
                          :detail "Clean ending")))))
       vec))

(defn- event-destinations
  [{:keys [trace last-edge here-tree root-tree]} all-edges]
  (->> all-edges
       (group-by :type)
       (sort-by (comp pr-str key))
       (keep (fn [[ev-type edges]]
               (let [from-here (shortest-edge-path here-tree edges)
                     resolved (cond
                                from-here
                                {:trace (into trace (path-fps from-here))
                                 :steps (count from-here)
                                 :scope :here
                                 :here? false}

                                (= ev-type (:type last-edge))
                                (here-target trace)

                                :else
                                (when-let [from-root (shortest-edge-path root-tree edges)]
                                  {:trace (path-fps from-root)
                                   :steps (count from-root)
                                   :scope :start
                                   :here? false}))]
                 (when resolved
                   (assoc resolved
                          :kind :event
                          :label (pr-str ev-type))))))
       vec))

(defn- context
  [{:keys [root nodes out check-deadlock? wayfinding]} {:keys [node trace steps] :as position}]
  (let [last-edge (:edge (peek steps))
        root-tree (:root-tree wayfinding)
        here-tree (cond
                    (= node root) root-tree
                    (:terminal? last-edge) {node nil}
                    :else (algo/shortest-path-tree out node))]
    {:root root
     :nodes nodes
     :out out
     :check-deadlock? check-deadlock?
     :position position
     :node node
     :trace trace
     :last-edge last-edge
     :root-tree root-tree
     :here-tree here-tree}))

(defn destinations
  "Compute \"Jump to\" destinations for `program` at `position`.

  Returns {:findings [...] :endings [...] :events [...]}; each destination has
  :kind, :label, :trace, :steps, :scope (:here or :start), :here?, and optional
  :detail and :bthreads."
  [program position]
  (let [{:keys [clean-finish-edges hot-finish-edges violation-edges
                hot-stopped-nodes cold-stuck-nodes hot-cycle-nodes all-edges]}
        (:wayfinding program)
        ctx (context program position)]
    {:findings (vec (concat (violation-destinations ctx violation-edges)
                            (hot-finish-destinations ctx hot-finish-edges)
                            (hot-stopped-destinations ctx hot-stopped-nodes)
                            (hot-cycle-destinations ctx hot-cycle-nodes)
                            (cold-stuck-destinations ctx cold-stuck-nodes)))
     :endings (ending-destinations ctx clean-finish-edges)
     :events (event-destinations ctx all-edges)}))
