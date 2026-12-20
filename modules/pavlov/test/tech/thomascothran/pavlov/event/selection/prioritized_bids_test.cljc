(ns tech.thomascothran.pavlov.event.selection.prioritized-bids-test
  (:require #?(:clj [clojure.test :refer [deftest is]]
               :cljs [cljs.test :refer [deftest is]])
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.event.selection :as sel]))

(deftest higher-tier-wins-over-lower-tier
  (let [bthreads-by-priority (priority/tiers 10 #{:A} 0 #{:B})
        bid-a {:request [:d :e :f] :priority 10}
        bid-b {:request [:x]}
        bthread->bid {:A bid-a
                      :B bid-b}
        bids (sel/prioritized-bids bthreads-by-priority
                                   bthread->bid)]
    (is (= [bid-a] bids)
        "Higher priority tier wins over lower priority tier")))

(deftest equal-tier-returns-all-unblocked-bids
  (let [bthreads-by-priority (priority/tiers 0 #{:A :B})
        bid-a {:request [:d :e :f]}
        bid-b {:request [:x]}
        bthread->bid {:A bid-a
                      :B bid-b}
        bids (sel/prioritized-bids bthreads-by-priority
                                   bthread->bid)]
    (is (= #{bid-a bid-b} (set bids))
        "All unblocked bids in the winning tier are returned")))

(deftest equal-tier-respects-blocks
  (let [bthreads-by-priority (priority/tiers 0 #{:A :B :C})
        bid-a {:request [:d :e :f]}
        bid-b {:request [:x]}
        bid-c {:request [:g]
               :block [:x]}
        bthread->bid {:A bid-a
                      :B bid-b
                      :C bid-c}
        bids (sel/prioritized-bids bthreads-by-priority
                                   bthread->bid)]
    (is (= #{bid-a bid-c} (set bids)))))

(deftest blocked-higher-tier-falls-through-to-lower-tier
  (let [bthreads-by-priority (priority/tiers 10 #{:high}
                                              0 #{:low}
                                              -5 #{:fallback})
        bid-high {:request #{:x} :priority 10}
        bid-low {:request #{:y}}
        bid-fallback {:request #{:z} :priority -5 :block #{:x}}
        bthread->bid {:high bid-high
                      :low bid-low
                      :fallback bid-fallback}]
    (is (= [bid-low]
           (sel/prioritized-bids bthreads-by-priority bthread->bid))
        "When the highest tier is completely blocked, selection falls through to the next tier")))

(deftest wait-only-higher-tier-falls-through-to-lower-tier
  (let [bthreads-by-priority (priority/tiers 10 #{:watcher}
                                              0 #{:worker})
        bid-watcher {:wait-on #{:tick} :priority 10}
        bid-worker {:request #{:tick}}
        bthread->bid {:watcher bid-watcher
                      :worker bid-worker}]
    (is (= [bid-worker]
           (sel/prioritized-bids bthreads-by-priority bthread->bid)))))
