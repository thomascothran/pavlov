(ns tech.thomascothran.pavlov.bprogram.notification-test
  (:require #?(:clj [clojure.test :refer [deftest is]]
               :cljs [cljs.test :refer [deftest is]])
            [tech.thomascothran.pavlov.event.defaults]
            [tech.thomascothran.pavlov.bid.defaults]
            [tech.thomascothran.pavlov.bthread.defaults]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]))

(deftest indexing-a-bid-preserves-existing-event-members
  (is (= {:requests {:go #{:existing :new}}}
         (notification/index-bid-events
          {:requests {:go #{:existing}}}
          :new
          {:request [:go]}
          :requests))))

(deftest bthread-requesting-and-waiting-on-an-event-is-notified-once
  (let [worker (b/step
                (fn [notification-count event]
                  (if (nil? event)
                    [0 {:request #{{:type :go}}
                        :wait-on #{:go}}]
                    [(inc notification-count)
                     {:wait-on #{:done}}])))
        bprogram-state (state/init {:worker worker})]
    (notification/notify-bthreads! bprogram-state {:type :go})

    (is (= 1 (b/state worker))
        "A bthread should be notified once when it both requests and waits on the selected event.")))

(deftest notify-bthreads-omits-legacy-parent-child-links
  (let [result (notification/notify-bthreads!
                {:name->bthread
                 {:parent (b/bids [(fn [_]
                                     {:bthreads {:child {:request #{:done}}}})])}})]
    (is (contains? (:bthreads result) :child))
    (is (not (contains? result :parent->child-bthreads)))))

(deftest bthreads-to-notify-returns-set-and-handles-nil
  (let [st (state/init {:requester {:request #{:go}}
                        :waiter {:wait-on #{:go}}
                        :both {:request #{:go} :wait-on #{:go}}
                        :other {:wait-on #{:other}}})]
    (is (nil? (notification/bthreads-to-notify st nil)))
    (let [notified (notification/bthreads-to-notify st :go)]
      (is (set? notified))
      (is (= #{:requester :waiter :both} notified)))
    (let [wait-only (notification/bthreads-to-notify st :other)]
      (is (set? wait-only))
      (is (= #{:other} wait-only)))))

(deftest notify-step-three-arity-omits-unchanged-bids-from-delta
  (let [make-state (fn []
                     (state/init {:unchanged (b/step (fn [_ _] [nil {:request #{:go}}]))
                                  :changed (b/bids [{:wait-on #{:go}}
                                                    {:request #{:next}}])
                                  :retiring (b/bids [{:wait-on #{:go}}])}))
        s2 (make-state)
        r2 (notification/notify-step! s2 :go)
        s3 (make-state)
        r3 (notification/notify-step! s3 :go (notification/bthreads-to-notify s3 :go))]
    (is (= r2 r3))
    (is (= #{:unchanged} (:unchanged-bthreads r3)))
    (is (= #{:retiring} (:retired-bthreads r3)))
    (is (= {:changed {:request #{:next}}} (:bthread->bid r3))
        "Unchanged bids are omitted from :bthread->bid so state/step does not churn them")))
