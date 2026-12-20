(ns tech.thomascothran.pavlov.event.selection
  "Event and bid selection over bid-priority tiers.

  `bthreads-by-priority` is a descending secondary index
  `{priority #{bthread-names}}` pointing into `bthread->bid`, where each key
  is a numeric bid priority and its set names the bthreads whose current bid
  carries that priority.

  Selection checks tiers from highest priority to lowest so higher-priority
  unblocked requests preempt lower ones, while bids sharing the winning
  priority compete equally (runtime picks one event; model checking branches on
  all of them). If every bid at a higher priority is blocked or wait-only,
  selection falls through to the next lower tier."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.event :as event]))

(defn- blocked
  [bthread->bids]
  (into #{}
        (comp (map second)
              (mapcat bid/block)
              (map event/type))
        bthread->bids))

(defn- first-unblocked-request
  [blocked-event-types has-blocks? req]
  (when-let [rs (seq req)]
    (if-not has-blocks?
      (first rs)
      (loop [rs rs]
        (when rs
          (let [e (first rs)]
            (if (contains? blocked-event-types (event/type e))
              (recur (next rs))
              e)))))))

(defn- ordered-tiers
  [bthreads-by-priority]
  (cond
    (nil? bthreads-by-priority) nil
    (priority/descending-tiers? bthreads-by-priority) bthreads-by-priority
    (map? bthreads-by-priority) (priority/->tiers bthreads-by-priority)
    :else
    (throw (ex-info
            (str "Expected bthreads-by-priority to be a map of "
                 "{priority #{bthread-names}}")
            {:bthreads-by-priority bthreads-by-priority}))))

(defn prioritized-bids
  "Return all unblocked requesting bids from the highest priority tier that has
  at least one unblocked request.

  Higher tiers whose bids are all blocked or wait-only are skipped so they do
  not starve lower-priority requests."
  ([bthreads-by-priority bthread->bid]
   (prioritized-bids bthreads-by-priority
                     bthread->bid
                     (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (if-let [tiers (seq (ordered-tiers bthreads-by-priority))]
     (let [has-blocks? (boolean (seq blocked-event-types))]
       (loop [ts tiers]
         (if ts
           (let [winning
                 (loop [names (seq (val (first ts)))
                        acc []]
                   (if names
                     (let [b (get bthread->bid (first names))]
                       (if (and b
                                (some? (first-unblocked-request
                                        blocked-event-types
                                        has-blocks?
                                        (bid/request b))))
                         (recur (next names) (conj acc b))
                         (recur (next names) acc)))
                     acc))]
             (if (seq winning)
               winning
               (recur (next ts))))
           [])))
     [])))

;; ===========================|
;; event selection strategies |
;; ===========================|

(defn- tier-prioritized-events
  [bthread-names bthread->bid blocked-event-types has-blocks?]
  (loop [names (seq bthread-names)
         rs nil
         result []
         seen #?(:squint nil :default #{})]
    (cond
      rs
      (let [e (first rs)]
        (if (and has-blocks?
                 (contains? blocked-event-types (event/type e)))
          (recur names (next rs) result seen)
          #?(:squint
             (if (some #(= % e) result)
               (recur names (next rs) result seen)
               (recur names (next rs) (conj result e) seen))
             :default
             (if (contains? seen e)
               (recur names (next rs) result seen)
               (recur names (next rs) (conj result e) (conj seen e))))))

      names
      (let [b (get bthread->bid (first names))
            req (when b (bid/request b))]
        (if-let [req-seq (seq req)]
          (if (set? req)
            (recur (next names) req-seq result seen)
            (let [e (first-unblocked-request blocked-event-types has-blocks? req)]
              (if (some? e)
                #?(:squint
                   (if (some #(= % e) result)
                     (recur (next names) nil result seen)
                     (recur (next names) nil (conj result e) seen))
                   :default
                   (if (contains? seen e)
                     (recur (next names) nil result seen)
                     (recur (next names) nil (conj result e) (conj seen e))))
                (recur (next names) nil result seen))))
          (recur (next names) nil result seen)))

      :else
      result)))

(defn prioritized-events
  "Return all unblocked events eligible to be selected from the highest active
  priority tier (used for branching in model checking and LTS exploration)."
  ([bthreads-by-priority bthread->bid]
   (prioritized-events bthreads-by-priority
                       bthread->bid
                       (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (if-let [tiers (seq (ordered-tiers bthreads-by-priority))]
     (let [has-blocks? (boolean (seq blocked-event-types))]
       (loop [ts tiers]
         (if ts
           (let [events (tier-prioritized-events (val (first ts))
                                                 bthread->bid
                                                 blocked-event-types
                                                 has-blocks?)]
             (if (seq events)
               events
               (recur (next ts))))
           [])))
     [])))

(defn prioritized-event
  "Select one unblocked event from the highest priority tier that has an
  unblocked request, or `nil` when no requested event can proceed."
  ([bthreads-by-priority bthread->bid]
   (prioritized-event bthreads-by-priority
                      bthread->bid
                      (blocked bthread->bid)))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (when-let [tiers (seq (ordered-tiers bthreads-by-priority))]
     (let [has-blocks? (boolean (seq blocked-event-types))]
       (loop [ts tiers]
         (when ts
           (let [tier-event
                 (loop [names (seq (val (first ts)))]
                   (when names
                     (let [b (get bthread->bid (first names))
                           e (when b
                               (first-unblocked-request blocked-event-types
                                                        has-blocks?
                                                        (bid/request b)))]
                       (if (some? e)
                         e
                         (recur (next names))))))]
             (if (some? tier-event)
               tier-event
               (recur (next ts))))))))))
