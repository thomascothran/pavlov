(ns tech.thomascothran.pavlov.explorer.program
  "Turn a catalogue entry into the data the explorer pages are built from.

  A catalogue entry is a map:

    :id          - string or simple keyword; names the program in the address
    :name        - shown to the user
    :description - shown to the user
    :make-config - function of no arguments returning a fresh model-check
                   config (see `tech.thomascothran.pavlov.model.check/check`).
                   Without `:max-nodes`, exploration stops at 5,000 nodes.
                   It is called every time the program is built, because
                   bthreads are stateful. Pass a var so a re-evaluated
                   definition is picked up when the program is reloaded.
    :sources     - optional map of bthread name -> var whose source is shown
                   as that bthread's code

  The program is explored with `graph/->lts`, the same way the model checker
  explores it."
  (:require [clojure.repl :as repl]
            [tech.thomascothran.pavlov.bid :as bid]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.explorer.wayfinding :as wayfinding]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.model.check :as check]))

(defn program-id
  "The entry's id as it appears in a page address."
  [entry]
  (let [id (:id entry)]
    (if (keyword? id) (name id) (str id))))

(defn fingerprint
  "Short, stable name for an event, used to record a step in a page address.
  It depends only on the event's value, so an address keeps meaning the same
  events after the program is rebuilt."
  [event]
  (format "%08x" (hash event)))

(defn bthread-token
  "Stable URL token for a configured bthread name."
  [bthread-name]
  (if (keyword? bthread-name)
    (subs (str bthread-name) 1)
    (pr-str bthread-name)))

(defn resolve-muted
  "Match raw URL mute tokens against configured bthread names in `roles`,
  returning a set of valid bthread names (ignoring unknown tokens)."
  [roles tokens]
  (if (empty? tokens)
    #{}
    (let [lookup (reduce (fn [m k]
                           (assoc m (bthread-token k) k (pr-str k) k))
                         {}
                         (keys roles))]
      (into #{} (keep lookup) tokens))))

(defn- filter-bthreads
  [bthreads muted]
  (if (empty? muted)
    bthreads
    (cond
      (map? bthreads) (apply dissoc bthreads muted)
      (sequential? bthreads) (into [] (remove (comp muted first)) bthreads)
      :else bthreads)))

(defn- mute-config
  [config muted]
  (if (empty? muted)
    config
    (-> config
        (update :bthreads filter-bthreads muted)
        (update :environment-bthreads filter-bthreads muted)
        (update :safety-bthreads filter-bthreads muted))))

(def role-order [:rule :environment :safety :spawned])

(defn- roles
  [{:keys [bthreads environment-bthreads safety-bthreads]}]
  (merge (zipmap (map first bthreads) (repeat :rule))
         (zipmap (map first environment-bthreads) (repeat :environment))
         (zipmap (map first safety-bthreads) (repeat :safety))))

(defn- node->bthreads
  "What each bthread is doing at a node: bthread name -> state and bid parts."
  [{:keys [bthread->bid saved-bthread-states]}]
  (into {}
        (map (fn [[bthread-name state]]
               (let [{:keys [priority request wait-on block wait-where block-where hot]}
                     (bid/->map (get bthread->bid bthread-name))]
                 [bthread-name
                  (cond-> {:state state
                           :priority priority
                           :request (set request)
                           :wait-on (set wait-on)
                           :block (set block)
                           :hot? (boolean hot)}
                    (seq wait-where) (assoc :wait-where wait-where)
                    (seq block-where) (assoc :block-where block-where))])))

        saved-bthread-states))

(defn- source-of
  [v]
  (when (var? v)
    (try (repl/source-fn (symbol v))
         (catch Exception _ nil))))

(def default-max-nodes
  "Exploration limit for a config that sets no `:max-nodes`. The model checker
  has no limit in that case; the explorer has one so that opening a program
  that never ends cannot hang the page."
  5000)

(defn build
  "Explore a catalogue entry's program, optionally with a set of `muted`
  bthread names omitted from the run. Returns:

    :id :name :description
    :check-deadlock? - false when the config turns deadlock checking off
    :truncated?      - true when exploration stopped at `:max-nodes`
    :root            - id of the starting node
    :roles           - bthread name -> :rule, :environment or :safety
    :muted           - set of muted bthread names (empty for baseline)
    :sources         - bthread name -> source text, where available
    :nodes           - node id -> bthread name -> {:state :priority :request :wait-on :block :hot?}
                       (plus optional :wait-where and :block-where when non-empty)
    :out             - node id -> vector of edges leaving it, each
                       {:from :to :event :fingerprint :type :terminal?
                        :violation? :requested-by}
    :event-matcher   - optional EventMatcher from the config, when supplied
    :wayfinding      - precomputed reachability sets and root shortest-path tree"
  ([entry] (build entry #{}))
  ([entry muted]
   (let [config ((:make-config entry))
         all-roles (roles config)
         muted-set (into #{} (filter #(contains? all-roles %)) muted)
         active-config (mute-config config muted-set)
         event-matcher (:event-matcher config)
         lts (graph/->lts (check/assemble-bthreads active-config)
                          (cond-> {:max-nodes (:max-nodes config default-max-nodes)}
                            (some? event-matcher) (assoc :event-matcher event-matcher)))
         edges (mapv (fn [{:keys [from event] :as edge}]
                       (assoc edge
                              :fingerprint (fingerprint event)
                              :type (e/type event)
                              :terminal? (boolean (e/terminal? event))
                              :violation? (boolean (and (map? event)
                                                        (:invariant-violated event)))
                              :requested-by (vec (sort-by pr-str
                                                          (get-in lts [:nodes from :requests event])))))
                     (:edges lts))
         built {:id (program-id entry)
                :name (:name entry)
                :description (:description entry)
                :check-deadlock? (not= false (:check-deadlock? config))
                :truncated? (boolean (:truncated lts))
                :root (:root lts)
                :roles all-roles
                :muted muted-set
                :sources (into {}
                               (keep (fn [[bthread-name v]]
                                       (when-let [source (source-of v)]
                                         [bthread-name source])))
                               (:sources entry))
                :nodes (update-vals (:nodes lts) node->bthreads)
                :out (group-by :from edges)}
         built (cond-> built
                 (some? event-matcher) (assoc :event-matcher event-matcher))]
     (assoc built :wayfinding (wayfinding/build-index built)))))
