(ns tech.thomascothran.pavlov.bid.defaults
  (:require [tech.thomascothran.pavlov.bid.proto :as proto]))

(defn- waited-events
  [bid]
  (let [waits (or (get bid :wait-on) #{})
        req (get bid :request)]
    (if (and (seq waits) (seq req))
      (reduce disj waits req)
      waits)))

(defn- map-request [bid] (or (get bid :request) #{}))
(defn- map-block [bid] (or (get bid :block) #{}))
(defn- map-bthreads [bid] (get bid :bthreads))
(defn- map-hot [bid] (get bid :hot))
(defn- map-priority [bid] (get bid :priority))

#?(:squint
   (defn- plain-js-object?
     [x]
     (and (some? x)
          (let [proto (js/Object.getPrototypeOf x)]
            (or (nil? proto)
                (identical? proto js/Object.prototype)))))
   :default
   (do
     (defn- map-wait-where [bid] (get bid :wait-where))
     (defn- map-block-where [bid] (get bid :block-where))))

#?(:clj
   (do
     (extend-protocol proto/Bid
       clojure.lang.APersistentMap
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this)))

     (extend-protocol proto/ConditionalBid
       clojure.lang.APersistentMap
       (wait-where [this] (map-wait-where this))
       (block-where [this] (map-block-where this))

       Object
       (wait-where [_] nil)
       (block-where [_] nil)))

   :squint
   (do
     (extend-protocol proto/Bid
       object
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this)))

     (extend-protocol proto/ConditionalBid
       object
       (wait-where [this]
         (when (and (plain-js-object? this)
                    (js/Object.hasOwn this "wait-where"))
           (get this :wait-where)))
       (block-where [this]
         (when (and (plain-js-object? this)
                    (js/Object.hasOwn this "block-where"))
           (get this :block-where)))))

   :cljs
   (do
     (extend-protocol proto/Bid
       cljs.core/PersistentArrayMap
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this))

       cljs.core/PersistentHashMap
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this))

       cljs.core/PersistentTreeMap
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this))

       cljs.core/ObjMap
       (request [this] (map-request this))
       (wait-on [this] (waited-events this))
       (block [this] (map-block this))
       (bthreads [this] (map-bthreads this))
       (hot [this] (map-hot this))
       (priority [this] (map-priority this)))

     (extend-protocol proto/ConditionalBid
       cljs.core/PersistentArrayMap
       (wait-where [this] (map-wait-where this))
       (block-where [this] (map-block-where this))

       cljs.core/PersistentHashMap
       (wait-where [this] (map-wait-where this))
       (block-where [this] (map-block-where this))

       cljs.core/PersistentTreeMap
       (wait-where [this] (map-wait-where this))
       (block-where [this] (map-block-where this))

       cljs.core/ObjMap
       (wait-where [this] (map-wait-where this))
       (block-where [this] (map-block-where this))

       default
       (wait-where [_] nil)
       (block-where [_] nil))))

(extend-protocol proto/Bid
  nil
  (request [_] nil)
  (wait-on [_] nil)
  (block [_] nil)
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] nil))

(extend-protocol proto/ConditionalBid
  nil
  (wait-where [_] nil)
  (block-where [_] nil))
