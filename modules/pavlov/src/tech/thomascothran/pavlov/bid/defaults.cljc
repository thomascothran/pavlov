(ns tech.thomascothran.pavlov.bid.defaults
  (:require [tech.thomascothran.pavlov.bid.proto :as proto]))

(defn- waited-events
  [bid]
  (let [waits (or (get bid :wait-on) #{})
        req (get bid :request)]
    (if (and (seq waits) (seq req))
      (reduce disj waits req)
      waits)))

#?(:clj (extend-protocol proto/Bid
          clojure.lang.APersistentMap
          (request [this] (or (get this :request) #{}))
          (wait-on [this] (waited-events this))
          (block [this] (or (get this :block) #{}))
          (bthreads [this] (get this :bthreads))
          (hot [this] (get this :hot))
          (priority [this] (get this :priority)))

   :squint (extend-protocol proto/Bid
             object
             (request [this] (or (get this :request) #{}))
             (wait-on [this] (waited-events this))
             (block [this] (or (get this :block) #{}))
             (bthreads [this] (get this :bthreads))
             (hot [this] (get this :hot))
             (priority [this] (get this :priority)))

   :cljs (extend-protocol proto/Bid

           cljs.core.PersistentArrayMap
           (request [this] (or (get this :request) #{}))
           (wait-on [this] (waited-events this))
           (block [this] (or (get this :block) #{}))
           (bthreads [this] (get this :bthreads))
           (hot [this] (get this :hot))
           (priority [this] (get this :priority))

           cljs.core.PersistentHashMap
           (request [this] (or (get this :request) #{}))
           (wait-on [this] (waited-events this))
           (block [this] (or (get this :block) #{}))
           (bthreads [this] (get this :bthreads))
           (hot [this] (get this :hot))
           (priority [this] (get this :priority))))

(extend-protocol proto/Bid
  nil
  (request [_])
  (wait-on [_])
  (block [_])
  (bthreads [_])
  (hot [_])
  (priority [_]))
