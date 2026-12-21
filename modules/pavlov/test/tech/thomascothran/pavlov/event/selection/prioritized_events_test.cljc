(ns tech.thomascothran.pavlov.event.selection.prioritized-events-test
  (:require #?(:clj [clojure.test :refer [deftest is]]
               :cljs [cljs.test :refer [deftest is]])
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.event.selection :as sel]))

(deftest higher-tier-ordered-requests
  (let [bthreads-by-priority (priority/tiers 10 #{:A} 0 #{:B})
        bid-a {:request [:d :e :f] :priority 10}
        bid-b {:request [:x]}
        bthread->bid {:A bid-a
                      :B bid-b}
        events (sel/prioritized-events bthreads-by-priority
                                       bthread->bid)]
    (is (= [:d] events))))

(deftest equal-tier-ordered-requests
  (let [bthreads-by-priority (priority/tiers 0 #{:A :B})
        bid-a {:request [:d :e :f]}
        bid-b {:request [:x]}
        bthread->bid {:A bid-a
                      :B bid-b}
        events (sel/prioritized-events bthreads-by-priority
                                       bthread->bid)]
    (is (= #{:d :x} (set events)))))

(deftest equal-tier-unordered-and-ordered-requests
  (let [bthreads-by-priority (priority/tiers 0 #{:A :B})
        bid-a {:request #{:d :e :f}}
        bid-b {:request [:x :y]}
        bthread->bid {:A bid-a
                      :B bid-b}
        events (sel/prioritized-events bthreads-by-priority
                                       bthread->bid)]
    (is (= #{:d :e :f :x} (into #{} events)))))

(deftest equal-tier-ordered-requests-with-blocks
  (let [bthreads-by-priority (priority/tiers 0 #{:A :B :C})
        bid-a {:request [:d :e :f]}
        bid-b {:request [:x]}
        bid-c {:request [:g]
               :block [:x]}
        bthread->bid {:A bid-a
                      :B bid-b
                      :C bid-c}
        events (sel/prioritized-events bthreads-by-priority
                                       bthread->bid)]
    (is (= #{:d :g} (set events)))))

(deftest ordered-requests-skip-blocked-higher-priority-events
  (let [bthreads-by-priority (priority/tiers 1 #{:requester} 0 #{:blocker})
        bthread->bid {:requester {:request [:blocked :allowed] :priority 1}
                      :blocker {:block [:blocked]}}]
    (is (= [:allowed]
           (sel/prioritized-events bthreads-by-priority bthread->bid)))
    (is (= :allowed
           (sel/prioritized-event bthreads-by-priority bthread->bid)))
    (is (= :allowed
           (sel/prioritized-event bthreads-by-priority
                                  bthread->bid
                                  #{:blocked}))
        "The three-argument API reuses a blocked set computed by its caller.")))

(deftest blocked-higher-tier-falls-through-for-events-and-event
  (let [bthreads-by-priority (priority/tiers 10 #{:high}
                                              0 #{:mid-a :mid-b}
                                              -10 #{:low})
        bthread->bid {:high {:request #{:blocked} :priority 10}
                      :mid-a {:request #{:m1}}
                      :mid-b {:request #{:m2}}
                      :low {:request #{:l} :priority -10 :block #{:blocked}}}]
    (is (= #{:m1 :m2}
           (set (sel/prioritized-events bthreads-by-priority bthread->bid))))
    (is (contains? #{:m1 :m2}
                   (sel/prioritized-event bthreads-by-priority bthread->bid)))))

(deftest inf-and-neg-inf-tiers-order-at-extremes
  (let [bthreads-by-priority (priority/tiers ##Inf #{:safety}
                                              1000 #{:urgent}
                                              0 #{:normal}
                                              -1000 #{:external}
                                              ##-Inf #{:deadlock})
        bthread->bid {:safety {:request #{:violation} :priority ##Inf}
                      :urgent {:request #{:fast} :priority 1000}
                      :normal {:request #{:work}}
                      :external {:request #{:ext} :priority -1000}
                      :deadlock {:request #{:deadlock} :priority ##-Inf}}]
    (is (= :violation (sel/prioritized-event bthreads-by-priority bthread->bid)))
    (is (= :fast (sel/prioritized-event bthreads-by-priority bthread->bid #{:violation})))
    (is (= :work (sel/prioritized-event bthreads-by-priority bthread->bid #{:violation :fast})))
    (is (= :ext (sel/prioritized-event bthreads-by-priority bthread->bid #{:violation :fast :work})))
    (is (= :deadlock (sel/prioritized-event bthreads-by-priority bthread->bid #{:violation :fast :work :ext})))
    (is (nil? (sel/prioritized-event bthreads-by-priority bthread->bid #{:violation :fast :work :ext :deadlock})))))

(deftest prioritized-events-deduplicates-equal-events-preserving-first-seen-order
  (let [bthreads-by-priority (priority/tiers 0 #{:a :b})
        bthread->bid {:a {:request [:tick]}
                      :b {:request [:tick]}}]
    (is (= [:tick]
           (sel/prioritized-events bthreads-by-priority bthread->bid))))
  (let [bthreads-by-priority (priority/tiers 0 #{:a :b :c})
        bthread->bid {:a {:request [:tick]}
                      :b {:request [:tick]}
                      :c {:request [:tock]}}
        events (sel/prioritized-events bthreads-by-priority bthread->bid)
        expected-order (->> (sel/prioritized-bids bthreads-by-priority bthread->bid)
                            (mapcat (comp #(take 1 %) :request))
                            distinct
                            vec)]
    (is (= 2 (count events)))
    (is (= #{:tick :tock} (set events)))
    (is (= expected-order events)
        "Deduplication preserves first-seen encounter order across winning bids"))
  (let [bthreads-by-priority (priority/tiers 0 #{:a :b})
        bthread->bid {:a {:request #{{:type :tick :n 1}}}
                      :b {:request #{{:type :tick :n 1}}}}]
    (is (= [{:type :tick :n 1}]
           (sel/prioritized-events bthreads-by-priority bthread->bid)))))

(deftest ordered-tiers-handles-ascending-sorted-map-in-descending-priority-order
  (let [ascending (sorted-map 1 #{:low} 10 #{:high})
        bthread->bid {:low {:request #{:low-ev} :priority 1}
                      :high {:request #{:high-ev} :priority 10}}]
    (is (= :high-ev (sel/prioritized-event ascending bthread->bid)))
    (is (= [:high-ev] (sel/prioritized-events ascending bthread->bid)))
    (is (= [{:request #{:high-ev} :priority 10}]
           (sel/prioritized-bids ascending bthread->bid)))))

(deftest mixed-set-and-ordered-requests-with-blocks-and-empty-tiers
  (let [tiers (priority/tiers ##Inf #{:wait-only}
                              5 #{:set-req :vec-req :blocked-req}
                              0 #{:low})
        bthread->bid {:wait-only {:wait-on #{:anything} :priority ##Inf}
                      :set-req {:request #{{:type :a :n 1} :blocked} :priority 5}
                      :vec-req {:request [:blocked {:type :a :n 1} :later] :priority 5}
                      :blocked-req {:request #{:blocked} :priority 5}
                      :low {:request #{:low-ev} :block #{:blocked}}}]
    (is (= [{:type :a :n 1}]
           (sel/prioritized-events tiers bthread->bid)))
    (is (= {:type :a :n 1}
           (sel/prioritized-event tiers bthread->bid)))
    (is (= [] (sel/prioritized-events (priority/empty-tiers) {})))
    (is (nil? (sel/prioritized-event (priority/empty-tiers) {})))
    (is (= [] (sel/prioritized-bids (priority/empty-tiers) {})))))

(deftest selectable-events-and-select-event-use-state-seam
  (let [state {:bthreads-by-priority (priority/tiers 10 #{:high} 0 #{:low :blocker})
               :bthread->bid {:high {:request #{{:type :a :x 1}} :priority 10}
                              :low {:request #{{:type :a :x 2}} :priority 0}
                              :blocker {:block-where {:a {:x 1}}}}
               :blocks {}}]
    (is (= [{:type :a :x 2}] (sel/selectable-events state)))
    (is (= {:type :a :x 2} (sel/select-event state)))))
