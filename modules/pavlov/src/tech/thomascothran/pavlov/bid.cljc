(ns tech.thomascothran.pavlov.bid
  "Functions to normalize and transform Pavlov bids through the `Bid` and
  optional `ConditionalBid` protocols.

  Never assume that a bid is a plain map; custom `Bid` implementations may be
  records or reified objects, and need not implement `ConditionalBid`."
  (:refer-clojure :exclude [update])
  (:require [tech.thomascothran.pavlov.bid.proto :as proto]
            [tech.thomascothran.pavlov.bid.defaults]))

(defn- non-empty-where?
  [v]
  (and (some? v)
       (or (not (map? v))
           (boolean (seq v)))))

(defn- set-canonical-key
  [m k v]
  (cond
    (or (= k :request) (= k :wait-on) (= k :block))
    (assoc m k (or v #{}))

    (or (= k :wait-where) (= k :block-where))
    (if (non-empty-where? v)
      (assoc m k v)
      (dissoc m k))

    (or (= k :bthreads) (= k :hot) (= k :priority))
    (if (some? v)
      (assoc m k v)
      (dissoc m k))

    :else
    (assoc m k v)))

(defn ->map
  "Convert a `Bid` to a canonical plain map via the `Bid` and optional
  `ConditionalBid` protocols.

  Returns `nil` when `bid` is `nil`. Always includes `:request`, `:wait-on`,
  and `:block` (defaulting `nil` protocol values to `#{}`); includes
  `:wait-where` and `:block-where` when `ConditionalBid` returns a non-nil,
  non-empty value; includes `:bthreads`, `:hot`, and `:priority` only when
  their protocol values are non-nil.

  With `overrides`, applies `overrides` to the resulting map when `bid` is
  non-nil, preserving the same canonical defaults and nil-omission rules."
  ([bid]
   (when (some? bid)
     (let [wait-where (proto/wait-where bid)
           block-where (proto/block-where bid)
           bthreads (proto/bthreads bid)
           hot (proto/hot bid)
           priority (proto/priority bid)]
       (cond-> {:request (or (proto/request bid) #{})
                :wait-on (or (proto/wait-on bid) #{})
                :block (or (proto/block bid) #{})}
         (non-empty-where? wait-where) (assoc :wait-where wait-where)
         (non-empty-where? block-where) (assoc :block-where block-where)
         (some? bthreads) (assoc :bthreads bthreads)
         (some? hot) (assoc :hot hot)
         (some? priority) (assoc :priority priority)))))
  ([bid overrides]
   (when (some? bid)
     (let [m (->map bid)]
       (if (seq overrides)
         (reduce (fn [acc [k v]]
                   (set-canonical-key acc k v))
                 m
                 overrides)
         m)))))

(defn update
  "Convert `bid` to a canonical plain map via `->map` and update key `k` by
  applying `f` to its current value and any additional `args`.

  Returns `nil` when `bid` is `nil`. Preserves canonical defaults for
  `:request`, `:wait-on`, and `:block`, omits `:wait-where` and
  `:block-where` when `nil` or empty, and omits `:bthreads`, `:hot`, and
  `:priority` when the updated value is `nil`."
  [bid k f & args]
  (when (some? bid)
    (let [m (->map bid)
          next-v (if (seq args)
                   (apply f (get m k) args)
                   (f (get m k)))]
      (set-canonical-key m k next-v))))
