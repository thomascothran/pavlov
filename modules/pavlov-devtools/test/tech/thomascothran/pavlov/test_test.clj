(ns tech.thomascothran.pavlov.test-test
  (:require [clojure.test :refer [deftest is]]
            [tech.thomascothran.pavlov.test :as ptest]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]
            [tech.thomascothran.pavlov.bthread :as b]))

(deftest test-scenario-success
  (let [bthreads
        {:event-a (b/bids [{:request #{:event-a}}])
         :event-b (b/bids [{:wait-on #{:event-a}}
                           {:request #{:event-b}}])
         :event-c (b/bids [{:wait-on #{:event-b}}
                           {:request #{:event-c}}])}

        result (ptest/scenario bthreads [:event-a :event-b :event-c])]
    (is (get result :success))
    (is (= [:event-a :event-b :event-c]
           (->> (get result :execution-path)
                (take 3))))))

(deftest allow-skips
  (let [bthreads
        {:event-a (b/bids [{:request #{:event-a}}])
         :event-b (b/bids [{:wait-on #{:event-a}}
                           {:request #{:event-b}}])
         :event-c (b/bids [{:wait-on #{:event-b}}
                           {:request #{:event-c}}])}

        result (ptest/scenario bthreads [:event-a :event-c])]
    (is (get result :success))
    (is (= [:event-a :event-b :event-c]
           (->> (get result :execution-path)
                (take 3))))))

(deftest scenario-respects-bid-priorities
  (let [bthreads {:high (b/bids [{:request #{:first} :priority 10}])
                  :default (b/bids [{:request #{:second}}])
                  :low (b/bids [{:request #{:third} :priority -5}])}
        result (ptest/scenario bthreads [:first :second :third])]
    (is (true? (:success result)))
    (is (= [:first :second :third]
           (take 3 (:execution-path result))))))

(deftest scenario-coerces-legacy-vector-pairs
  (let [bthreads [[:event-a (b/bids [{:request #{:event-a}}])]
                  [:event-b (b/bids [{:wait-on #{:event-a}}
                                     {:request #{:event-b}}])]]
        result (ptest/scenario bthreads [:event-a :event-b])]
    (is (true? (:success result)))
    (is (= [:event-a :event-b]
           (take 2 (:execution-path result))))))

(deftest test-scenario-fail
  (let [bthreads
        {:event-a (b/bids [{:request #{:event-a}}])
         :event-b (b/bids [{:wait-on #{:event-a}}
                           {:request #{:event-b}}])

         :event-d (b/bids [{:wait-on #{:event-b}}
                           {:request #{:event-d}}])
         :event-e (b/bids [{:wait-on #{:event-b}}
                           {:request #{:event-e}}])}

        result (ptest/scenario bthreads [:event-a :event-b :event-c])]
    (is (= false (get result :success)))
    (is (= :event-b (get result :stuck-at)))
    (is (= {:request #{:event-e}}
           (get-in result [:bthread->bid :event-e]))
        "Should have bthread->bid mapping")
    (is (nil?
         (get-in result [:bthread->bid
                         :event-a])))))

(deftest test-branch-with-same-event-types
  (let [bthreads
        {:event-a (b/bids [{:request #{:event-a}}])
         :branch (b/bids
                  [{:wait-on #{:event-a}}
                   {:request #{{:type :event-b
                                :flag false}}}])
         :event-b-handler
         (b/on :event-b
               (fn [{:keys [flag]}]
                 (when flag
                   {:request #{:terminate}})))}

        event-selector
        (fn [event]
          (and (= :event-b
                  (e/type event))
               (get event :flag)))
        result (ptest/scenario bthreads [:event-a
                                         event-selector
                                         :terminate])]
    (is (not (get result :success)))
    (is (= :event-a (get result :stuck-at)))))

(deftest scenario-rejects-malformed-bthreads
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"test/scenario must be a map"
       (ptest/scenario [:not-a-pair] [:event-a]))))

(deftest scenario-supports-match-where-predicates
  (let [withdraw-99 {:type :account/withdraw :account-id "acct-99" :amount 250}
        withdraw-42 {:type :account/withdraw :account-id "acct-42" :amount 100}]
    (let [bthreads {:start (b/bids [{:request #{:session/open}}
                                    {:request #{withdraw-99}}
                                    {:request #{{:type :done :terminal true}}}])}
          result (ptest/scenario bthreads
                                 [:session/open
                                  (match/where :account/withdraw {:account-id "acct-99"})
                                  :done])]
      (is (true? (:success result))))

    (let [bthreads {:start (b/bids [{:request #{:session/open}}
                                    {:request #{withdraw-42}}
                                    {:request #{{:type :done :terminal true}}}])}
          result (ptest/scenario bthreads
                                 [:session/open
                                  (match/where :account/withdraw {:account-id "acct-99"})
                                  :done])]
      (is (false? (:success result)))
      (is (= :session/open (:stuck-at result))))

    (let [bthreads {:start (b/bids [{:request #{{:type :move :x 0 :y 1}}}
                                    {:request #{{:type :done :terminal true}}}])}
          result (ptest/scenario bthreads
                                 [[:move {:x 0 :y 1}] :done])]
      (is (false? (:success result))))

    (let [custom-matcher
          (reify match-proto/EventMatcher
            (matches? [_ matcher event]
              (if (and (vector? matcher) (= :custom/vip? (first matcher)))
                (= (second matcher) (:tier event))
                (match-proto/matches? match/default-matcher matcher event)))
            (matcher-problem [_ matcher]
              (if (and (vector? matcher)
                       (= 2 (count matcher))
                       (= :custom/vip? (first matcher)))
                nil
                (match-proto/matcher-problem match/default-matcher matcher))))
          bthreads {:orders (b/bids [{:request #{{:type :order/submit :tier :gold}}}
                                     {:request #{{:type :done :terminal true}}}])}
          result (ptest/scenario bthreads
                                 [(match/where :order/submit [:custom/vip? :gold]
                                               {:event-matcher custom-matcher})
                                  :done]
                                 {:event-matcher custom-matcher})]
      (is (true? (:success result))))))
