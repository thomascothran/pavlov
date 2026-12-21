(ns tech.thomascothran.pavlov.subscribers.tap
  "Experimental, will likely change."
  (:require [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.bprogram :as bprogram]
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            [tech.thomascothran.pavlov.bid.proto :as bid]))

(defn- event->bthreads
  "Index bids the way the bprogram matches them: requests by the requested
  event itself, unconditional waits/blocks by event type, and conditional
  `:wait-where`/`:block-where` entries by event type."
  [bthread->bid]
  (reduce (fn [acc [bthread-name bid]]
            (let [wait-on     (bid/wait-on bid)
                  block       (bid/block bid)
                  request     (bid/request bid)
                  wait-where  (bid/wait-where bid)
                  block-where (bid/block-where bid)

                  reducer-fn
                  (fn [bid-type acc' event]
                    (update-in acc' [bid-type (if (= bid-type :request)
                                                event
                                                (event/type event))]
                               #(into #{bthread-name} %)))

                  update-bid-bthreads
                  (fn [acc' bid-type]
                    (reduce (partial reducer-fn bid-type) acc'
                            (case bid-type
                              :wait-on wait-on
                              :block   block
                              :request request)))

                  update-where-bthreads
                  (fn [acc' bid-type where-map]
                    (if (and (map? where-map) (seq where-map))
                      (reduce-kv (fn [acc'' event-type _matcher]
                                   (update-in acc'' [bid-type event-type]
                                              #(into #{bthread-name} %)))
                                 acc'
                                 where-map)
                      acc'))]
              (-> acc
                  (update-bid-bthreads :wait-on)
                  (update-bid-bthreads :block)
                  (update-bid-bthreads :request)
                  (update-where-bthreads :wait-where wait-where)
                  (update-where-bthreads :block-where block-where))))

          {}
          bthread->bid))

(defn subscriber
  ([event bprogram]
   (subscriber :tap event bprogram))
  ([prefix event bprogram]
   (try
     (let [bthread->bid      (bprogram/bthread->bids bprogram)
           event->bthreads'  (event->bthreads bthread->bid)
           block-where-index (where-index/index-from-bids bthread->bid :block-where)

           waiting-on     (into #{} (keys (get event->bthreads' :wait-on)))
           waiting-where  (into #{} (keys (get event->bthreads' :wait-where)))
           requested      (into #{} (keys (get event->bthreads' :request)))
           blocked        (into #{} (keys (get event->bthreads' :block)))
           blocking-where (into #{} (keys (get event->bthreads' :block-where)))
           blocked-event? (fn [e]
                            (let [et (event/type e)]
                              (or (contains? blocked et)
                                  (where-index/any-match? block-where-index et e nil))))
           unblocked      (into #{} (remove blocked-event?) requested)]

       (tap> {:subscriber-name prefix
              :event event
              :blocked blocked
              :blocking-where blocking-where
              :requested requested
              :unblocked unblocked
              :waiting-on waiting-on
              :waiting-where waiting-where
              :event->bthreads event->bthreads'
              :bthread->bid bthread->bid}))
     (catch #?(:clj Throwable :cljs :default) e
       (tap> {:subscriber-name prefix
              :event event
              :error-msg (str "Error in tap subscriber: " (.getMessage e))
              :error e})))))

#_:clj-kondo/ignore
(comment
  (do
    (clojure.repl.deps/add-lib 'djblue/portal {:mvn/version "0.59.1"})
    (require '[portal.api :as portal])
    (def p (portal/open))
    (add-tap #'portal/submit)))
