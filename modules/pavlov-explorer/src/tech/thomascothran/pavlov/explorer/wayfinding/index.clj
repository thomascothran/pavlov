(ns tech.thomascothran.pavlov.explorer.wayfinding.index
  "Precomputed reachability sets, outcome classifications, and root
  shortest-path tree for an explored program's LTS."
  (:require [tech.thomascothran.pavlov.graph.algo :as algo]))

(defn hot-node?
  [nodes node-id]
  (boolean (some :hot? (vals (get nodes node-id)))))

(defn hot-bthreads-at
  [nodes node-id]
  (->> (get nodes node-id)
       (keep (fn [[bt {:keys [hot?]}]] (when hot? bt)))
       (sort-by pr-str)
       vec))

(defn- reverse-adjacency
  [out]
  (reduce-kv
   (fn [acc from edges]
     (reduce (fn [m {:keys [to]}]
               (update m to (fnil conj #{}) from))
             acc
             edges))
   {}
   out))

(defn- reverse-reachable
  "All node IDs that can reach at least one node in `seeds` (including `seeds`)."
  [rev seeds]
  (let [seeds (set seeds)]
    (loop [visited seeds
           frontier seeds]
      (if (empty? frontier)
        visited
        (let [next-frontier (into #{}
                                  (comp (mapcat rev)
                                        (remove visited))
                                  frontier)]
          (recur (into visited next-frontier)
                 next-frontier))))))

(defn- hot-cycle-node-ids
  "All hot node IDs from which a cycle staying entirely inside hot nodes is
  reachable. Computed in O(V + E) by iteratively pruning hot nodes whose
  out-degree inside the hot subgraph is zero."
  [nodes out]
  (let [hot? (into #{} (filter #(hot-node? nodes %)) (keys nodes))
        hot-out (into {}
                      (map (fn [u]
                             [u (into #{}
                                      (comp (map :to)
                                            (filter hot?))
                                      (get out u))]))
                      hot?)
        hot-in (reduce-kv
                (fn [acc u vs]
                  (reduce (fn [m v] (update m v (fnil conj #{}) u))
                          acc
                          vs))
                {}
                hot-out)
        out-deg (into {} (map (fn [[u vs]] [u (count vs)])) hot-out)
        zeros (into [] (keep (fn [[u d]] (when (zero? d) u))) out-deg)]
    (loop [queue zeros
           deg out-deg
           removed #{}]
      (if-let [u (peek queue)]
        (let [queue (pop queue)]
          (if (contains? removed u)
            (recur queue deg removed)
            (let [removed (conj removed u)
                  [queue deg]
                  (reduce (fn [[q d] pred]
                            (if (contains? removed pred)
                              [q d]
                              (let [nd (dec (get d pred 0))]
                                [(if (zero? nd) (conj q pred) q)
                                 (assoc d pred nd)])))
                          [queue deg]
                          (get hot-in u))]
              (recur queue deg removed))))
        (into #{} (remove removed) hot?)))))

(defn build
  "Precompute reachability sets, outcome classifications, and the root
  shortest-path tree for an explored program."
  [{:keys [root nodes out check-deadlock? truncated?]}]
  (let [edges (into [] (mapcat val) out)
        rev (reverse-adjacency out)
        terminal-edges (filterv :terminal? edges)
        terminal-targets (into #{} (map :to) terminal-edges)
        clean-finish-edges (filterv #(and (not (:violation? %))
                                          (not (hot-node? nodes (:to %))))
                                    terminal-edges)
        hot-finish-edges (filterv #(and (not (:violation? %))
                                        (hot-node? nodes (:to %)))
                                  terminal-edges)
        violation-edges (filterv :violation? edges)
        leaf-nodes (into #{}
                         (filter (fn [id]
                                   (and (empty? (get out id))
                                        (not (contains? terminal-targets id)))))
                         (keys nodes))
        edge-nodes (if truncated? leaf-nodes #{})
        hot-stopped-nodes (if truncated?
                            #{}
                            (into #{} (filter #(hot-node? nodes %)) leaf-nodes))
        cold-stuck-nodes (if (and (not truncated?) check-deadlock?)
                           (into #{} (remove #(hot-node? nodes %)) leaf-nodes)
                           #{})
        hot-cycle-nodes (if truncated?
                          #{}
                          (hot-cycle-node-ids nodes out))
        reachability
        {:has-clean-finish? (boolean (seq clean-finish-edges))
         :can-finish (reverse-reachable rev (map :to clean-finish-edges))
         :can-violate (reverse-reachable rev (map :from violation-edges))
         :can-break-promise (reverse-reachable
                             rev
                             (concat (map :to hot-finish-edges)
                                     hot-stopped-nodes
                                     hot-cycle-nodes))
         :can-get-stuck (reverse-reachable rev cold-stuck-nodes)
         :can-hit-edge (reverse-reachable rev edge-nodes)}]
    {:root-tree (algo/shortest-path-tree out root)
     :reachability reachability
     :clean-finish-edges clean-finish-edges
     :hot-finish-edges hot-finish-edges
     :violation-edges violation-edges
     :hot-stopped-nodes hot-stopped-nodes
     :cold-stuck-nodes cold-stuck-nodes
     :hot-cycle-nodes hot-cycle-nodes
     :all-edges edges}))

(defn radar-badges
  "Outcome badges describing what remains reachable if `edge` is chosen."
  [program edge]
  (let [{:keys [has-clean-finish? can-finish can-violate can-break-promise
                can-get-stuck can-hit-edge]}
        (get-in program [:wayfinding :reachability])
        to (:to edge)
        can-finish? (contains? can-finish to)
        can-violate? (or (:violation? edge) (contains? can-violate to))
        can-break-promise? (contains? can-break-promise to)
        can-get-stuck? (contains? can-get-stuck to)
        can-hit-edge? (contains? can-hit-edge to)]
    (cond-> []
      can-finish?
      (conj {:kind :finish :label "can finish"})

      can-violate?
      (conj {:kind :violation :label "can violate rule"})

      can-break-promise?
      (conj {:kind :promise :label "can break promise"})

      can-get-stuck?
      (conj {:kind :stuck :label "can get stuck"})

      (and has-clean-finish? (not can-finish?))
      (conj {:kind :no-finish :label "no path to finish"})

      can-hit-edge?
      (conj {:kind :edge :label "reaches exploration limit"}))))
