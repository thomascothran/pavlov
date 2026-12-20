(ns ^:deprecated tech.thomascothran.pavlov.bprogram.deprecated.notification
  "Deprecated notification helpers frozen for `bprogram.deprecated.state`.

  Records `:parent->child-bthreads` spawn ordering links needed by legacy
  ordered-vector priority splicing, keeping active `bprogram.notification`
  free of parent-child priority bookkeeping."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bthread :as b]))

(defn- spawn-only-bid?
  [bid]
  (and (seq (bid/bthreads bid))
       (empty? (bid/request bid))
       (empty? (bid/wait-on bid))
       (empty? (bid/block bid))))

(defn- retired-bid?
  [bid]
  (or (nil? bid)
      (spawn-only-bid? bid)))

(defn- notify-and-collect!
  [state event bthread-names skip-unchanged?]
  (let [current-bids (get state :bthread->bid)]
    (reduce (fn [acc bthread-name]
              (let [bthread (get-in state [:name->bthread bthread-name])
                    _ (when-not bthread (println "No bthread found for" bthread-name))
                    current-bid (get current-bids bthread-name)
                    bid (b/notify! bthread event)
                    bthreads (bid/bthreads bid)
                    retired? (retired-bid? bid)
                    unchanged? (and skip-unchanged?
                                    (not retired?)
                                    (empty? bthreads)
                                    (= bid current-bid))]
                (cond-> acc
                  (seq bthreads)
                  (-> (update :bthreads merge bthreads)
                      (assoc-in [:parent->child-bthreads bthread-name]
                                (into #{} (keys bthreads))))

                  retired?
                  (update :retired-bthreads (fnil conj #{}) bthread-name)

                  unchanged?
                  (-> (assoc-in [:bthread->bid bthread-name] bid)
                      (update :unchanged-bthreads (fnil conj #{}) bthread-name))

                  (not (or retired? unchanged?))
                  (-> (assoc-in [:bthread->bid bthread-name] bid)
                      (notification/index-bid-events bthread-name bid :requests)
                      (notification/index-bid-events bthread-name bid :waits)
                      (notification/index-bid-events bthread-name bid :blocks)))))
            {:bthread->bid {}}
            bthread-names)))

(defn ^:deprecated notify-step!
  "Deprecated. Like `bprogram.notification/notify-step!`, plus
  `:parent->child-bthreads` tracking for legacy ordered-vector splicing."
  [state event]
  (notify-and-collect! state event (notification/bthreads-to-notify state event) true))

(defn ^:deprecated notify-bthreads!
  "Deprecated. Like `bprogram.notification/notify-bthreads!`, plus
  `:parent->child-bthreads` tracking for legacy ordered-vector splicing."
  ([state]
   (notify-bthreads! state nil (keys (:name->bthread state))))
  ([state event]
   (notify-bthreads! state event (notification/bthreads-to-notify state event)))
  ([state event bthread-names]
   (notify-and-collect! state event bthread-names false)))
