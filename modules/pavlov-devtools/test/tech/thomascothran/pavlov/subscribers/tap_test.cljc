(ns tech.thomascothran.pavlov.subscribers.tap-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [async deftest is testing]])
            [tech.thomascothran.pavlov.bprogram.proto :as bp-proto]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.subscribers.tap :as tap]))

(defn- assert-tap-payload
  [payload withdraw-blocked withdraw-allowed blocked-by-type]
  (is (= #{withdraw-allowed} (:unblocked payload)))
  (is (= #{withdraw-blocked withdraw-allowed blocked-by-type} (:requested payload)))
  (is (= #{:audit/flush} (:blocked payload)))
  (is (= #{:account/withdraw} (:blocking-where payload)))
  (is (= #{:maintenance/done} (:waiting-on payload)))
  (is (= #{:fraud/cleared} (:waiting-where payload)))
  (is (= {:wait-on     {:maintenance/done #{:maintenance}}
          :block       {:audit/flush #{:maintenance}}
          :request     {withdraw-blocked #{:ledger}
                        withdraw-allowed #{:ledger}
                        blocked-by-type  #{:ledger}}
          :wait-where  {:fraud/cleared #{:fraud-hold}}
          :block-where {:account/withdraw #{:fraud-hold}}}
         (:event->bthreads payload))))

(deftest tap-subscriber-respects-block-where-and-indexes-where-clauses
  (testing "requested event matching :block-where is excluded from :unblocked while sibling same-type request remains"
    (let [withdraw-blocked {:type :account/withdraw :account-id "acct-42" :amount 100}
          withdraw-allowed {:type :account/withdraw :account-id "acct-99" :amount 100}
          blocked-by-type  {:type :audit/flush}
          bids {:ledger     {:request #{withdraw-blocked withdraw-allowed blocked-by-type}}
                :fraud-hold {:block-where {:account/withdraw {:account-id "acct-42"}}
                             :wait-where  {:fraud/cleared {:account-id "acct-42"}}}
                :maintenance {:block #{:audit/flush}
                              :wait-on #{:maintenance/done}}}
          stub-bp (reify bp-proto/BProgramIntrospectable
                    (bthread->bids [_] bids))
          prefix ::tap-block-where-test]
      #?(:clj
         (let [p (promise)
               listener (fn [v]
                          (when (and (map? v)
                                     (= prefix (:subscriber-name v)))
                            (deliver p v)))]
           (add-tap listener)
           (try
             (tap/subscriber prefix {:type :tick} stub-bp)
             (let [payload (deref p 2000 ::timeout)]
               (is (not= ::timeout payload))
               (when (not= ::timeout payload)
                 (assert-tap-payload payload withdraw-blocked withdraw-allowed blocked-by-type)))
             (finally
               (remove-tap listener))))
         :cljs
         (async done
           (let [listener (atom nil)]
             (reset! listener
                     (fn [v]
                       (when (and (map? v)
                                  (= prefix (:subscriber-name v)))
                         (remove-tap @listener)
                         (assert-tap-payload v withdraw-blocked withdraw-allowed blocked-by-type)
                         (done))))
             (add-tap @listener)
             (tap/subscriber prefix {:type :tick} stub-bp)))))))
