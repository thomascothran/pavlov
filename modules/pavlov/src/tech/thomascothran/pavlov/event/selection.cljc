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
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            [tech.thomascothran.pavlov.event :as event]))

(defn- blocked
  [bthread->bids]
  (into #{}
        (comp (map second)
              (mapcat bid/block)
              (map event/type))
        bthread->bids))

(defn- event-blocked?
  [blocked-event-types block-where-index has-block-where? event-matcher e]
  (let [et (event/type e)]
    (or (contains? blocked-event-types et)
        (and has-block-where?
             (where-index/any-match? block-where-index et e event-matcher)))))

(defn- empty-seen
  []
  #?(:squint []
     :default #{}))

(defn- seen-contains?
  [seen e]
  #?(:squint (boolean (some #(= % e) seen))
     :default (contains? seen e)))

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

(defn- prioritized-bids*
  [bthreads-by-priority bthread->bid blocked-event-types block-where-index event-matcher]
  (if-let [tiers (seq (ordered-tiers bthreads-by-priority))]
    (let [has-block-where? (boolean (seq block-where-index))
          has-blocks? (or (boolean (seq blocked-event-types))
                          has-block-where?)]
      (loop [ts tiers]
        (if ts
          (let [winning
                (loop [names (seq (val (first ts)))
                       current-bid nil
                       rs nil
                       acc []
                       rejected (empty-seen)]
                  (cond
                    rs
                    (let [e (first rs)]
                      (if (and has-block-where? (seen-contains? rejected e))
                        (recur names current-bid (next rs) acc rejected)
                        (if (event-blocked? blocked-event-types
                                            block-where-index
                                            has-block-where?
                                            event-matcher
                                            e)
                          (recur names current-bid (next rs) acc
                                 (if has-block-where? (conj rejected e) rejected))
                          (recur names nil nil (conj acc current-bid) rejected))))

                    names
                    (let [b (get bthread->bid (first names))
                          req (when b (bid/request b))]
                      (if-let [req-seq (seq req)]
                        (if-not has-blocks?
                          (recur (next names) nil nil (conj acc b) rejected)
                          (recur (next names) b req-seq acc rejected))
                        (recur (next names) nil nil acc rejected)))

                    :else
                    acc))]
            (if (seq winning)
              winning
              (recur (next ts))))
          [])))
    []))

(defn prioritized-bids
  "Return all unblocked requesting bids from the highest priority tier that has
  at least one unblocked request.

  Higher tiers whose bids are all blocked or wait-only are skipped so they do
  not starve lower-priority requests."
  ([bthreads-by-priority bthread->bid]
   (prioritized-bids* bthreads-by-priority
                      bthread->bid
                      (blocked bthread->bid)
                      (where-index/index-from-bids bthread->bid :block-where)
                      nil))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (prioritized-bids* bthreads-by-priority
                      bthread->bid
                      blocked-event-types
                      (where-index/index-from-bids bthread->bid :block-where)
                      nil)))

;; ===========================|
;; event selection strategies |
;; ===========================|

(defn- tier-prioritized-events
  [bthread-names bthread->bid blocked-event-types block-where-index has-blocks? has-block-where? event-matcher]
  (loop [names (seq bthread-names)
         rs nil
         ordered? false
         result []
         accepted #?(:squint nil :default #{})
         rejected (empty-seen)]
    (cond
      rs
      (let [e (first rs)]
        (cond
          #?(:squint (seen-contains? result e)
             :default (contains? accepted e))
          (if ordered?
            (recur names nil false result accepted rejected)
            (recur names (next rs) false result accepted rejected))

          (and has-blocks? (seen-contains? rejected e))
          (recur names (next rs) ordered? result accepted rejected)

          (and has-blocks?
               (event-blocked? blocked-event-types
                               block-where-index
                               has-block-where?
                               event-matcher
                               e))
          (recur names (next rs) ordered? result accepted (conj rejected e))

          :else
          (recur names
                 (when-not ordered? (next rs))
                 false
                 (conj result e)
                 #?(:squint accepted :default (conj accepted e))
                 rejected)))

      names
      (let [b (get bthread->bid (first names))
            req (when b (bid/request b))]
        (if-let [req-seq (seq req)]
          (recur (next names) req-seq (not (set? req)) result accepted rejected)
          (recur (next names) nil false result accepted rejected)))

      :else
      result)))

(defn- prioritized-events*
  [bthreads-by-priority bthread->bid blocked-event-types block-where-index event-matcher]
  (if-let [tiers (seq (ordered-tiers bthreads-by-priority))]
    (let [has-block-where? (boolean (seq block-where-index))
          has-blocks? (or (boolean (seq blocked-event-types))
                          has-block-where?)]
      (loop [ts tiers]
        (if ts
          (let [events (tier-prioritized-events (val (first ts))
                                                bthread->bid
                                                blocked-event-types
                                                block-where-index
                                                has-blocks?
                                                has-block-where?
                                                event-matcher)]
            (if (seq events)
              events
              (recur (next ts))))
          [])))
    []))

(defn prioritized-events
  "Return all unblocked events eligible to be selected from the highest active
  priority tier (used for branching in model checking and LTS exploration)."
  ([bthreads-by-priority bthread->bid]
   (prioritized-events* bthreads-by-priority
                        bthread->bid
                        (blocked bthread->bid)
                        (where-index/index-from-bids bthread->bid :block-where)
                        nil))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (prioritized-events* bthreads-by-priority
                        bthread->bid
                        blocked-event-types
                        (where-index/index-from-bids bthread->bid :block-where)
                        nil)))

(defn- prioritized-event*
  [bthreads-by-priority bthread->bid blocked-event-types block-where-index event-matcher]
  (when-let [tiers (seq (ordered-tiers bthreads-by-priority))]
    (let [has-block-where? (boolean (seq block-where-index))
          has-blocks? (or (boolean (seq blocked-event-types))
                          has-block-where?)]
      (loop [ts tiers]
        (when ts
          (let [tier-event
                (loop [names (seq (val (first ts)))
                       rs nil
                       rejected (empty-seen)]
                  (cond
                    rs
                    (let [e (first rs)]
                      (if (and has-block-where? (seen-contains? rejected e))
                        (recur names (next rs) rejected)
                        (if (event-blocked? blocked-event-types
                                            block-where-index
                                            has-block-where?
                                            event-matcher
                                            e)
                          (recur names (next rs)
                                 (if has-block-where? (conj rejected e) rejected))
                          e)))

                    names
                    (let [b (get bthread->bid (first names))
                          req (when b (bid/request b))]
                      (if-let [req-seq (seq req)]
                        (if-not has-blocks?
                          (first req-seq)
                          (recur (next names) req-seq rejected))
                        (recur (next names) nil rejected)))

                    :else nil))]
            (if (some? tier-event)
              tier-event
              (recur (next ts)))))))))

(defn prioritized-event
  "Select one unblocked event from the highest priority tier that has an
  unblocked request, or `nil` when no requested event can proceed."
  ([bthreads-by-priority bthread->bid]
   (prioritized-event* bthreads-by-priority
                       bthread->bid
                       (blocked bthread->bid)
                       (where-index/index-from-bids bthread->bid :block-where)
                       nil))
  ([bthreads-by-priority bthread->bid blocked-event-types]
   (prioritized-event* bthreads-by-priority
                       bthread->bid
                       blocked-event-types
                       (where-index/index-from-bids bthread->bid :block-where)
                       nil)))

(defn- state-block-where-index
  [state bthread->bid]
  (if (contains? state :block-where-index)
    (get state :block-where-index)
    (where-index/index-from-bids bthread->bid :block-where)))

(defn selectable-events
  "Return all selectable unblocked winning-tier events for bprogram `state`,
  using its encapsulated indexes and configured `:event-matcher`."
  [state]
  (let [bthread->bid (get state :bthread->bid)]
    (prioritized-events*
     (or (get state :requests-by-priority)
         (get state :bthreads-by-priority))
     bthread->bid
     (get state :blocks {})
     (state-block-where-index state bthread->bid)
     (get state :event-matcher))))

(defn select-event
  "Select one winning unblocked event for bprogram `state`, or `nil` when no
  requested event can proceed, using its encapsulated indexes and configured
  `:event-matcher`."
  [state]
  (let [bthread->bid (get state :bthread->bid)]
    (prioritized-event*
     (or (get state :requests-by-priority)
         (get state :bthreads-by-priority))
     bthread->bid
     (get state :blocks {})
     (state-block-where-index state bthread->bid)
     (get state :event-matcher))))
