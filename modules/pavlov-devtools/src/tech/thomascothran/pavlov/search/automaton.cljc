(ns ^:no-doc tech.thomascothran.pavlov.search.automaton
  "Explore a program's state space by compiling each bthread into a table as
  it goes.

  A step function sees only its own state and the selected event, so the same
  two always give the same result. A *local state* is one bthread in one saved
  state with one bid. Each local state remembers where every event it has met
  led it, and the step function runs only the first time.

      payment, waiting on :paid
        :paid    -> payment, requesting :ship
        :shipped -> itself, because it is not listening
        :cancel  -> retired

  Local states are interned: there is one object for each. A *program state* is
  an array of the local states of its live bthreads. Stepping it looks up the
  event in each one's table, and comparing two program states compares object
  identities, not nested data.

  What a step function returns, and how its bid is validated, retired and
  indexed, is still decided by `bprogram.notification`, as it is at runtime.

  Steps must be deterministic. One that reads a clock or an atom has its first
  answer reused."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.search.spawn :as spawn])
  #?(:clj (:import [clojure.lang PersistentQueue]
                   [java.util HashMap])))

#?(:clj (set! *warn-on-reflection* true))

;; ---------------------------------------------------------------------------
;; Mutable tables

(defn- make-table
  []
  #?(:clj (HashMap.) :cljs (volatile! {})))

(defn- lookup
  [table k]
  #?(:clj (.get ^HashMap table k) :cljs (get @table k)))

(defn- put!
  [table k v]
  #?(:clj (.put ^HashMap table k v) :cljs (vswap! table assoc k v))
  v)

(defn- size
  [table]
  #?(:clj (.size ^HashMap table) :cljs (count @table)))

;; ---------------------------------------------------------------------------
;; Data

(deftype LocalState
  [bthread-name
   order          ; position of the bthread among others, see `name-order`
   ^long id
   bthread        ; restored to `saved` before it is notified
   saved
   bid
   requests       ; seq of events, or nil
   ordered?       ; whether only the first unblocked request counts
   priority
   blocks         ; set of event types, or nil
   block-where    ; index of `:block-where` matchers, or nil
   scheduler      ; scheduler state in which this is the only bthread
   transitions])  ; table of event -> LocalState, `retired` or Spawning

(deftype Spawning
  [local          ; LocalState of the parent, or nil when it retires
   children       ; vector of spawn trees, see `notify!`
   !check])       ; {:uses n :error event}, see `spawning-error!`

(def ^:private retired ::retired)

(deftype ProgramState
  [locals         ; array of LocalState sorted by `order`
   terminal?      ; whether a terminal event led here
   error          ; reused-instance event, or nil
   hash-code]
  #?@(:clj [Object
            (hashCode [_] (int hash-code))
            (equals [_ other]
              (let [^ProgramState other other
                    ^objects a locals
                    ^objects b (.-locals other)
                    n (alength a)]
                (and (= hash-code (.-hash-code other))
                     (= n (alength b))
                     (= terminal? (.-terminal? other))
                     (loop [i 0]
                       (cond
                         (= i n) true
                         (identical? (aget a i) (aget b i)) (recur (inc i))
                         :else false))
                     (= error (.-error other)))))]
      :cljs [IHash
             (-hash [_] hash-code)
             IEquiv
             (-equiv [_ other]
               (and (= hash-code (.-hash-code ^ProgramState other))
                    (= terminal? (.-terminal? ^ProgramState other))
                    (= (seq locals) (seq (.-locals ^ProgramState other)))
                    (= error (.-error ^ProgramState other))))]))

(defn- make-program-state
  [locals terminal? error]
  (let [n (alength ^objects locals)
        hash-code #?(:clj (loop [i 0 h (if terminal? 1 0)]
                            (if (< i n)
                              (let [^LocalState l (aget ^objects locals i)]
                                (recur (inc i)
                                       (long (unchecked-int
                                              (+ (* 31 h)
                                                 (* 0x9E3779B1 (.-id l)))))))
                              h))
                     :cljs (hash [terminal? (mapv #(.-id ^LocalState %) locals)]))]
    (ProgramState. locals terminal? error hash-code)))

;; ---------------------------------------------------------------------------
;; Local states

(defn- make-automata
  [event-matcher]
  {:event-matcher event-matcher
   :locals (make-table)
   :events (volatile! {})
   :orders (make-table)
   :registry (spawn/make-registry)})

(defn- name-order
  "Sort key that puts bthread names in the order a hash set iterates them.

  The runtime scheduler keeps the names of competing bthreads in hash sets, so
  this gives successors in the order it would. A set is a trie that branches on
  five bits of the hash at a time, lowest first. Names with equal hashes are
  ordered by first appearance."
  [automata bthread-name]
  (let [orders (:orders automata)]
    (or (lookup orders bthread-name)
        (let [h (hash bthread-name)
              trie-order (reduce (fn [acc shift]
                                   (+ (* 32 acc)
                                      (bit-and 31 (unsigned-bit-shift-right
                                                   #?(:clj (bit-and h 0xffffffff)
                                                      :cljs h)
                                                   shift))))
                                 0
                                 [0 5 10 15 20 25 30])]
          (put! orders bthread-name
                (+ (* 65536 trie-order) (size orders)))))))

(defn- canonical-event
  "The first event seen that equals `e`."
  [automata e]
  (let [events (:events automata)]
    (if-let [entry (find @events e)]
      (val entry)
      (do (vswap! events assoc e e) e))))

(defn- unspawned
  "`bid` without its `:bthreads`.

  A stored bid has already spawned, and its live children are local states of
  their own. Keeping them in the key would split states that differ only in
  which children a stateless spawner last started."
  [bid]
  (if (and (map? bid) (bid/bthreads bid))
    (dissoc bid :bthreads)
    bid))

(defn- make-scheduler
  "Scheduler state in which `bthread-name` is the only bthread."
  [automata bthread-name bthread bid]
  (let [event-matcher (:event-matcher automata)
        bids {bthread-name bid}]
    (reduce (fn [state index-key]
              (notification/index-bid-events state bthread-name bid index-key))
            (cond-> {:name->bthread {bthread-name bthread}
                     :bthread->bid bids
                     :wait-where-index (where-index/index-from-bids bids :wait-where)}
              (some? event-matcher) (assoc :event-matcher event-matcher))
            [:requests :waits :blocks])))

(defn- intern-local!
  "The LocalState of `bthread` as it is now, having offered `bid`."
  [automata bthread-name bthread bid]
  (let [locals (:locals automata)
        saved (b/state bthread)
        bid (unspawned bid)
        k [bthread-name saved bid]]
    (or (lookup locals k)
        (let [requests (bid/request bid)
              scheduler (make-scheduler automata bthread-name bthread bid)]
          (put! locals k
                (LocalState. bthread-name
                             (name-order automata bthread-name)
                             (size locals)
                             bthread
                             saved
                             bid
                             (seq (mapv #(canonical-event automata %) requests))
                             (not (set? requests))
                             (priority/bid-priority bid bthread-name)
                             (not-empty (into #{} (keys (:blocks scheduler))))
                             (not-empty (where-index/index-from-bids
                                         {bthread-name bid} :block-where))
                             scheduler
                             (make-table)))))))

(defn- notify!
  "Notify one bthread of `event`, then start the children it spawns, and
  theirs. Returns a spawn tree:

    :name      the bthread's name
    :bthread   the bthread
    :local     what `->local` makes of its bid, or nil when it retired
    :children  the spawn trees of its children"
  [automata ->local scheduler bthread-name bthread event]
  (let [{bids :bthread->bid
         children :bthreads} (notification/notify-bthreads! scheduler event
                                                            [bthread-name])
        event-matcher (:event-matcher automata)]
    {:name bthread-name
     :bthread bthread
     :local (when-let [bid (get bids bthread-name)]
              (->local automata bthread-name bthread bid))
     :children (mapv (fn [[child-name child]]
                       (notify! automata
                                ->local
                                (cond-> {:name->bthread {child-name child}}
                                  (some? event-matcher)
                                  (assoc :event-matcher event-matcher))
                                child-name
                                child
                                nil))
                     children)}))

(defn- notify-local!
  [automata ->local ^LocalState local event]
  (b/set-state (.-bthread local) (.-saved local))
  (notify! automata ->local (.-scheduler local) (.-bthread-name local) (.-bthread local)
           event))

;; ---------------------------------------------------------------------------
;; Spawning

(defn- tree-spawns
  "`[parent-name child-name child]` for every child in a spawn tree. A parent
  that retired is not named."
  [{:keys [name local children]}]
  (into []
        (mapcat (fn [child]
                  (cons [(when local name) (:name child) (:bthread child)]
                        (tree-spawns child))))
        children))

(defn- spawning-error!
  "The reused-instance error of taking a transition that spawns, or nil.

  A step that builds its children spawns new instances each time it runs. One
  that holds them, in a literal bid or a closure, hands over the same instances
  again. The two look alike the first time, so the second time the transition is
  taken, the step is run once more, only to see which it is."
  [automata local event ^Spawning spawning]
  (let [!check (.-!check spawning)
        {:keys [uses error]} @!check]
    (if (and (nil? error) (= 1 uses))
      (let [error (spawn/reused-error! (:registry automata)
                                       (tree-spawns
                                        (notify-local! automata (constantly true)
                                                       local event)))]
        (vreset! !check {:uses 2 :error error})
        error)
      (do
        (when (zero? uses)
          (vreset! !check {:uses 1 :error error}))
        error))))

(defn- place-children
  "Add the bthreads in `spawn-trees` to `locals`, sorted.

  Children start a generation at a time. A child replaces a live bthread of the
  same name, and the later of two children with one name wins."
  [locals spawn-trees]
  (loop [by-name (into {}
                       (map (juxt #(.-bthread-name ^LocalState %) identity))
                       locals)
         generation spawn-trees]
    (if (seq generation)
      (let [started (into {} (map (juxt :name identity)) generation)]
        (recur (reduce-kv (fn [by-name child-name {:keys [local]}]
                            (if local
                              (assoc by-name child-name local)
                              (dissoc by-name child-name)))
                          by-name
                          started)
               (into [] (mapcat :children) (vals started))))
      (object-array (sort-by #(.-order ^LocalState %) (vals by-name))))))

;; ---------------------------------------------------------------------------
;; Program states

(defn- initial-state
  [automata named-bthreads]
  (let [scheduler (cond-> {:name->bthread named-bthreads}
                    (some? (:event-matcher automata))
                    (assoc :event-matcher (:event-matcher automata)))
        trees (mapv (fn [[bthread-name bthread]]
                      (notify! automata intern-local! scheduler bthread-name bthread nil))
                    named-bthreads)
        error (spawn/reused-error! (:registry automata)
                                   (into (mapv (fn [[bthread-name bthread]]
                                                 [nil bthread-name bthread])
                                               named-bthreads)
                                         (mapcat tree-spawns)
                                         trees))]
    (make-program-state (place-children (keep :local trees)
                                        (mapcat :children trees))
                        false
                        error)))

(defn- event-blocked?
  [automata blockers e]
  (let [event-type (event/type e)]
    (loop [blockers (seq blockers)]
      (if blockers
        (let [^LocalState l (first blockers)]
          (if (or (when-let [blocks (.-blocks l)]
                    (contains? blocks event-type))
                  (when-let [block-where (.-block-where l)]
                    (where-index/any-match? block-where event-type e
                                            (:event-matcher automata))))
            true
            (recur (next blockers))))
        false))))

(defn- add-requests
  "Add the events `local` may have selected to `accepted`: every unblocked
  request in a set, or the first in a sequence."
  [automata blockers ^LocalState local accepted]
  (loop [requests (.-requests local)
         accepted accepted]
    (if requests
      (let [e (first requests)
            seen? (contains? (:seen accepted) e)]
        (if (and (not seen?) (event-blocked? automata blockers e))
          (recur (next requests) accepted)
          (let [accepted (if seen?
                           accepted
                           {:seen (conj (:seen accepted) e)
                            :events (conj (:events accepted) e)})]
            (if (.-ordered? local)
              accepted
              (recur (next requests) accepted)))))
      accepted)))

(defn- selectable-events
  "The events `event.selection/selectable-events` would return: those of the
  highest priority with an unblocked request."
  [automata ^ProgramState state]
  (let [locals (.-locals state)
        n (alength ^objects locals)
        requesters (loop [i 0 out []]
                     (if (< i n)
                       (let [^LocalState l (aget ^objects locals i)]
                         (recur (inc i) (if (.-requests l) (conj out l) out)))
                       out))
        blockers (loop [i 0 out []]
                   (if (< i n)
                     (let [^LocalState l (aget ^objects locals i)]
                       (recur (inc i) (if (or (.-blocks l) (.-block-where l))
                                        (conj out l)
                                        out)))
                     out))]
    (loop [requesters requesters]
      (if (seq requesters)
        (let [top (reduce (fn [top ^LocalState l]
                            (let [p (.-priority l)]
                              (if (or (nil? top) (> p top)) p top)))
                          nil
                          requesters)
              top? (fn [^LocalState l] (== top (.-priority l)))
              events (:events
                      (reduce (fn [accepted l]
                                (if (top? l)
                                  (add-requests automata blockers l accepted)
                                  accepted))
                              {:seen #{} :events []}
                              requesters))]
          (if (seq events)
            events
            (recur (into [] (remove top?) requesters))))
        []))))

(defn- transition
  "Where `event` takes `local`: a LocalState, `retired`, or a Spawning."
  [automata ^LocalState local event]
  (let [transitions (.-transitions local)]
    (or (lookup transitions event)
        (put! transitions event
              (if (contains? (notification/bthreads-to-notify (.-scheduler local)
                                                              event)
                             (.-bthread-name local))
                (let [{next-local :local :keys [children] :as tree}
                      (notify-local! automata intern-local! local event)]
                  (cond
                    (seq children)
                    (Spawning. next-local children
                               (volatile! {:uses 0
                                           :error (spawn/reused-error!
                                                   (:registry automata)
                                                   (tree-spawns tree))}))

                    (some? next-local) next-local
                    :else retired))
                local)))))

(defn- step
  "The program state `event` leads to from `state`."
  [automata ^ProgramState state event]
  (let [locals (.-locals state)
        n (alength ^objects locals)
        out (object-array n)
        terminal? (boolean (event/terminal? event))]
    (loop [i 0
           live 0
           spawn-trees nil
           error nil]
      (if (< i n)
        (let [^LocalState local (aget ^objects locals i)
              t (transition automata local event)]
          (cond
            (identical? retired t)
            (recur (inc i) live spawn-trees error)

            (instance? Spawning t)
            (let [next-local (.-local ^Spawning t)
                  spawn-error (spawning-error! automata local event t)]
              (when next-local
                (aset ^objects out live next-local))
              (recur (inc i)
                     (if next-local (inc live) live)
                     (into (or spawn-trees []) (.-children ^Spawning t))
                     (or error spawn-error)))

            :else
            (do (aset ^objects out live t)
                (recur (inc i) (inc live) spawn-trees error))))
        (let [out (if (= live n)
                    out
                    (let [trimmed (object-array live)]
                      (dotimes [i live]
                        (aset ^objects trimmed i (aget ^objects out i)))
                      trimmed))]
          (make-program-state (if spawn-trees
                                (place-children out spawn-trees)
                                out)
                              terminal?
                              error))))))

(defn- successors
  "`[[event program-state] ...]`. The only successor of a state that reused a
  bthread instance is the error."
  [automata ^ProgramState state]
  (cond
    (.-error state)
    [[(.-error state) (make-program-state (.-locals state) true nil)]]

    (.-terminal? state)
    []

    :else
    (mapv (fn [e] [e (step automata state e)])
          (selectable-events automata state))))

;; ---------------------------------------------------------------------------
;; Exploration

(defn explore
  "Explore the program breadth first.

  Returns
  - `:states`    program states; a state's id is its index, in order of discovery
  - `:edges`     vector of `{:from id :to id :event e}`
  - `:truncated` whether `:max-nodes` cut the exploration short

  The initial state's id is 0."
  [named-bthreads {:keys [max-nodes event-matcher]}]
  (let [automata (make-automata event-matcher)
        ids (make-table)
        root (initial-state automata named-bthreads)
        over-limit? (fn [states] (and max-nodes (>= (count states) max-nodes)))
        result (fn [states edges truncated?]
                 {:states (persistent! states)
                  :edges (persistent! edges)
                  :truncated truncated?})]
    (put! ids root 0)
    (cond
      (and max-nodes (<= max-nodes 0))
      (result (transient []) (transient []) true)

      ;; The root alone reaches the limit, so it is not expanded.
      (= 1 max-nodes)
      (result (transient [root])
              (transient [])
              (boolean (some (fn [[_ next-state]] (nil? (lookup ids next-state)))
                             (successors automata root))))

      :else
      (loop [queue (conj #?(:clj PersistentQueue/EMPTY
                            :cljs cljs.core/PersistentQueue.EMPTY)
                         root)
             states (transient [root])
             edges (transient [])]
        (if-let [state (peek queue)]
          (if (over-limit? states)
            (result states edges true)
            (let [from (lookup ids state)
                  [queue states edges]
                  (reduce (fn [[queue states edges] [e next-state]]
                            (let [known (lookup ids next-state)
                                  to (or known (put! ids next-state (count states)))]
                              [(if known queue (conj queue next-state))
                               (if known states (conj! states next-state))
                               (conj! edges {:from from :to to :event e})]))
                          [(pop queue) states edges]
                          (successors automata state))]
              (recur queue states edges)))
          (result states edges false))))))

(defn hot?
  "Whether any live bthread of a program state is hot."
  [^ProgramState state]
  (boolean (some (fn [^LocalState l] (bid/hot (.-bid l))) (.-locals state))))

(defn- merge-indexes
  [locals index-key]
  (transduce (map (fn [^LocalState l] (get (.-scheduler l) index-key)))
             (completing (fn [merged index] (merge-with into merged index)))
             {}
             locals))

(defn describe
  "A program state as plain data, with the scheduler's own indexes."
  [^ProgramState state]
  (let [locals (.-locals state)
        bthread->bid (into {}
                           (map (fn [^LocalState l] [(.-bthread-name l) (.-bid l)]))
                           locals)]
    {:bthread->bid bthread->bid
     :bthreads-by-priority (priority/init-priorities bthread->bid)
     :saved-bthread-states (into {}
                                 (map (fn [^LocalState l]
                                        [(.-bthread-name l) (.-saved l)]))
                                 locals)
     :requests (merge-indexes locals :requests)
     :waits (merge-indexes locals :waits)
     :blocks (merge-indexes locals :blocks)
     :hot (hot? state)}))
