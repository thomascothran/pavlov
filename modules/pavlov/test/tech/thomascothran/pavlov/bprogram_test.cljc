(ns tech.thomascothran.pavlov.bprogram-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing async]])
            [tech.thomascothran.pavlov.bprogram :as bp]
            [tech.thomascothran.pavlov.bprogram.proto :as bp-proto]
            #?(:clj [tech.thomascothran.pavlov.bprogram.runtime :as runtime])
            #?(:clj [tech.thomascothran.pavlov.bprogram.state :as state])
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]
            #?(:clj [tech.thomascothran.pavlov.event.publisher.defaults :as publisher])
            [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.event.selection.proto :as sel-proto]
            [tech.thomascothran.pavlov.io :as io])
  #?(:clj (:import [java.util.concurrent LinkedBlockingQueue])))

(def ^:private deadlock-event
  {:type :pavlov/deadlock
   :terminal true})

(def ^:private terminate-event
  {:type :pavlov/terminate
   :terminal true})

(def ^:private kill-event
  {:type :pavlov/kill
   :terminal true})

(defn- await-check
  [p check]
  #?(:clj (check (deref p 2000 ::timeout))
     :cljs (async done
             (.then p
                    (fn [result]
                      (check result)
                      (done))))))

(deftest rejects-non-map-bthreads-and-invalid-external-priority
  (testing "make-program! and execute! reject legacy vector collections"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                          #"requires a map of \{bthread-name bthread\}"
                          (bp/make-program! [[:a {:request #{:a}}]])))
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                          #"requires a map of \{bthread-name bthread\}"
                          (bp/execute! [[:a {:request #{:a}}]]))))
  (testing "invalid :external-event-priority throws upfront"
    (doseq [bad [:low ##NaN nil]]
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Bid :priority must be a non-NaN number"
                            (bp/make-program! {} {:external-event-priority bad})))
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs js/Error)
                            #"Bid :priority must be a non-NaN number"
                            (bp/execute! {} {:external-event-priority bad}))))))

(deftest data-literal-bprogram-works-out-of-the-box
  (let [done-event {:type :done :terminal true}]
    (await-check
     (bp/execute! {:done {:request #{done-event}}})
     (fn [result]
       (is (= done-event result))))))

(deftest execute-orders-by-bid-priority-and-deadlocks-at-neg-inf
  (let [!seen (atom [])
        bthreads {:urgent (b/bids [{:request #{:urgent} :priority 10}])
                  :normal (b/bids [{:request #{:normal}}])
                  :fallback (b/bids [{:request #{:fallback} :priority -10}])
                  :very-low (b/bids [{:request #{:very-low} :priority -1000000000}])}]
    (await-check
     (bp/execute! bthreads
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})
     (fn [result]
       (is (= deadlock-event result))
       (is (= [:urgent :normal :fallback :very-low deadlock-event] @!seen))))))

(deftest execute-supports-immediate-per-bid-priority-and-with-priority-override
  (let [!seen (atom [])
        bthreads {:booster (b/with-priority
                            5
                            (b/bids [{:request #{:step-1}}
                                     {:request #{:step-2} :priority 0}
                                     {:request #{:step-3}}]))
                  :peer (b/bids [{:request #{:peer} :priority 2}])}]
    (await-check
     (bp/execute! bthreads
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})
     (fn [result]
       (is (= deadlock-event result))
       (is (= [:step-1 :peer :step-2 :step-3 deadlock-event] @!seen))))))

(deftest execute-super-step-runs-domain-fallbacks-before-external-replies-and-deadlock
  (let [!seen (atom [])
        bthreads {:start (b/bids [{:request #{:start}}])
                  :fallback (b/bids [{:wait-on #{:start}}
                                     {:request #{:domain-fallback} :priority -100}])}]
    (await-check
     (bp/execute! bthreads
                  {:kill-after 1000
                   :subscribers {:reply (fn [e _]
                                          (when (= :start e)
                                            {:event :external-reply}))
                                 :log (fn [e _]
                                        (swap! !seen conj e)
                                        nil)}})
     (fn [result]
       (is (= deadlock-event result))
       (is (= [:start :domain-fallback :external-reply deadlock-event]
              @!seen))))))

(deftest custom-external-event-priority-overrides-super-step-tier
  (let [!seen (atom [])
        bthreads {:start (b/bids [{:request #{:start}}])
                  :fallback (b/bids [{:wait-on #{:start}}
                                     {:request #{:domain-fallback} :priority -10}])}]
    (await-check
     (bp/execute! bthreads
                  {:kill-after 1000
                   :external-event-priority -5
                   :subscribers {:reply (fn [e _]
                                          (when (= :start e)
                                            {:event :external-reply}))
                                 :log (fn [e _]
                                        (swap! !seen conj e)
                                        nil)}})
     (fn [result]
       (is (= deadlock-event result))
       (is (= [:start :external-reply :domain-fallback deadlock-event]
              @!seen))))))

(deftest execute-deadlocks-when-subscriber-reply-is-blocked
  (let [!seen (atom [])]
    (await-check
     (bp/execute! {:block-reply {:block #{:reply}}
                   :start (b/bids [{:request #{:start}}])}
                  {:kill-after 1000
                   :subscribers {:reply (fn [e _]
                                          (when (= :start e)
                                            {:event :reply}))
                                 :log (fn [e _]
                                        (swap! !seen conj e)
                                        nil)}})
     (fn [result]
       (is (= deadlock-event result))
       (is (= [:start deadlock-event] @!seen))))))

(deftest execute-request-event-and-disabled-deadlock-allow-io-completion
  (let [terminal-event {:type :done :terminal true}
        run (fn [dispatch!]
              (bp/execute!
               {:workflow (b/bids [{:wait-on #{:fetch}}
                                   {:wait-on #{:fetched}}
                                   {:request #{terminal-event}}])}
               {:terminate-on-deadlock false
                :request-event :fetch
                :kill-after 2000
                :subscribers
                {:io (io/make-subscriber!
                      {:fetch (fn [{:keys [on-complete!]}]
                                (on-complete! {:event :fetched}))}
                      {:dispatch! dispatch!})}}))]
    #?(:clj
       (let [task (promise)
             stopped (run #(deliver task %))
             dispatched-task (deref task 1000 ::timeout)]
         (is (fn? dispatched-task))
         (is (= ::pending (deref stopped 30 ::pending)))
         (when (fn? dispatched-task) (dispatched-task))
         (is (= terminal-event (deref stopped 2000 ::timeout))))
       :cljs
       (await-check
        (run #(js/setTimeout % 15))
        (fn [result]
          (is (= terminal-event result)))))))

(deftest execute-kill-after-returns-kill-event
  (await-check
   (bp/execute! {:wait-forever {:wait-on #{:never}}}
                {:terminate-on-deadlock false
                 :kill-after 40})
   (fn [result]
     (is (= kill-event result)))))

(deftest stopped-and-stop-return-consistent-terminal-event-promise
  (let [program (bp/make-program! {:block-terminate {:block #{:pavlov/terminate}}})
        stopped-p (bp/stopped program)
        stop-p (bp/stop! program)]
    #?(:cljs (is (instance? js/Promise stopped-p)))
    (is (= stopped-p stop-p))
    (await-check
     stopped-p
     (fn [result]
       (is (= terminate-event result))))))

(deftest kill-returns-terminal-event-promise-consistent-with-stopped
  (let [program (bp/make-program! {:wait-forever {:wait-on #{:never}}})
        stopped-p (bp/stopped program)
        kill-p (bp/kill! program)]
    #?(:cljs (is (instance? js/Promise kill-p)))
    (is (= stopped-p kill-p))
    (await-check
     kill-p
     (fn [result]
       (is (= kill-event result))))))

(deftest kill-after-natural-termination-preserves-original-terminal-event
  (let [done-event {:type :natural-done :terminal true}
        program (bp/make-program! {:done (b/bids [{:request #{done-event}}])})]
    (await-check
     (bp/stopped program)
     (fn [result]
       (is (= done-event result))
       #?(:clj (is (= done-event (deref (bp/kill! program) 1000 ::timeout)))
          :cljs (is (= (bp/stopped program) (bp/kill! program))))))))

(deftest external-events-preserve-order-duplicates-and-blocking
  (let [!seen (atom [])
        program (bp/make-program!
                 {:blocker (b/bids [{:wait-on #{:unblock}
                                     :block #{:x}}])
                  :after-x (b/bids [{:wait-on #{:x}}
                                    {:request #{:internal-after-x}}])}
                 {:subscribers {:log (fn [e _]
                                       (swap! !seen conj e)
                                       nil)}})]
    (bp/submit-event! program :x)
    (bp/submit-event! program :y)
    (bp/submit-event! program :y)
    (bp/submit-event! program :unblock)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= terminate-event result))
       (is (= [:y :y :unblock :x :internal-after-x terminate-event]
              @!seen))))))

(deftest subscribe-unsubscribe-and-bthread-bids-introspection
  (let [!events-a (atom [])
        !events-b (atom [])
        !saw-bprogram (atom false)
        program (bp/make-program!
                 {:step (b/bids [{:wait-on #{:first}}
                                 {:wait-on #{:second}}])})]
    (bp/subscribe! program :a (fn [e bp]
                                (swap! !events-a conj e)
                                (when (map? (bp/bthread->bids bp))
                                  (reset! !saw-bprogram true))
                                (when (= :first e)
                                  (bp/unsubscribe! bp :a))
                                nil))
    (bp/subscribe! program :b (fn [e _]
                                (swap! !events-b conj e)
                                nil))
    (bp/submit-event! program :first)
    (bp/submit-event! program :second)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= terminate-event result))
       (is (true? @!saw-bprogram))
       (is (= [:first] @!events-a))
       (is (= [:first :second terminate-event] @!events-b))))))

(deftest throwing-subscriber-stays-registered-and-invokes-on-error
  (let [!errors (atom [])
        !flaky-seen (atom [])
        !healthy-seen (atom [])
        program (bp/make-program!
                 {:driver (b/bids [{:request #{:e1}}
                                   {:request #{:e2}}
                                   {:request #{{:type :done :terminal true}}}])}
                 {:subscribers
                  {:flaky (fn [e _]
                            (swap! !flaky-seen conj e)
                            (when (= :e1 e)
                              (throw (ex-info "transient failure" {:event e})))
                            nil)
                   :healthy (fn [e _]
                              (swap! !healthy-seen conj e)
                              nil)}
                  :on-error (fn [err ctx]
                              (swap! !errors conj {:message (ex-message err)
                                                   :subscriber (:subscriber ctx)
                                                   :event (:event ctx)
                                                   :has-bprogram (some? (:bprogram ctx))}))})]
    (await-check
     (bp/stopped program)
     (fn [result]
       (is (= {:type :done :terminal true} result))
       (is (= [{:message "transient failure"
                :subscriber :flaky
                :event :e1
                :has-bprogram true}]
              @!errors))
       (is (= [:e1 :e2 {:type :done :terminal true}] @!flaky-seen)
           "Throwing subscriber must remain registered for subsequent events")
       (is (= [:e1 :e2 {:type :done :terminal true}] @!healthy-seen))))))

(deftest throwing-on-error-handler-does-not-break-program
  (let [done-event {:type :done :terminal true}]
    (await-check
     (bp/execute! {:driver (b/bids [{:request #{:e1}}
                                    {:request #{done-event}}])}
                  {:kill-after 1000
                   :subscribers {:flaky (fn [e _]
                                          (when (= :e1 e)
                                            (throw (ex-info "sub err" {}))))}
                   :on-error (fn [_ _]
                               (throw (ex-info "on-error err" {})))})
     (fn [result]
       (is (= done-event result))))))

(deftest invalid-runtime-bid-priority-retires-offender-and-continues
  (let [!seen (atom [])
        done-event {:type :done :terminal true}]
    (await-check
     (bp/execute! {:broken (b/bids [{:request #{:go}}
                                    {:request #{:bad} :priority :high}])
                   :peer (b/bids [{:wait-on #{:go}}
                                  {:request #{:peer-urgent} :priority 1000}
                                  {:request #{done-event}}])}
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})
     (fn [result]
       (let [err (second @!seen)]
         (is (= done-event result))
         (is (= :pavlov/invalid-bid-priority (:type err)))
         (is (true? (:invariant-violated err)))
         (is (not (:terminal err)))
         (is (= :broken (:bthread err)))
         (is (= :high (:priority err)))
         (is (= [:go err :peer-urgent done-event] @!seen)))))))

(deftest subscriber-should-receive-event-after-bthread-executes
  (let [!stack (atom [])
        bthread (b/step
                 (fn [_ e]
                   (swap! !stack conj [:bthread e])
                   [nil {:wait-on #{:test-event}}]))
        subscriber (fn [x _] (swap! !stack conj [:subscriber x]) nil)
        program (bp/make-program! {:test-bthread bthread}
                                  {:subscribers {:test subscriber}})]
    (bp/submit-event! program :test-event)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= terminate-event result))
       (is (= [[:bthread nil]
               [:bthread :test-event]
               [:subscriber :test-event]]
              (vec (butlast @!stack))))))))

(deftest good-morning-and-evening
  (let [bthreads
        {:good-morning (b/repeat 4 {:request #{:good-morning}})
         :good-evening (b/repeat 4 {:request #{:good-evening}})
         :interlace (b/round-robin
                     [{:wait-on #{:good-morning}
                       :block #{:good-evening}}
                      {:wait-on #{:good-evening}
                       :block #{:good-morning}}])}
        !a (atom [])
        program (bp/make-program! bthreads
                                  {:subscribers {:test (fn [x _] (swap! !a conj x) nil)}})]
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= (interleave (repeat 4 :good-morning)
                          (repeat 4 :good-evening))
              (butlast @!a)))
       (is (= terminate-event result))))))

(deftest sync-call-chain-returns-terminal-event
  (let [bthreads {:request-a (b/bids [{:request #{:a}}])
                  :request-b (b/bids [{:wait-on #{:a}}
                                      {:request #{:b}}])
                  :request-c (b/bids [{:wait-on #{:b}}
                                      {:request #{{:type :c
                                                   :terminal true}}}])}]
    (await-check
     (bp/execute! bthreads {:kill-after 1000})
     (fn [result]
       (is (= {:type :c :terminal true} result))))))

(deftest subscriber-returning-terminal-event-ends-program
  (let [bthreads {:request-a (b/bids [{:request #{:a}}])
                  :request-b (b/bids [{:wait-on #{:a}}
                                      {:request #{:b}}])}
        !a (atom [])
        opts {:kill-after 1000
              :subscribers {:reply (fn [_ _] {:event {:type :c :terminal true}})
                            :log (fn [e _] (swap! !a conj e) nil)}}]
    (await-check
     (bp/execute! bthreads opts)
     (fn [result]
       (is (= {:type :c :terminal true} result))))))

(deftest wait-and-request-same-event
  (let [bthread (b/bids [{:request #{:a}
                          :wait-on #{:a}}
                         {:request #{{:type :b :terminal true}}}])]
    (await-check
     (bp/execute! {:test-bthread bthread} {:kill-after 1000})
     (fn [result]
       (is (= {:type :b :terminal true} result))))))

(deftest dynamic-bthread-spawning
  (testing "bthread spawning another bthread during execution"
    (let [new-bthread-request {:type :new-bthread-request
                               :terminal true}
          bthreads {:original-bthread
                    (b/bids [{:request #{:a}}
                             (fn [_]
                               {:request #{:b}
                                :bthreads {:new-bthread
                                           (b/bids [{:request #{new-bthread-request}}])}})])}]
      (await-check
       (bp/execute! bthreads {:kill-after 1000})
       (fn [result]
         (is (= new-bthread-request result)))))))

(deftest spawn-only-on-initial-bid
  (testing "spawn-only parent retires on init and child receives first event"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [(fn [_]
                            {:bthreads {:spawned (b/bids [{:wait-on #{:start}}
                                                          {:request #{spawned-event}}])}})])
          starter (b/bids [{:request #{:start}}])
          !events (atom [])
          !bthread-sets (atom [])
          subscriber (fn [e program]
                       (swap! !events conj e)
                       (when (= :start (event/type e))
                         (swap! !bthread-sets conj
                                (set (keys (bp/bthread->bids program)))))
                       nil)]
      (await-check
       (bp/execute! {:spawner parent
                     :starter starter}
                    {:kill-after 1000
                     :subscribers {:log subscriber}})
       (fn [result]
         (let [first-bthreads (first @!bthread-sets)]
           (is (= spawned-event result))
           (is (= [:start :spawned] (map event/type @!events)))
           (is (not (contains? first-bthreads :spawner)))
           (is (contains? first-bthreads :spawned))))))))

(deftest spawn-on-final-bid-preempts-with-priority
  (testing "spawned child with higher priority preempts default-priority peers"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [{:request #{:start}}
                          (fn [_]
                            {:bthreads {:spawned (b/bids [{:request #{spawned-event}
                                                           :priority 10}])}})])
          other (b/bids [{:wait-on #{:start}}
                         {:request #{{:type :other :terminal true}}}])
          !events (atom [])]
      (await-check
       (bp/execute! {:parent parent
                     :other other}
                    {:kill-after 1000
                     :subscribers {:log (fn [e _] (swap! !events conj e) nil)}})
       (fn [result]
         (is (= spawned-event result))
         (is (= [:start :spawned] (map event/type @!events))))))))

(deftest spawned-bthread-waits-for-event
  (let [spawned-event {:type :spawned :terminal true}
        parent (b/bids [(fn [_]
                          {:bthreads {:spawned (b/bids [{:wait-on #{:go}}
                                                        {:request #{spawned-event}
                                                         :priority 1}])}})])
        trigger (b/bids [{:request #{:go}}
                         {:request #{:go}}])
        !events (atom [])]
    (await-check
     (bp/execute! {:spawner parent
                   :trigger trigger}
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !events conj e) nil)}})
     (fn [result]
       (is (= spawned-event result))
       (is (= [:go :spawned] (map event/type @!events)))))))

(deftest nested-spawned-bthreads-on-init
  (let [grandchild-event {:type :grandchild :terminal true}
        make-child (fn []
                     (b/bids [(fn [_]
                                {:bthreads {:grandchild (b/bids [{:wait-on #{:start}}
                                                                 {:request #{grandchild-event}}])}})]))
        parent (b/bids [(fn [_] {:bthreads {:child (make-child)}})])
        starter (b/bids [{:request #{:start}}])
        !events (atom [])]
    (await-check
     (bp/execute! {:parent parent
                   :starter starter}
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !events conj e) nil)}})
     (fn [result]
       (is (= grandchild-event result))
       (is (= [:start :grandchild] (map event/type @!events)))))))

(deftest spawned-bthread-notified-when-parent-requests-event
  (let [child-event {:type :child :terminal true}
        parent (b/bids [(fn [_]
                          {:request #{:start}
                           :bthreads {:child (b/bids [{:wait-on #{:start}}
                                                      {:request #{child-event}}])}})])
        !events (atom [])]
    (await-check
     (bp/execute! {:parent parent}
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !events conj e) nil)}})
     (fn [result]
       (is (= child-event result))
       (is (= [:start :child] (map event/type @!events)))))))

(deftest spawned-bthread-does-not-see-triggering-event
  (let [child-event {:type :child :terminal true}
        parent (b/bids [{:wait-on #{:start}}
                        (fn [_]
                          {:bthreads {:child (b/bids [{:wait-on #{:start}}
                                                      {:request #{child-event}}])}})])
        trigger (b/bids [{:request #{:start}}
                         {:request #{:start}}])
        !events (atom [])]
    (await-check
     (bp/execute! {:parent parent
                   :trigger trigger}
                  {:kill-after 1000
                   :subscribers {:log (fn [e _] (swap! !events conj e) nil)}})
     (fn [result]
       (is (= child-event result))
       (is (= [:start :start :child] (map event/type @!events)))))))

(deftest initialization-errors-are-non-terminal-and-retire-offender
  (let [!seen (atom [])
        done-event {:type :done :terminal true}]
    (await-check
     (bp/execute!
      {:broken (b/step (fn [_ _] (throw (ex-info "init failed" {:stage :init}))))
       :done (b/bids [{:request #{done-event}}])}
      {:kill-after 1000
       :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})
     (fn [result]
       (let [err (first @!seen)]
         (is (= done-event result))
         (is (= :pavlov/unhandled-step-fn-error (:type err)))
         (is (not (:terminal err)))
         (is (true? (:invariant-violated err)))
         (is (= {:stage :init} (get-in err [:error :data])))
         (is (= [err done-event] @!seen)))))))

(deftest subscriber-replies-survive-quiescence-and-preserve-order
  (let [run-case
        (fn [requests]
          (let [!seen (atom [])
                reply-types (mapv #(keyword (str (name %) "-reply")) requests)
                program (bp/make-program!
                         {:producer (b/bids (mapv #(hash-map :request #{%}) requests))}
                         {:subscribers
                          {:reply (fn [e prog]
                                    (if (some #{e} requests)
                                      {:event (keyword (str (name e) "-reply"))}
                                      (when (some #{e} reply-types)
                                        (when (= (count requests)
                                                 (count (swap! !seen conj e)))
                                          (bp/stop! prog))
                                        nil)))}})]
            {:stopped (bp/stopped program)
             :reply-types reply-types
             :!seen !seen
             :program program}))]
    #?(:clj
       (doseq [requests [[:start] [:start :middle :last]]]
         (let [{:keys [stopped reply-types !seen program]} (run-case requests)]
           (try
             (is (= terminate-event (deref stopped 1000 ::timeout))
                 (str "Replies to " requests))
             (is (= reply-types @!seen))
             (finally (bp/kill! program)))))
       :cljs
       (async done
         (let [c1 (run-case [:start])]
           (-> (:stopped c1)
               (.then (fn [r1]
                        (is (= terminate-event r1))
                        (is (= (:reply-types c1) @(:!seen c1)))
                        (let [c2 (run-case [:start :middle :last])]
                          (.then (:stopped c2)
                                 (fn [r2]
                                   (is (= terminate-event r2))
                                   (is (= (:reply-types c2) @(:!seen c2)))
                                   (done))))))))))))

(deftest external-events-have-lower-priority-than-internal-requests
  (let [!seen (atom [])
        program (bp/make-program!
                 {:block-until-unblock (b/bids [{:wait-on #{:unblock}
                                                 :block #{:x1 :x2}}])
                  :after-x1 (b/bids [{:wait-on #{:x1}}
                                     {:request #{:internal}}])}
                 {:subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})]
    (bp/submit-event! program :x1)
    (bp/submit-event! program :x2)
    (bp/submit-event! program :unblock)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= terminate-event result))
       (is (= [:unblock :x1 :internal :x2 terminate-event] @!seen))))))

(deftest blocked-subscriber-event-waits-until-unblocked
  (let [!seen (atom [])
        #?@(:clj [started (promise)]
            :cljs [!unblock-scheduled (atom false)])
        program
        (bp/make-program!
         {:block-reply-until-unblock (b/bids [{:wait-on #{:unblock}
                                               :block #{:reply}}])
          :start (b/bids [{:request #{:start}}])}
         {:subscribers
          {:reply (fn [e _]
                    (when (= :start e)
                      {:event :reply}))
           :log (fn [e _]
                  (swap! !seen conj e)
                  #?(:clj (when (= :start e) (deliver started true)))
                  nil)}})]
    #?(:clj
       (try
         (is (= true (deref started 1000 ::timeout)))
         (Thread/sleep 50)
         (is (= [:start] @!seen) ":reply is blocked, so it must not be selected")
         (bp/submit-event! program :unblock)
         (is (= terminate-event (deref (bp/stop! program) 1000 ::timeout)))
         (is (= [:start :unblock :reply terminate-event] @!seen))
         (finally (bp/kill! program)))
       :cljs
       (async done
         (js/setTimeout
          (fn []
            (when (compare-and-set! !unblock-scheduled false true)
              (is (= [:start] @!seen) ":reply is blocked, so it must not be selected")
              (bp/submit-event! program :unblock)
              (.then (bp/stop! program)
                     (fn [result]
                       (is (= terminate-event result))
                       (is (= [:start :unblock :reply terminate-event] @!seen))
                       (done)))))
          25)))))

(deftest with-priority-external-priority-preserves-plain-maps-and-super-step-order
  (testing "b/with-priority with bp/external-priority preserves plain maps and explicit overrides"
    (let [wrapped (update-vals
                   {:plain {:request #{:plain}}
                    :steps (b/bids [{:request #{:from-ext}}
                                    {:request #{:explicit-override} :priority 5}])}
                   #(b/with-priority bp/external-priority %))
          plain-bt (:plain wrapped)
          steps-bt (:steps wrapped)]
      (is (= {:request #{:plain} :priority bp/external-priority}
             plain-bt)
          "Plain map bthreads stay plain maps with default priority applied")
      (is (identical? plain-bt (b/state plain-bt)))
      (is (= {:request #{:from-ext} :priority bp/external-priority}
             (b/notify! steps-bt nil)))
      (is (= {:request #{:explicit-override} :priority 5}
             (b/notify! steps-bt :from-ext)))))

  (testing "enforces super-step ordering below negative domain fallbacks"
    (let [!seen (atom [])
          bthreads (merge
                    {:domain (b/bids [{:request #{:domain-work}}])
                     :fallback (b/bids [{:request #{:fallback-work} :priority -10}])}
                    (update-vals
                     {:ext (b/bids [{:request #{{:type :ext-event :terminal true}}}])}
                     #(b/with-priority bp/external-priority %)))]
      (await-check
       (bp/execute! bthreads
                    {:kill-after 1000
                     :subscribers {:log (fn [e _] (swap! !seen conj (event/type e)) nil)}})
       (fn [result]
         (is (= :ext-event (event/type result)))
         (is (= [:domain-work :fallback-work :ext-event] @!seen)))))))

#?(:clj
   (deftest execute-exits-after-internally-selected-terminal-event
     (let [popped (promise)
           queue (reify bp-proto/BProgramQueue
                   (conj [_ _event])
                   (pop [_]
                     (deliver popped true)
                     {:type :unexpected-pop
                      :terminal true}))
           terminal-event {:type :done :terminal true}
           result @(bp/execute!
                    {:driver (b/bids [{:request [:start]}
                                      {:request [terminal-event]}])}
                    {:in-queue queue})]
       (is (= terminal-event result))
       (is (= ::not-called (deref popped 100 ::not-called))))))

#?(:clj
   (deftest kill-stops-the-current-internal-event-chain
     ;; Run the real event loop synchronously so assertions happen after it exits,
     ;; with no timing-based assertion or runaway background thread. Ten requests
     ;; bound the broken implementation; kill should stop it after just one.
     (let [seen (atom [])
           opts {:!state (atom (state/init {:loop (b/repeat 10 {:request #{:tick}})}))
                 :in-queue (LinkedBlockingQueue.)
                 :stopped (promise)
                 :!runner (atom :running)
                 :!timeout-task (atom nil)}
           opts (assoc opts :publisher
                       (publisher/make-publisher!
                        {:subscribers
                         {:kill-on-first (fn [e _]
                                           (swap! seen conj e)
                                           (when (= 1 (count @seen))
                                             (#'runtime/kill-program! opts))
                                           nil)}}))]
       (#'runtime/run-drain-loop! nil opts true)
       (is (= kill-event @(:stopped opts)))
       (is (= [:tick] @seen))
       (is (= 3 (b/state (get-in @(:!state opts) [:name->bthread :loop])))
           "No further bthread steps should run after kill"))))

(deftest make-program-high-external-priority-submit-preempts-mid-cascade
  (let [done-event {:type :done :terminal true}
        !seen (atom [])
        prog (bp/make-program!
              {:cascade (b/bids [{:request #{:step-1}}
                                 {:request #{:step-2}}
                                 {:request #{done-event}}])}
              {:external-event-priority 100
               :subscribers
               {:submitter (fn [e bp]
                             (swap! !seen conj e)
                             (when (= :step-1 e)
                               (bp/submit-event! bp :urgent))
                             nil)}})]
    (await-check
     (bp/stopped prog)
     (fn [result]
       (is (= done-event result))
       (is (= [:step-1 :urgent :step-2 done-event] @!seen))))))

(deftest custom-event-selector-controls-execute-and-make-program
  (let [winning-events (fn [state]
                         (selection/prioritized-events
                          (get state :requests-by-priority (get state :bthreads-by-priority))
                          (get state :bthread->bid)
                          (get state :blocks {})))
        reverse-fn (fn [state]
                     (let [events (winning-events state)]
                       (when (seq events)
                         (last (sort-by #(name (event/type %)) events)))))
        reverse-proto (reify sel-proto/EventSelector
                        (select-event [_ state]
                          (reverse-fn state)))
        forward-fn (fn [state]
                     (let [events (winning-events state)]
                       (when (seq events)
                         (first (sort-by #(name (event/type %)) events)))))
        make-bthreads (fn []
                        {:a (b/bids [{:request #{:alpha}} {:request #{:delta}}])
                         :b (b/bids [{:request #{:beta}} {:request #{:gamma}}])})
        !seen-proto (atom [])
        !seen-fn (atom [])
        !seen-mp (atom [])
        p1 (bp/execute! (make-bthreads)
                        {:event-selector reverse-proto
                         :subscribers {:log (fn [e _] (swap! !seen-proto conj e) nil)}})
        p2 (bp/execute! (make-bthreads)
                        {:event-selector forward-fn
                         :subscribers {:log (fn [e _] (swap! !seen-fn conj e) nil)}})
        mp (bp/make-program! (make-bthreads)
                             {:event-selector reverse-fn
                              :subscribers {:log (fn [e _] (swap! !seen-mp conj e) nil)}})]
    #?(:clj
       (do
         (is (= deadlock-event (deref p1 2000 ::timeout)))
         (is (= [:beta :gamma :alpha :delta deadlock-event] @!seen-proto))
         (is (= deadlock-event (deref p2 2000 ::timeout)))
         (is (= [:alpha :beta :delta :gamma deadlock-event] @!seen-fn))
         (is (= terminate-event (deref (bp/stop! mp) 2000 ::timeout)))
         (is (= [:beta :gamma :alpha :delta terminate-event] @!seen-mp)))
       :cljs
       (async done
         (-> p1
             (.then (fn [r1]
                      (is (= deadlock-event r1))
                      (is (= [:beta :gamma :alpha :delta deadlock-event] @!seen-proto))
                      p2))
             (.then (fn [r2]
                      (is (= deadlock-event r2))
                      (is (= [:alpha :beta :delta :gamma deadlock-event] @!seen-fn))
                      (bp/stop! mp)))
             (.then (fn [r3]
                      (is (= terminate-event r3))
                      (is (= [:beta :gamma :alpha :delta terminate-event] @!seen-mp))
                      (done))))))))

(deftest custom-non-blocking-queue-works-cross-platform
  (let [!items (atom [])
        !enqueued (atom 0)
        !drained (atom 0)
        custom-q (reify bp-proto/NonBlockingQueue
                   (enqueue! [_ event]
                     (swap! !enqueued inc)
                     (swap! !items conj event)
                     nil)
                   (drain! [_]
                     (swap! !drained inc)
                     (if (seq @!items)
                       (first (swap-vals! !items (constantly [])))
                       [])))
        !seen (atom [])
        program (bp/make-program!
                 {:listener (b/bids [{:wait-on #{:ping}}
                                     {:request #{:pong}}])}
                 {:in-queue custom-q
                  :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})]
    (bp/submit-event! program :ping)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= terminate-event result))
       (is (= [:ping :pong terminate-event] @!seen))
       (is (>= @!enqueued 2))
       (is (pos? @!drained))))))

(deftest bthread-bids-excludes-internal-runtime-bthreads
  (is (= :pavlov.internal/external-events-submitted
         bp/external-events-submitted))
  (let [!execute-keys (atom nil)
        !make-program-keys (atom nil)
        done-event {:type :done :terminal true}
        p-exec (bp/execute!
                {:worker (b/bids [{:wait-on #{:go}}
                                  {:request #{done-event}}])}
                {:request-event :go
                 :subscribers {:inspect (fn [e bp]
                                          (when (= :go e)
                                            (reset! !execute-keys
                                                    (set (keys (bp/bthread->bids bp)))))
                                          nil)}})
        mp (bp/make-program!
            {:worker (b/bids [{:wait-on #{:go}}
                              {:wait-on #{:stay}}])}
            {:subscribers {:inspect (fn [e bp]
                                      (when (= :go e)
                                        (reset! !make-program-keys
                                                (set (keys (bp/bthread->bids bp)))))
                                      nil)}})]
    (bp/submit-event! mp :go)
    #?(:clj
       (do
         (is (= done-event (deref p-exec 2000 ::timeout)))
         (is (= #{:worker} @!execute-keys)
             "execute! bthread->bids must exclude :pavlov.internal/* bthreads")
         (is (= terminate-event (deref (bp/stop! mp) 2000 ::timeout)))
         (is (= #{:worker} @!make-program-keys)
             "make-program! bthread->bids must exclude :pavlov.internal/* bthreads"))
       :cljs
       (async done
         (-> p-exec
             (.then (fn [exec-result]
                      (is (= done-event exec-result))
                      (is (= #{:worker} @!execute-keys)
                          "execute! bthread->bids must exclude :pavlov.internal/* bthreads")
                      (bp/stop! mp)))
             (.then (fn [mp-result]
                      (is (= terminate-event mp-result))
                      (is (= #{:worker} @!make-program-keys)
                          "make-program! bthread->bids must exclude :pavlov.internal/* bthreads")
                      (done))))))))

(deftest execute-supports-event-matchers-end-to-end
  (let [!seen (atom [])
        bthreads
        {:compliance {:block-where
                      {:wire/send [:and
                                   [:> :amount 10000]
                                   [:not {:dual-approved? true}]]}}
         :order-ready (b/after-all-where
                       [[:wire/send {:dual-approved? true}]
                        [:audit/ok {:batch 1}]]
                       (fn [events]
                         {:request #{{:type :batch/done
                                      :count (count events)
                                      :terminal true}}}))
         :sender (b/scenario
                  [{:request [{:type :wire/send :amount 25000 :dual-approved? false}
                              {:type :wire/send :amount 500 :dual-approved? false}]}
                   {:request #{{:type :wire/send :amount 25000 :dual-approved? true}}}
                   {:request #{{:type :audit/ok :batch 1}}}
                   {:wait-where {:batch/done {:count 2}}}]
                  {:until-where {:batch/cancelled {:batch 1}}})}
        done-p (bp/execute! bthreads
                            {:subscribers
                             {:log (fn [e _] (swap! !seen conj e))}})]
    #?(:clj
       (let [terminal (deref done-p 2000 ::timeout)]
         (is (= {:type :batch/done :count 2 :terminal true} terminal))
         (is (= [{:type :wire/send :amount 500 :dual-approved? false}
                 {:type :wire/send :amount 25000 :dual-approved? true}
                 {:type :audit/ok :batch 1}
                 {:type :batch/done :count 2 :terminal true}]
                @!seen)))
       :cljs
       (async done
              (-> done-p
                  (.then (fn [terminal]
                           (is (= {:type :batch/done :count 2 :terminal true} terminal))
                           (is (= [{:type :wire/send :amount 500 :dual-approved? false}
                                   {:type :wire/send :amount 25000 :dual-approved? true}
                                   {:type :audit/ok :batch 1}
                                   {:type :batch/done :count 2 :terminal true}]
                                  @!seen))
                           (done))))))))

#?(:clj
   (deftest execute-runs-pure-program-synchronously-on-caller-thread
     (let [caller-thread-id (.getId (Thread/currentThread))
           !step-thread-ids (atom [])
           !sub-thread-ids (atom [])
           done-event {:type :done :terminal true}
           driver (b/step (fn [s _]
                            (swap! !step-thread-ids conj (.getId (Thread/currentThread)))
                            (case s
                              nil [:step-1 {:request #{:tick}}]
                              :step-1 [:done {:request #{done-event}}]
                              [:done nil])))
           stopped-p (bp/execute!
                      {:driver driver}
                      {:subscribers
                       {:check (fn [_ _]
                                 (swap! !sub-thread-ids conj (.getId (Thread/currentThread)))
                                 nil)}})]
       (is (realized? stopped-p)
           "Pure execute! should realize its stopped promise before returning")
       (is (= done-event @stopped-p))
       (is (every? #(= caller-thread-id %) @!step-thread-ids)
           "All bthread steps should execute on the caller thread")
       (is (every? #(= caller-thread-id %) @!sub-thread-ids)
           "Synchronous subscriber callbacks should execute on the caller thread"))))

#?(:clj
   (deftest execute-resumes-from-async-subscriber-on-another-thread
     (let [caller-thread-id (.getId (Thread/currentThread))
           !reply-thread-id (atom nil)
           done-event {:type :done :terminal true}
           stopped-p (bp/execute!
                      {:workflow (b/bids [{:request #{:request-io}}
                                          {:wait-on #{:io-done}}
                                          {:request #{done-event}}])}
                      {:terminate-on-deadlock false
                       :kill-after 2000
                       :subscribers
                       {:async-io (fn [e bp]
                                    (when (= :request-io e)
                                      (future
                                        (Thread/sleep 20)
                                        (reset! !reply-thread-id (.getId (Thread/currentThread)))
                                        (bp/submit-event! bp :io-done)))
                                    nil)}})]
       (is (not (realized? stopped-p))
           "execute! returns pending promise when quiescent under :terminate-on-deadlock false")
       (is (= done-event (deref stopped-p 2000 ::timeout)))
       (is (some? @!reply-thread-id))
       (is (not= caller-thread-id @!reply-thread-id)))))

#?(:clj
   (deftest execute-kill-after-terminates-infinite-synchronous-loop
     (let [stopped-p (bp/execute!
                      {:spin (b/repeat {:request #{:tick}})}
                      {:kill-after 40})]
       (is (= kill-event (deref stopped-p 2000 ::timeout))))))
