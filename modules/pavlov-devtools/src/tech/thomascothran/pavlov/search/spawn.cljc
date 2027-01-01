(ns tech.thomascothran.pavlov.search.spawn
  "Detect bthread instances that are spawned more than once while exploring a
  program's state space.

  Bthreads are stateful, and spawning does not reset them. A child built in a
  parent's literal step is one instance, handed over every time the step runs.
  During exploration that also happens when a second path reaches the step:
  the explorer restores registered bthreads by name, but cannot rewind a child
  that was not registered yet, so the second path spawns an instance that has
  already run, and the explored behavior is not the program's.

  The explorers keep a registry of every instance they have seen spawned, on
  any path. A transition that spawns an instance from the registry, or one
  instance under two names, marks the state it leads to. A marked state's only
  successor is a terminal
  `:pavlov/reused-bthread-instance` event with
  `:invariant-violated true`, which the model checker reports as a safety
  violation.

  Plain maps keep no state, so the same map may be spawned any number of
  times.

  This is a devtools check. Running a program does not check spawns."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bthread :as b]))

(def reused-bthread-instance
  :pavlov/reused-bthread-instance)

;; ---------------------------------------------------------------------------
;; Identity collections

(defn make-registry
  "A mutable identity set of every bthread instance spawned so far."
  []
  #?(:clj (java.util.Collections/newSetFromMap (java.util.IdentityHashMap.))
     :cljs (js/Set.)))

(defn- registered?
  [registry bthread]
  #?(:clj (.contains ^java.util.Set registry bthread)
     :cljs (.has registry bthread)))

(defn- register!
  [registry bthread]
  #?(:clj (.add ^java.util.Set registry bthread)
     :cljs (.add registry bthread)))

(defn- identity-map
  []
  #?(:clj (java.util.IdentityHashMap.)
     :cljs (js/Map.)))

(defn- lookup
  [m k]
  #?(:clj (.get ^java.util.IdentityHashMap m k)
     :cljs (.get m k)))

(defn- put!
  [m k v]
  #?(:clj (.put ^java.util.IdentityHashMap m k v)
     :cljs (.set m k v)))

(defn- identity-keys
  [m]
  #?(:clj (.keySet ^java.util.IdentityHashMap m)
     :cljs (es6-iterator-seq (.keys m))))

;; ---------------------------------------------------------------------------
;; Spawns on a transition

(defn- stateless?
  "A plain map is its own state, so it can be spawned again."
  [bthread]
  (or (nil? bthread)
      (identical? bthread (b/state bthread))))

(defn- bid-spawns
  "`[parent-name child-name child]` for each child in the bids of
  `notified-names` after a transition, and in the bids of those children.

  Spawns happen in the notification pass that produced the bid, so the bid of
  a bthread notified on this transition holds the children it spawned on this
  transition."
  [bthread->bid notified-names]
  (loop [queue (vec notified-names)
         visited #{}
         spawns []]
    (if (seq queue)
      (let [parent (peek queue)
            queue (pop queue)]
        (if (contains? visited parent)
          (recur queue visited spawns)
          (let [children (bid/bthreads (get bthread->bid parent))]
            (recur (into queue (map first) children)
                   (conj visited parent)
                   (into spawns
                         (map (fn [[child-name child]]
                                [parent child-name child]))
                         children)))))
      spawns)))

(defn- registrations
  "`[nil name bthread]` for each instance newly registered under a name.

  Covers children whose parent left no bid, such as a spawn-only parent."
  [prev-name->bthread name->bthread]
  (if (identical? prev-name->bthread name->bthread)
    []
    (into []
          (keep (fn [[bthread-name bthread]]
                  (when-not (identical? bthread
                                        (get prev-name->bthread bthread-name))
                    [nil bthread-name bthread])))
          name->bthread)))

(defn- reused-error
  [child-name parent-name]
  {:type reused-bthread-instance
   :bthread-name child-name
   :parent parent-name
   :message (str "Bthread " (pr-str child-name)
                 (when (some? parent-name)
                   (str ", spawned by " (pr-str parent-name)))
                 ", is an instance that has already been used. "
                 "A bthread in :bthreads must be a new instance each time it "
                 "is spawned, because spawning does not reset it. Create it in "
                 "a function step, e.g. (fn [_] {:bid {:bthreads {"
                 (pr-str child-name)
                 " (make-child)}}}), not in a literal step or a def.")
   :invariant-violated true
   :terminal true})

(defn- check-spawns!
  "Register each spawned instance. Return the error event for the first that
  is reused, or nil.

  An instance is reused if an earlier transition, on any path, spawned it, or
  if this transition spawns it twice. A registration of a child under the name
  a bid spawned it with is that same spawn."
  [registry spawns registrations]
  (let [batch (identity-map)
        check (fn [registration? error [parent-name child-name child]]
                (if (stateless? child)
                  error
                  (let [earlier-name (lookup batch child)]
                    (if (and registration? (= earlier-name child-name))
                      error
                      (let [reused? (or (some? earlier-name)
                                        (registered? registry child))]
                        (when (nil? earlier-name)
                          (put! batch child child-name))
                        (or error
                            (when reused?
                              (reused-error child-name parent-name))))))))
        error (as-> nil error
                (reduce (partial check false) error spawns)
                (reduce (partial check true) error registrations))]
    (run! #(register! registry %) (identity-keys batch))
    error))

(defn reused-error!
  "Register the bthreads in `spawns`, each `[parent-name child-name child]`.
  Return a `reused-bthread-instance` event if one was already registered, or
  appears twice, or nil."
  [registry spawns]
  (check-spawns! registry spawns []))

(defn init-error!
  "Check the bthreads of a program's initial state. Return a
  `reused-bthread-instance` event, or nil.

  Top-level bthreads count as spawned, so one instance under two names is
  reused."
  [registry named-bthreads init-state]
  (let [named-bthreads (seq named-bthreads)]
    (check-spawns! registry
                   (into (mapv (fn [[bthread-name bthread]]
                                 [nil bthread-name bthread])
                               named-bthreads)
                         (bid-spawns (:bthread->bid init-state)
                                     (map first named-bthreads)))
                   (registrations {} (:name->bthread init-state)))))

(defn step-error!
  "Check the bthreads spawned by stepping `state` to `next-state`, given the
  names of the bthreads the event notified. Return a `reused-bthread-instance`
  event, or nil."
  [registry state notified-names next-state]
  (check-spawns! registry
                 (bid-spawns (:bthread->bid next-state) notified-names)
                 (registrations (:name->bthread state)
                                (:name->bthread next-state))))

;; ---------------------------------------------------------------------------
;; Marked states

(defn mark
  "Mark `bp-state` with a reused-instance `error`, if any."
  [bp-state error]
  (cond-> bp-state
    error (assoc ::reused-bthread-instance error)))

(defn error
  "The reused-instance error `bp-state` is marked with, or nil."
  [bp-state]
  (get bp-state ::reused-bthread-instance))

(defn error-successor
  "For a marked state, `[error-event next-bp-state]`, its only successor."
  [bp-state]
  (when-let [error-event (error bp-state)]
    [error-event
     (-> bp-state
         (dissoc ::reused-bthread-instance)
         (assoc :last-event error-event))]))
