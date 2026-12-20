(ns ^:deprecated tech.thomascothran.pavlov.bprogram.deprecated.priority
  "Deprecated collection-based bthread prioritization and selection.

  Preserves legacy ordered (`[[name bthread] ...]`) and unordered
  (`{name bthread}`) collection semantics for `bprogram.ephemeral` while
  active namespaces transition to map-only bthreads and bid-level `:priority`."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.event :as event]))

;; =====================================|
;; Priority collection lifecycle (state)|
;; =====================================|

(defn ^:deprecated initial-bthread-priorities
  "Deprecated. Derive initial priority structure from input collection shape:
  a set for unordered map bprograms, or a vector for ordered tuple bprograms."
  [named-bthreads]
  (if (map? named-bthreads)
    (into #{} (map first) named-bthreads)
    (into [] (map first) named-bthreads)))

(defn ^:deprecated remove-bthread-names
  "Deprecated. Drop bthread names from the priority structure without changing
  its kind (vector vs. set)."
  [bthreads-by-priority removed-bthread-names]
  (let [removed-bthread-names (or removed-bthread-names #{})]
    (into (if (sequential? bthreads-by-priority) [] #{})
          (remove removed-bthread-names)
          bthreads-by-priority)))

(defn ^:deprecated splice-bthread-priorities
  "Deprecated. Given an existing collection of bthread priorities, splice child
  bthreads directly after their parents."
  [bthread-priorities parent->child-bthreads]
  (reduce (fn [acc curr-bthread-name]
            (if-let [child-bthread-names
                     (get parent->child-bthreads
                          curr-bthread-name)]
              (into acc (into [curr-bthread-name] child-bthread-names))
              (conj acc curr-bthread-name)))
          (if (sequential? bthread-priorities) [] #{})
          bthread-priorities))

(defn ^:deprecated spawn-bthread-priorities
  "Deprecated. Compute next priority collection for spawned bthreads while
  parent anchors still exist, then remove retired bthreads that were not
  respawned in the same pass."
  [bthreads-by-priority
   {:keys [spawned-bthread-names
           parent->child-bthreads
           retired-bthread-names]}]
  (let [spawned-bthread-names (or spawned-bthread-names #{})
        retired-bthread-names (or retired-bthread-names #{})
        with-spawns
        (if (seq spawned-bthread-names)
          (into (if (sequential? bthreads-by-priority) [] #{})
                (distinct)
                (-> bthreads-by-priority
                    ;; Keep spawning parents as priority anchors, including a
                    ;; parent that replaces itself under the same name.
                    (remove-bthread-names
                     (reduce disj spawned-bthread-names
                             (keys parent->child-bthreads)))
                    (splice-bthread-priorities parent->child-bthreads)))
          bthreads-by-priority)]
    (remove-bthread-names
     with-spawns
     (reduce disj retired-bthread-names spawned-bthread-names))))

;; =======================================|
;; Collection-based bid & event selection |
;; =======================================|

(defn- blocked
  [bthread->bids]
  (into #{}
        (comp (map second)
              (mapcat bid/block)
              (map event/type))
        bthread->bids))

(defn- requested-event-unblocked?
  [blocked-event-types requested-event]
  (not (contains? blocked-event-types (event/type requested-event))))

(defn- unblocked?
  [blocked-event-types bid]
  (boolean
   (some #(requested-event-unblocked? blocked-event-types %)
         (bid/request bid))))

(defn- first-unblocked-event
  [blocked-event-types request]
  (reduce (fn [_ requested-event]
            (when (requested-event-unblocked? blocked-event-types
                                              requested-event)
              (reduced [requested-event])))
          nil
          request))

(defn- prioritized-events-from-request
  [blocked-event-types request]
  (let [unblocked-events (remove #(contains? blocked-event-types
                                             (event/type %))
                                 request)]
    (if (set? request)
      unblocked-events
      (take 1 unblocked-events))))

(defn ^:deprecated prioritized-bids
  "Deprecated. Return all winning bids from a flat set (unordered) or
  sequential collection (ordered) of bthread names."
  ([bthreads-by-priority bthread->bid]
   (prioritized-bids bthreads-by-priority
                     bthread->bid
                     (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (let [unblocked-bid
         (fn [bthread-name]
           (let [bid (get bthread->bid bthread-name)]
             (when (unblocked? blocked-event-types bid)
               bid)))]
     (if (set? bthreads-by-priority)
       (into [] (keep unblocked-bid) bthreads-by-priority)
       (if-some [bid (some unblocked-bid bthreads-by-priority)]
         [bid]
         [])))))

(defn ^:deprecated prioritized-events
  "Deprecated. Return winning unblocked events for a flat set or sequential
  collection of bthread names."
  ([bthreads-by-priority bthread->bid]
   (prioritized-events bthreads-by-priority
                       bthread->bid
                       (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (into []
         (comp (map bid/request)
               (mapcat #(prioritized-events-from-request blocked-event-types %)))
         (prioritized-bids bthreads-by-priority
                           bthread->bid
                           blocked-event-types))))

(defn ^:deprecated prioritized-event
  "Deprecated. Select the single next unblocked event from a flat set or
  sequential collection of bthread names."
  ([bthreads-by-priority bthread->bid]
   (prioritized-event bthreads-by-priority
                      bthread->bid
                      (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (some-> (some (fn [bthread-name]
                   (some->> (get bthread->bid bthread-name)
                            bid/request
                            (first-unblocked-event blocked-event-types)))
                 bthreads-by-priority)
           first)))
