(ns tech.thomascothran.pavlov.bprogram.priority-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing]])
            [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.bprogram :as bp]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread.proto :as bthread-proto]
            [tech.thomascothran.pavlov.event.selection :as selection]))

(defn- tier-entries
  [bp-state]
  (mapv (fn [[p names]] [p names]) (:bthreads-by-priority bp-state)))

(defn- run-events
  [bthreads]
  (loop [st (state/init bthreads)
         events []]
    (if-some [e (:next-event st)]
      (recur (state/step st e) (conj events e))
      events)))

(defrecord CustomPriorityBid [req prio]
  bid/Bid
  (request [_] req)
  (wait-on [_] #{})
  (block [_] #{})
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] prio))

(defrecord PriorityFieldBid [request priority]
  bid/Bid
  (request [_] request)
  (wait-on [_] #{})
  (block [_] #{})
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] priority))

(deftest bid-protocol-priority-on-maps-and-nil
  (is (nil? (bid/priority nil)))
  (is (nil? (bid/priority {:request #{:a}})))
  (is (= 0 (bid/priority {:request #{:a} :priority 0})))
  (is (= 5 (bid/priority {:request #{:a} :priority 5})))
  (is (= ##Inf (bid/priority {:request #{:a} :priority ##Inf})))
  (is (= ##-Inf (bid/priority {:request #{:a} :priority ##-Inf}))))

(deftest immediate-per-bid-priority-is-not-sticky
  (let [worker (b/bids [{:request #{:urgent} :priority 10}
                        {:request #{:normal-after-urgent}}])
        peer (b/bids [{:request #{:peer-mid} :priority 5}])
        s0 (state/init {:worker worker :peer peer})
        s1 (state/step s0 :urgent)
        s2 (state/step s1 :peer-mid)]
    (is (= [[10 #{:worker}] [5 #{:peer}]] (tier-entries s0)))
    (is (= :urgent (:next-event s0)))
    (is (= [[5 #{:peer}] [0 #{:worker}]] (tier-entries s1))
        "Next bid without :priority immediately reverts to default 0")
    (is (= :peer-mid (:next-event s1)))
    (is (= [[0 #{:worker}]] (tier-entries s2)))
    (is (= :normal-after-urgent (:next-event s2)))))

(deftest dynamic-priority-escalation-and-demotion
  (let [escalator (b/bids [{:request #{:first} :priority -5}
                           {:request #{:second} :priority 20}
                           {:request #{:third} :priority -10}])
        steady (b/bids [{:request #{:steady-1}}
                        {:request #{:steady-2}}])]
    (is (= [:steady-1 :steady-2 :first :second :third]
           (run-events {:escalator escalator :steady steady})))))

(deftest blocked-higher-tier-falls-through-and-resumes-when-unblocked
  (let [high (b/bids [{:request #{:vip} :priority 10}])
        gate (b/bids [{:request #{:open-gate} :block #{:vip}}])
        low (b/bids [{:request #{:low} :priority -5}])]
    (is (= [:open-gate :vip :low]
           (run-events {:high high :gate gate :low low})))))

(deftest equal-tier-branching-returns-all-unblocked-events
  (let [s (state/init {:a {:request #{:a} :priority 5}
                       :b {:request #{:b} :priority 5}
                       :c {:request #{:c} :priority 1}})]
    (is (= #{:a :b}
           (set (selection/prioritized-events (:bthreads-by-priority s)
                                              (:bthread->bid s)
                                              (:blocks s)))))))

(deftest mixed-numeric-types-and-numeric-equality
  (let [s (state/init
           #?(:clj
              {:inf {:request #{:inf} :priority ##Inf}
               :ratio {:request #{:ratio} :priority 3/2}
               :int-one {:request #{:int-one} :priority 1}
               :double-one {:request #{:double-one} :priority 1.0}
               :bigint {:request #{:bigint} :priority 2N}
               :bigdec {:request #{:bigdec} :priority 0.5M}
               :neg-inf {:request #{:neg-inf} :priority ##-Inf}}
              :cljs
              {:inf {:request #{:inf} :priority ##Inf}
               :two {:request #{:two} :priority 2}
               :frac {:request #{:frac} :priority 1.5}
               :int-one {:request #{:int-one} :priority 1}
               :double-one {:request #{:double-one} :priority 1.0}
               :half {:request #{:half} :priority 0.5}
               :neg-inf {:request #{:neg-inf} :priority ##-Inf}}))]
    (is (= :inf (:next-event s)))
    (is (= #{:int-one :double-one}
           (get (:bthreads-by-priority s) 1))
        "Numerically equal 1 and 1.0 share the same tier")
    (let [events (run-events
                  #?(:clj
                     {:inf (b/bids [{:request #{:inf} :priority ##Inf}])
                      :bigint (b/bids [{:request #{:bigint} :priority 2N}])
                      :ratio (b/bids [{:request #{:ratio} :priority 3/2}])
                      :bigdec (b/bids [{:request #{:bigdec} :priority 0.5M}])
                      :neg (b/bids [{:request #{:neg} :priority -3.5}])
                      :neg-inf (b/bids [{:request #{:neg-inf} :priority ##-Inf}])}
                     :cljs
                     {:inf (b/bids [{:request #{:inf} :priority ##Inf}])
                      :two (b/bids [{:request #{:two} :priority 2}])
                      :frac (b/bids [{:request #{:frac} :priority 1.5}])
                      :half (b/bids [{:request #{:half} :priority 0.5}])
                      :neg (b/bids [{:request #{:neg} :priority -3.5}])
                      :neg-inf (b/bids [{:request #{:neg-inf} :priority ##-Inf}])}))]
      (is (= #?(:clj [:inf :bigint :ratio :bigdec :neg :neg-inf]
                :cljs [:inf :two :frac :half :neg :neg-inf])
             events)))))

(deftest construction-time-invalid-priorities-throw
  (doseq [bad [##NaN :high "1" true [] {}]]
    (is (not (priority/valid-priority? bad)))
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo
                    :cljs js/Error)
                 (b/with-priority bad {:request #{:a}})))
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo
                    :cljs js/Error)
                 (priority/tiers bad #{:a})))))

(deftest runtime-invalid-bid-priority-at-init-emits-non-terminal-error-event
  (doseq [bad [##NaN :high "1" true [] {}]]
    (let [bad-bid {:request #{:should-not-fire}
                   :block #{:high-peer}
                   :bthreads {:never-spawned {:request #{:child}}}
                   :priority bad}
          s (state/init {:bad bad-bid
                         :peer {:request #{:high-peer} :priority 1000}})
          err (:next-event s)]
      (is (= :pavlov/invalid-bid-priority (:type err)))
      (is (true? (:invariant-violated err)))
      (is (not (:terminal err)))
      (is (= :bad (:bthread err)))
      (is (nil? (:event err)))
      (is (= (dissoc bad-bid :priority) (dissoc (:bid err) :priority)))
      (if (and (number? bad) (not (== bad bad)))
        (is (and (number? (:priority err))
                 (not (== (:priority err) (:priority err)))))
        (is (= bad (:priority err))))
      (is (not (contains? (:name->bthread s) :never-spawned))
          "Malformed bid's :bthreads must not be spawned")
      (is (empty? (:blocks s))
          "Malformed bid's :block must not take effect")
      (is (not (contains? (:requests s) :should-not-fire))
          "Malformed bid's :request must not be indexed")
      (let [after-err (state/step s err)]
        (is (not (contains? (:name->bthread after-err) :bad))
            "Broken bthread retires cleanly when the error event is stepped")))))

(deftest runtime-invalid-bid-priority-on-step-emits-non-terminal-error-event
  (let [flaky (b/bids [{:request #{:step-1}}
                       {:request #{:should-not-fire}
                        :bthreads {:never-spawned {:request #{:child}}}
                        :priority ##NaN}])
        peer (b/bids [{:wait-on #{:step-1}}
                      {:request #{:peer-urgent} :priority 1000}])
        s0 (state/init {:flaky flaky :peer peer})
        s1 (state/step s0 :step-1)
        err (:next-event s1)]
    (is (= :step-1 (:next-event s0)))
    (is (= :pavlov/invalid-bid-priority (:type err)))
    (is (true? (:invariant-violated err)))
    (is (not (:terminal err)))
    (is (= :flaky (:bthread err)))
    (is (= :step-1 (:event err)))
    (is (not (contains? (:name->bthread s1) :never-spawned)))
    (is (not (contains? (:requests s1) :should-not-fire)))))

(deftest unhandled-step-fn-error-runs-at-infinite-priority
  (let [broken (b/step (fn [_ event]
                         (if event
                           (throw (ex-info "boom" {:stage :step}))
                           [nil {:request #{:go}}])))
        peer (b/bids [{:wait-on #{:go}}
                      {:request #{:peer-urgent} :priority 1000}])
        s0 (state/init {:broken broken :peer peer})
        s1 (state/step s0 :go)
        err (:next-event s1)]
    (is (= :pavlov/unhandled-step-fn-error (:type err)))
    (is (true? (:invariant-violated err)))
    (is (not (:terminal err)))
    (let [s2 (state/step s1 err)]
      (is (not (contains? (:name->bthread s2) :broken))
          "Crashed bthread retires cleanly when its error event is stepped")
      (is (= :peer-urgent (:next-event s2))
          "Healthy peer bthreads continue after the crashed bthread retires"))))

(deftest same-priority-bid-change-preserves-tier-map-identity
  (let [worker (b/bids [{:request #{:a} :priority 3}
                        {:request #{:b} :priority 3}])
        s0 (state/init {:worker worker})
        s1 (state/step s0 :a)]
    (is (identical? (:bthreads-by-priority s0)
                    (:bthreads-by-priority s1))
        "Changing events within the same priority tier does not rebuild tiers")))

(deftest with-priority-defaults-overrides-custom-bids-and-state-delegation
  (testing "applies default priority and allows explicit 0 or higher override"
    (let [bt (b/with-priority 10
               (b/bids [{:request #{:defaulted}}
                        {:request #{:explicit-zero} :priority 0}
                        {:request #{:explicit-high} :priority 25}]))]
      (is (= {:request #{:defaulted} :priority 10} (b/notify! bt nil)))
      (is (= {:request #{:explicit-zero} :priority 0} (b/notify! bt :defaulted)))
      (is (= {:request #{:explicit-high} :priority 25} (b/notify! bt :explicit-zero)))
      (is (nil? (b/notify! bt :explicit-high)))))

  (testing "wraps custom Bid implementations when priority is nil and leaves non-nil intact"
    (let [nil-prio-bt (b/with-priority 7
                        (b/step (fn [_ _] [nil (->CustomPriorityBid #{:c1} nil)])))
          explicit-bt (b/with-priority 7
                        (b/step (fn [_ _] [nil (->CustomPriorityBid #{:c2} 2)])))
          s (state/init {:nil-prio nil-prio-bt :explicit explicit-bt})]
      (is (= [[7 #{:nil-prio}] [2 #{:explicit}]] (tier-entries s)))
      (is (= :c1 (:next-event s)))))

  (testing "delegates state, set-state, and label to inner bthread"
    (let [inner (b/step (fn [n _]
                          (let [next-n (inc (or n 0))]
                            [next-n {:request #{next-n}}]))
                        {:label (fn [_] :counter-label)})
          wrapped (b/with-priority 5 inner)]
      (is (= :counter-label (bthread-proto/label wrapped)))
      (is (= {:request #{1} :priority 5} (b/notify! wrapped nil)))
      (let [saved (b/state wrapped)]
        (is (= 1 saved))
        (is (= {:request #{2} :priority 5} (b/notify! wrapped 1)))
        (b/set-state wrapped saved)
        (is (= 1 (b/state wrapped)))
        (is (= {:request #{2} :priority 5} (b/notify! wrapped 1))))))

  (testing "preserves stateless identity when wrapping a plain map bthread"
    (let [wrapped (b/with-priority 5 {:request #{:ping}})]
      (is (identical? wrapped (b/state wrapped))))))

(deftest dynamic-spawning-uses-child-bid-priority
  (let [parent (b/with-priority 10
                 (b/bids [(fn [_]
                            {:request #{:parent-work}
                             :bthreads {:high-child (b/bids [{:request #{:child-hi} :priority 20}])
                                        :low-child (b/bids [{:request #{:child-lo} :priority -5}])}})]))]
    (is (= [:child-hi :parent-work :child-lo]
           (run-events {:parent parent})))))

(deftest invalid-bid-priority-retires-multi-step-bthread-without-re-notifying
  (testing "multi-step b/bids retires permanently after invalid priority"
    (let [s0 (state/init {:bad (b/bids [{:request #{:a} :priority :high}
                                        {:request #{:b}}])})
          err (:next-event s0)
          s1 (state/step s0 err)]
      (is (= :pavlov/invalid-bid-priority (:type err)))
      (is (not (contains? (:name->bthread s1) :bad)))
      (is (not (contains? (:bthread->bid s1) :bad)))
      (is (not (contains? (:requests s1) :b)))
      (is (empty? (:bthreads-by-priority s1)))
      (is (nil? (:next-event s1)))))

  (testing "step-fn bthread is not called again when stepping its invalid-bid-priority error"
    (let [!calls (atom 0)
          !observer-seen (atom [])
          bad (b/step (fn [_ event]
                        (swap! !calls inc)
                        (if (nil? event)
                          [:init {:request #{:a} :priority :not-a-number}]
                          (throw (ex-info "broken bthread must not be re-notified" {:event event})))))
          observer (b/step (fn [s event]
                             (when event
                               (swap! !observer-seen conj event))
                             [s {:wait-on #{:pavlov/invalid-bid-priority}}]))
          s0 (state/init {:bad bad :observer observer})
          err (:next-event s0)
          s1 (state/step s0 err)]
      (is (= :pavlov/invalid-bid-priority (:type err)))
      (is (= 1 @!calls))
      (is (not (contains? (:name->bthread s1) :bad)))
      (is (= [err] @!observer-seen)
          "Other bthreads waiting on :pavlov/invalid-bid-priority are still notified"))))

(deftest with-priority-preserves-value-equality-for-custom-bids
  (testing "defrecord Bid reading :priority field preserves record value equality"
    (let [bt (b/with-priority 7
               (b/step (fn [_ _] [nil (->PriorityFieldBid #{:a} nil)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= 7 (bid/priority b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2))))))

  (testing "defrecord Bid returning nil from priority converts to equal plain bid maps"
    (let [bt (b/with-priority 7
               (b/step (fn [_ _] [nil (->CustomPriorityBid #{:a} nil)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= 7 (bid/priority b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2))))))

  (testing "reify Bid returning nil from priority converts to equal plain bid maps"
    (let [make-reified (fn []
                         (reify bid/Bid
                           (request [_] #{:a})
                           (wait-on [_] #{:w})
                           (block [_] #{:blk})
                           (bthreads [_] nil)
                           (hot [_] true)
                           (priority [_] nil)))
          bt (b/with-priority 7
               (b/step (fn [_ _] [nil (make-reified)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= 7 (bid/priority b1)))
      (is (true? (bid/hot b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2)))))))

#?(:squint nil
   :default
   (deftest descending-tiers-predicate-and-metadata-preservation
     (let [t0 (priority/empty-tiers)
           t1 (priority/add-priorities t0 {:low {:request #{:l} :priority 1}
                                           :high {:request #{:h} :priority 10}})
           t2 (priority/step-priorities t1
                                        {:low {:request #{:l} :priority 1}
                                         :high {:request #{:h} :priority 10}}
                                        {:low {:request #{:l} :priority 20}}
                                        [:low])
           t3 (priority/remove-priorities t2
                                          {:low {:request #{:l} :priority 20}
                                           :high {:request #{:h} :priority 10}}
                                          #{:high})]
       (is (priority/descending-tiers? t0))
       (is (priority/descending-tiers? t1))
       (is (priority/descending-tiers? t2))
       (is (priority/descending-tiers? t3))
       (is (not (priority/descending-tiers? (sorted-map 1 #{:low} 10 #{:high}))))
       (is (not (priority/descending-tiers? {1 #{:low} 10 #{:high}}))))))

(deftest request-priority-index-operations
  (let [bids {:safety {:wait-on #{:bad} :priority ##Inf}
              :blocker {:block #{:x} :priority 10}
              :high {:request #{:h} :priority 5}
              :low {:request #{:l} :priority 0}}
        t0 (priority/init-request-priorities bids)]
    (is (= [[5 #{:high}] [0 #{:low}]]
           (mapv (fn [[p ks]] [p ks]) t0)))
    #?(:squint nil
       :default (is (priority/descending-tiers? t0)))
    (let [t1 (priority/step-request-priorities
              t0
              bids
              {:safety {:wait-on #{:bad :worse} :priority ##Inf}}
              #{:safety})]
      (is (identical? t0 t1)
          "Wait-only to wait-only transition returns the same index instance"))
    (let [t2 (priority/step-request-priorities
              t0
              bids
              {:safety {:request #{:violation} :priority ##Inf}
               :high {:wait-on #{:done} :priority 5}}
              #{:safety :high})]
      (is (= [[##Inf #{:safety}] [0 #{:low}]]
             (mapv (fn [[p ks]] [p ks]) t2))))
    (let [t3 (priority/remove-request-priorities t0 bids #{:high :safety})]
      (is (= [[0 #{:low}]]
             (mapv (fn [[p ks]] [p ks]) t3))))))

(deftest shift-priority-preserves-subsystem-hierarchy-under-external-priority
  (testing "shifting a multi-tier subsystem by bp/external-priority preserves +10 > 0 > -10"
    (let [make-program
          (fn []
            (let [subsystem {:validation (b/bids [{:request #{:validate} :priority 10}])
                             :normal (b/bids [{:request #{:work}}])
                             :fallback (b/bids [{:request #{:fallback} :priority -10}])}
                  shifted (into {}
                                (map (fn [[k bt]]
                                       [k (b/shift-priority bp/external-priority bt)]))
                                subsystem)]
              (assoc shifted
                     :host-normal (b/bids [{:request #{:host-work}}])
                     :host-fallback (b/bids [{:request #{:host-fallback} :priority -10}]))))
          s0 (state/init (make-program))]
      (is (= [[0 #{:host-normal}]
              [-10 #{:host-fallback}]
              [(+ bp/external-priority 10) #{:validation}]
              [bp/external-priority #{:normal}]
              [(+ bp/external-priority -10) #{:fallback}]]
             (tier-entries s0)))
      (is (= [:host-work :host-fallback :validate :work :fallback]
             (run-events (make-program)))))))

(deftest shift-priority-nested-additive-composition
  (testing "nested shift-priority wrappers compose additively"
    (let [bt (b/shift-priority 5
               (b/shift-priority -20
                 (b/bids [{:request #{:high} :priority 10}
                          {:request #{:defaulted}}
                          {:request #{:low} :priority -10}])))]
      (is (= {:request #{:high} :priority -5} (b/notify! bt nil)))
      (is (= {:request #{:defaulted} :priority -15} (b/notify! bt :high)))
      (is (= {:request #{:low} :priority -25} (b/notify! bt :defaulted)))
      (is (nil? (b/notify! bt :low)))))

  (testing "nested shift-priority on plain map composes additively"
    (let [wrapped (b/shift-priority 5
                    (b/shift-priority -20 {:request #{:ping}}))]
      (is (= {:request #{:ping} :priority -15} wrapped))
      (is (identical? wrapped (b/state wrapped))))))

(deftest shift-priority-preserves-infinite-bid-priorities
  (doseq [delta [-1000000 -10 0 10 1000000]]
    (let [inf-bt (b/shift-priority delta
                   (b/bids [{:request #{:safety} :priority ##Inf}]))
          neg-inf-bt (b/shift-priority delta
                       (b/bids [{:request #{:deadlock} :priority ##-Inf}]))]
      (is (= ##Inf (bid/priority (b/notify! inf-bt nil))))
      (is (= ##-Inf (bid/priority (b/notify! neg-inf-bt nil)))))))

(deftest shift-priority-passes-through-invalid-runtime-bid-priorities
  (doseq [bad [:high ##NaN]]
    (testing (str "stateful bthread emitting invalid priority " bad)
      (let [s0 (state/init {:bad (b/shift-priority -10
                                   (b/bids [{:request #{:should-not-fire}
                                             :priority bad}]))
                            :peer {:request #{:peer} :priority 100}})
            err (:next-event s0)]
        (is (= :pavlov/invalid-bid-priority (:type err)))
        (is (true? (:invariant-violated err)))
        (is (not (:terminal err)))
        (is (= :bad (:bthread err)))))
    (testing (str "stateful bthread emitting invalid priority on step " bad)
      (let [s0 (state/init {:bad (b/shift-priority -10
                                   (b/bids [{:request #{:step-1}}
                                            {:request #{:should-not-fire}
                                             :priority bad}]))
                            :peer (b/bids [{:wait-on #{:step-1}}
                                           {:request #{:peer} :priority 100}])})
            s1 (state/step s0 :step-1)
            err (:next-event s1)]
        (is (= :step-1 (:next-event s0)))
        (is (= :pavlov/invalid-bid-priority (:type err)))
        (is (true? (:invariant-violated err)))
        (is (not (:terminal err)))
        (is (= :bad (:bthread err)))
        (is (= :step-1 (:event err)))))
    (testing (str "plain map bthread with invalid priority " bad)
      (let [s0 (state/init {:bad (b/shift-priority -10
                                   {:request #{:should-not-fire}
                                    :priority bad})
                            :peer {:request #{:peer} :priority 100}})
            err (:next-event s0)]
        (is (= :pavlov/invalid-bid-priority (:type err)))
        (is (true? (:invariant-violated err)))
        (is (not (:terminal err)))
        (is (= :bad (:bthread err)))))))

(deftest shift-priority-construction-time-validation
  (doseq [bad [##Inf ##-Inf ##NaN nil :high "1" true [] {}]]
    (is (not (priority/valid-priority-delta? bad)))
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo
                    :cljs js/Error)
                 (b/shift-priority bad {:request #{:a}})))
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo
                    :cljs js/Error)
                 (b/shift-priority bad nil))))
  (is (nil? (b/shift-priority -10 nil))))

(deftest shift-priority-delegation-stateless-identity-and-custom-bids
  (testing "delegates state, set-state, and label to inner bthread"
    (let [inner (b/step (fn [n _]
                          (let [next-n (inc (or n 0))]
                            [next-n {:request #{next-n} :priority 3}]))
                        {:label (fn [_] :shifted-counter)})
          wrapped (b/shift-priority -10 inner)]
      (is (= :shifted-counter (bthread-proto/label wrapped)))
      (is (= {:request #{1} :priority -7} (b/notify! wrapped nil)))
      (let [saved (b/state wrapped)]
        (is (= 1 saved))
        (is (= {:request #{2} :priority -7} (b/notify! wrapped 1)))
        (b/set-state wrapped saved)
        (is (= 1 (b/state wrapped)))
        (is (= {:request #{2} :priority -7} (b/notify! wrapped 1))))))

  (testing "preserves stateless identity for plain maps and self-state bthreads"
    (let [plain-wrapped (b/shift-priority -5 {:request #{:ping} :priority 2})
          self-state-inner (reify bthread-proto/BThread
                             (notify! [_ _] {:request #{:pong} :priority 2})
                             (state [this] this)
                             (label [_] :self-state)
                             (set-state [_ _] nil))
          reified-wrapped (b/shift-priority -5 self-state-inner)]
      (is (= {:request #{:ping} :priority -3} plain-wrapped))
      (is (identical? plain-wrapped (b/state plain-wrapped)))
      (is (identical? reified-wrapped (b/state reified-wrapped)))
      (is (= {:request #{:pong} :priority -3} (b/notify! reified-wrapped nil)))))

  (testing "defrecord Bid reading :priority field preserves record value equality"
    (let [bt (b/shift-priority -10
               (b/step (fn [_ _] [nil (->PriorityFieldBid #{:a} 3)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= -7 (bid/priority b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2))))))

  (testing "defrecord Bid with non-:priority field converts to equal plain bid maps"
    (let [bt (b/shift-priority -10
               (b/step (fn [_ _] [nil (->CustomPriorityBid #{:a} 3)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= -7 (bid/priority b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2))))))

  (testing "reify Bid shifts priority and converts to equal plain bid maps"
    (let [make-reified (fn []
                         (reify bid/Bid
                           (request [_] #{:a})
                           (wait-on [_] #{:w})
                           (block [_] #{:blk})
                           (bthreads [_] nil)
                           (hot [_] true)
                           (priority [_] 4)))
          bt (b/shift-priority -10
               (b/step (fn [_ _] [nil (make-reified)])))
          b1 (b/notify! bt nil)
          b2 (b/notify! bt :a)]
      (is (= -6 (bid/priority b1)))
      (is (true? (bid/hot b1)))
      (is (= b1 b2))
      #?(:squint nil
         :default (is (= (hash b1) (hash b2)))))))
