(ns tech.thomascothran.pavlov.bprogram.deprecated.priority-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing]])
            #?(:clj [tech.thomascothran.pavlov.bprogram.deprecated.notification :as dn])
            [tech.thomascothran.pavlov.bprogram.deprecated.priority :as dp]
            [tech.thomascothran.pavlov.bprogram.deprecated.state :as ds]
            #?(:clj [tech.thomascothran.pavlov.bprogram.ephemeral :as bpe])
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.defaults]))

#?(:clj
   (deftest deprecated-namespaces-and-vars-carry-metadata
     (doseq [ns-sym ['tech.thomascothran.pavlov.bprogram.ephemeral
                     'tech.thomascothran.pavlov.bprogram.deprecated.notification
                     'tech.thomascothran.pavlov.bprogram.deprecated.priority
                     'tech.thomascothran.pavlov.bprogram.deprecated.state]]
       (is (true? (:deprecated (meta (the-ns ns-sym))))
           (str "Expected ^:deprecated on namespace " ns-sym)))
     (doseq [v [#'bpe/make-program!
                #'bpe/execute!
                #'bpe/kill!
                #'bpe/external-events-submitted
                #'dp/initial-bthread-priorities
                #'dp/remove-bthread-names
                #'dp/splice-bthread-priorities
                #'dp/spawn-bthread-priorities
                #'dp/prioritized-bids
                #'dp/prioritized-events
                #'dp/prioritized-event
                #'dn/notify-step!
                #'dn/notify-bthreads!
                #'ds/init
                #'ds/step
                #'ds/next-event]]
       (is (true? (:deprecated (meta v)))
           (str "Expected ^:deprecated on var " v)))))

(deftest ordered-and-unordered-collection-priority-lifecycle
  (testing "initial priorities preserve vector order vs unordered set"
    (is (= [:a :b] (dp/initial-bthread-priorities [[:a {}] [:b {}]])))
    (is (= #{:a :b} (dp/initial-bthread-priorities {:a {} :b {}}))))

  (testing "spawn-bthread-priorities splices children after parent in ordered mode"
    (is (= [:child :b]
           (dp/spawn-bthread-priorities
            [:parent :b]
            {:spawned-bthread-names #{:child}
             :parent->child-bthreads {:parent #{:child}}
             :retired-bthread-names #{:parent}})))
    (is (= [:parent :child :b]
           (dp/spawn-bthread-priorities
            [:parent :b]
            {:spawned-bthread-names #{:child}
             :parent->child-bthreads {:parent #{:child}}
             :retired-bthread-names #{}}))))

  (testing "spawn-bthread-priorities preserves equal-priority set in unordered mode"
    (is (= #{:child :b}
           (dp/spawn-bthread-priorities
            #{:parent :b}
            {:spawned-bthread-names #{:child}
             :parent->child-bthreads {:parent #{:child}}
             :retired-bthread-names #{:parent}})))))

(deftest deprecated-state-preserves-ordered-and-unordered-selection
  (let [ordered (ds/init [[:first (b/bids [{:request #{:a}}
                                           {:request #{:c}}])]
                          [:second (b/bids [{:request #{:b}}])]])
        after-a (ds/step ordered :a)]
    (is (= :a (:next-event ordered)))
    (is (= :c (:next-event after-a))))

  (let [unordered (ds/init {:first {:request #{:a}}
                            :second {:request #{:b}}})]
    (is (= #{:a :b}
           (set (dp/prioritized-events (:bthreads-by-priority unordered)
                                       (:bthread->bid unordered))))))

  (testing "deprecated state splices spawned children in ordered mode"
    (let [parent (b/bids [(fn [_]
                            {:bthreads {:child (b/bids [{:request #{:child-event}}])}})])
          s (ds/init [[:parent parent]
                      [:other (b/bids [{:request #{:other-event}}])]])]
      (is (= [:child :other] (:bthreads-by-priority s)))
      (is (= :child-event (:next-event s))))))
