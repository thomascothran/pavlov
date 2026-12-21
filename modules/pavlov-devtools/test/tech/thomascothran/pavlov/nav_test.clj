(ns tech.thomascothran.pavlov.nav-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.nav :as pnav]))

(defn make-test-bthreads
  []
  {:letters (b/bids [{:request [:a]}
                     {:request [:b]}
                     {:request [:c]}])
   :numbers (b/bids [{:request #{1 2}}
                     {:request #{3}}])})

(defn make-test-linear-bthreads
  []
  {:linear (b/bids [{:request [:a]}
                    {:request [:b]}
                    {:request [:c]}])})

(deftest test-nav-to
  (testing "with event types"
    (let [root (pnav/root (make-test-bthreads))
          at-first-branch (pnav/to root 1)]
      (is (= 1 (e/type (:pavlov/event at-first-branch))))
      (is (:pavlov/branches at-first-branch))))

  (testing "with functions"
    (let [root (pnav/root (make-test-bthreads))
          at-first-branch (pnav/to root (comp (partial = 1)
                                              e/type))]
      (is (= 1 (e/type (:pavlov/event at-first-branch))))
      (is (:pavlov/branches at-first-branch)))))

(deftest test-follow
  (let [root (pnav/root (make-test-bthreads))
        followed (pnav/follow root [1])]
    (is (= 1 (e/type (:pavlov/event followed)))))

  (let [root (pnav/root (make-test-bthreads))
        followed (pnav/follow root [1 3])]
    (is (= 3 (e/type (:pavlov/event followed)))))

  (let [root (pnav/root (make-test-linear-bthreads))
        followed (pnav/follow root [:a :c])]
    (is (= :c (e/type (:pavlov/event followed)))))

  (let [root (pnav/root (make-test-linear-bthreads))
        followed (pnav/follow root [:a :b])]
    (is (= :b (e/type (:pavlov/event followed)))))

  (let [root (pnav/root (make-test-linear-bthreads))
        followed (pnav/follow root [:a :d])]
    (is (nil? (:pavlov/event followed))))

  (testing "auto-advances past a deterministic event co-requested by equal-priority bthreads"
    (let [root (pnav/root {:a (b/bids [{:request #{:tick}} {:request #{:done}}])
                           :b (b/bids [{:request #{:tick}}])})
          followed (pnav/follow root [:done])]
      (is (= :done (e/type (:pavlov/event followed)))))))

(deftest test-nav-with-where-clauses
  (let [withdraw-42 {:type :account/withdraw :account-id "acct-42" :amount 100}
        withdraw-99 {:type :account/withdraw :account-id "acct-99" :amount 250}
        make-branching-bthreads
        (fn []
          {:ledger (b/bids [{:request #{withdraw-42 withdraw-99}}
                            {:request #{{:type :receipt/issued :account-id "acct-99"}}}
                            {:request #{:done}}])})]
    (testing "nav/to selects a specific branch among same-type events with match/where"
      (let [root (pnav/root (make-branching-bthreads))
            chosen (pnav/to root (match/where :account/withdraw {:account-id "acct-99"}))]
        (is (= withdraw-99 (:pavlov/event chosen)))))

    (testing "nav/follow consumes match/where predicates on both branched and single-branch steps"
      (let [at-receipt (pnav/follow (pnav/root (make-branching-bthreads))
                                    [(match/where :account/withdraw {:account-id "acct-99"})
                                     (match/where :receipt/issued {:account-id "acct-99"})])
            at-done (pnav/follow (pnav/root (make-branching-bthreads))
                                 [(match/where :account/withdraw {:account-id "acct-99"})
                                  (match/where :receipt/issued {:account-id "acct-99"})
                                  :done])
            missing (pnav/follow (pnav/root (make-branching-bthreads))
                                 [(match/where :account/withdraw {:account-id "acct-99"})
                                  (match/where :receipt/issued {:account-id "acct-42"})])]
        (is (= {:type :receipt/issued :account-id "acct-99"}
               (:pavlov/event at-receipt)))
        (is (= :done (e/type (:pavlov/event at-done))))
        (is (nil? missing))))

    (testing "nav/follow consumes fn? predicate selectors on single-branch steps"
      (let [root (pnav/root {:linear (b/bids [{:request #{{:type :step :n 1}}}
                                              {:request #{{:type :step :n 2}}}])})
            at-step-1 (pnav/follow root [#(= 1 (:n %))])]
        (is (= {:type :step :n 1} (:pavlov/event at-step-1)))))

    (testing "2-element vector event types match only by event/type without matcher collision"
      (let [root (pnav/root {:vec-type (b/bids [{:request #{{:type [:step 1] :v :ok}}}])})
            chosen (pnav/to root [:step 1])
            no-collision (pnav/to (pnav/root {:map-ev (b/bids [{:request #{{:type :move :x 0 :y 1}}}])})
                                  [:move {:x 0 :y 1}])]
        (is (= {:type [:step 1] :v :ok} (:pavlov/event chosen)))
        (is (nil? no-collision))))))
