(ns tech.thomascothran.pavlov.explorer.explorer-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]
            [tech.thomascothran.pavlov.explorer :as explorer]
            [tech.thomascothran.pavlov.explorer.demo :as demo]
            [tech.thomascothran.pavlov.explorer.page :as page]
            [tech.thomascothran.pavlov.explorer.position :as position]
            [tech.thomascothran.pavlov.explorer.program :as program]
            [tech.thomascothran.pavlov.explorer.wayfinding :as wayfinding]
            [tech.thomascothran.pavlov.explorer.whatif :as whatif]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.model.check :as check]))

(defn- entry [id] (first (filter #(= id (:id %)) demo/catalogue)))

(defn- trace
  "Fingerprints for a route through `program`. Each step is a substring of
  the printed event to choose."
  [program steps]
  (loop [node (:root program), steps steps, fps []]
    (if-let [step (first steps)]
      (let [edge (first (filter #(str/includes? (pr-str (:event %)) step)
                                (get-in program [:out node])))]
        (assert edge (str "no choice matching " step))
        (recur (:to edge) (rest steps) (conj fps (:fingerprint edge))))
      fps)))

(defn- at [program steps] (position/locate program (trace program steps)))

(defn- kinds [position] (set (map :kind (:banners position))))

(def orders (delay (program/build (entry :order-fulfilment))))
(def accounts (delay (program/build (entry :account-opening))))
(def tickets (delay (program/build (entry :ticket-queue))))

(deftest build-describes-the-program
  (testing "roles come from the config"
    (is (= :rule (get-in @orders [:roles :ship-when-paid])))
    (is (= :environment (get-in @orders [:roles :customer])))
    (is (= :safety (get-in @accounts [:roles :bank/account-opening-requires-ofac-screening]))))
  (testing "source is found through the var"
    (is (str/starts-with? (get-in @orders [:sources :customer])
                          "(defn make-customer-bthread")))
  (testing "limits and deadlock checking come from the config"
    (is (:truncated? @tickets))
    (is (not (:truncated? @orders)))
    (is (false? (:check-deadlock? @accounts)))
    (is (true? (:check-deadlock? @orders)))))

(deftest a-config-without-a-limit-is-explored-up-to-the-default
  (let [counter (fn [] (b/step (fn [state _] [(inc (or state 0)) {:request #{:tick}}])))
        built (with-redefs [program/default-max-nodes 5]
                (program/build {:id :endless :make-config (fn [] {:bthreads {:counter (counter)}})}))]
    (is (:truncated? built))
    (is (= 5 (count (:nodes built))))))

(deftest explorer-and-model-checker-see-the-same-transitions
  (let [config (demo/make-order-fulfilment-config)
        lts (graph/->lts (check/assemble-bthreads config) {})]
    (is (= (set (map #(select-keys % [:from :to :event]) (:edges lts)))
           (set (map #(select-keys % [:from :to :event])
                     (mapcat val (:out @orders))))))))

(deftest locate-follows-the-trace
  (let [start (at @orders [])]
    (is (empty? (:steps start)))
    (is (= 1 (count (:choices start))))
    (is (empty? (:banners start))))
  (let [position (at @orders ["order/placed"])]
    (is (= [:order/placed] (map (comp :type :edge) (:steps position))))
    (testing "same type, different data, are separate choices"
      (is (= [:payment/declined :payment/received :payment/received]
             (sort (map :type (:choices position)))))
      (is (apply distinct? (map :fingerprint (:choices position)))))
    (testing "the bthreads an event changed are known"
      (is (contains? (:changed position) :payment))
      (is (not (contains? (:changed position) :retry-declined-payment))))
    (testing "a bthread that finished because of the event counts as changed"
      (is (contains? (:changed position) :customer))))
  (testing "siblings are the other options at a step"
    (let [{:keys [steps]} (at @orders ["order/placed" ":amount 100"])]
      (is (= 3 (count (:options (peek steps))))))))

(deftest locate-marks-the-position
  (is (= #{:finished} (kinds (at @orders ["order/placed" ":amount 100" "shipped" "completed"]))))
  (let [stuck-hot (at @orders ["order/placed" ":amount 50"])]
    (is (= #{:unfulfilled} (kinds stuck-hot)))
    (is (= :stopped (:reason (first (:banners stuck-hot)))))
    (is (= [:ship-when-paid] (:bthreads (first (:banners stuck-hot))))))
  (testing "a cold dead end is marked stuck when deadlock checking is on"
    (let [cold-stuck (program/build
                      {:id :cold-stuck
                       :name "Cold stuck"
                       :description ""
                       :make-config (fn [] {:bthreads {:a (b/scenario [{:request #{:step}}])}})})]
      (is (= #{:stuck} (kinds (at cold-stuck [":step"]))))))
  (let [position (at @orders ["order/placed" "declined" "retry"])]
    (is (= #{:revisit} (kinds position)))
    (is (= 1 (:seen-at (first (:banners position))))))
  (let [position (at @accounts ["initial-deposit-paid" "account-opened" "invariant-violated"])]
    (is (contains? (kinds position) :violation))
    (is (= [:bank/account-opening-requires-ofac-screening]
           (:reported-by (first (:banners position))))))
  (testing "a dead end is not called stuck when deadlock checking is off"
    (is (= #{:nothing}
           (disj (kinds (at @accounts ["application-submitted" "initial-deposit-paid"
                                       "ofac-screening" "request-cip"
                                       "account-opened" "invariant-violated"]))
                 :violation))))
  (testing "the edge of what was explored is not called stuck"
    (is (= #{:edge} (kinds (at @tickets [":number 1" ":number 2" ":number 3"
                                         "escalated" ":number 4"]))))))

(deftest locate-stops-at-a-step-the-program-cannot-take
  (let [good (trace @orders ["order/placed" ":amount 100"])
        position (position/locate @orders (conj good "deadbeef" "cafebabe"))]
    (is (:stale? position))
    (is (= good (:trace position)))
    (is (contains? (kinds position) :notice))))

;; ---------------------------------------------------------------------------
;; Pages

(defn- make-handler
  ([] (make-handler demo/catalogue))
  ([catalogue] (explorer/make-handler {:catalogue catalogue :!programs (atom {})})))

(defn- GET
  ([handler uri] (GET handler uri nil))
  ([handler uri query] (handler {:request-method :get :uri uri :query-string query})))

(deftest catalogue-page
  (let [{:keys [status body]} (GET (make-handler) "/")]
    (is (= 200 status))
    (is (str/includes? body "Account opening"))
    (is (str/includes? body "A customer places an order and pays."))
    (is (str/includes? body "href=\"/p/order-fulfilment\"")))
  (is (str/includes? (:body (GET (make-handler []) "/"))
                     "There are no programs to explore.")))

(deftest program-page
  (let [handler (make-handler)
        fps (trace @orders ["order/placed" ":amount 100"])
        {:keys [status body]} (GET handler (page/href "order-fulfilment" fps nil))]
    (is (= 200 status))
    (testing "the trace, with a link back to each step and to each sibling"
      (is (str/includes? body (str "href=\"/p/order-fulfilment/" (first fps) "\"")))
      (is (str/includes? body "2 alternatives"))
      (is (str/includes? body "instead: ")))
    (testing "the next choice links one step further"
      (let [[next-edge] (:choices (position/locate @orders fps))]
        (is (str/includes? body (str "href=\""
                                     (page/href "order-fulfilment"
                                                (conj fps (:fingerprint next-edge)) nil)
                                     "\"")))))
    (testing "bthreads are hidden until asked for"
      (is (not (str/includes? body "class=\"drawer\"")))))
  (testing "the bthread view stays open as the user moves"
    (let [body (:body (GET (make-handler) "/p/order-fulfilment" "bthreads=1"))]
      (is (str/includes? body "class=\"drawer\""))
      (is (str/includes? body "?bthreads=1"))
      (is (str/includes? body "(defn make-customer-bthread"))))
  (testing "a bthread with nothing further to do is shown as finished"
    (let [fps (trace @orders ["order/placed"])
          body (:body (GET (make-handler) (page/href "order-fulfilment" fps nil) "bthreads=1"))]
      (is (re-find #":customer</div><div class=\"bt-sum\">.*?finished" body)))))

(deftest links-that-no-longer-fit
  (let [handler (make-handler)]
    (let [{:keys [status body]} (GET handler "/p/loan-approval")]
      (is (= 404 status))
      (is (str/includes? body "The program \"loan-approval\" is not available"))
      (is (str/includes? body "Account opening")))
    (let [{:keys [status body]} (GET handler "/p/order-fulfilment/deadbeef")]
      (is (= 200 status))
      (is (str/includes? body "This link no longer matches the program")))))

(deftest reload-rebuilds-the-program
  (let [!builds (atom 0)
        handler (make-handler [{:id "counted"
                                :name "Counted"
                                :description ""
                                :make-config (fn []
                                               (swap! !builds inc)
                                               {:bthreads {:a (b/scenario [{:request #{:a}}])}})}])]
    (GET handler "/p/counted")
    (GET handler "/p/counted")
    (is (= 1 @!builds) "explored once and kept")
    (let [response (handler {:request-method :post
                             :uri "/p/counted/reload"
                             :headers {"content-type" "application/x-www-form-urlencoded"}
                             :body (java.io.ByteArrayInputStream. (.getBytes "trace=abc.def&bthreads=1"))})]
      (is (= 303 (:status response)))
      (is (= "/p/counted/abc.def?bthreads=1" (get-in response [:headers "location"]))))
    (GET handler "/p/counted")
    (is (= 2 @!builds))))

(deftest locate-reports-blocked-requests
  (testing "account opening shows both compliance blockers on :initial-deposit-requested"
    (let [blocked (:blocked (at @accounts []))]
      (is (= 1 (count blocked)))
      (is (= {:event :initial-deposit-requested
              :type :initial-deposit-requested
              :requested-by [:bank/request-initial-deposit]
              :blocked-by [{:bthread :bank/block-deposit-until-cip-verified
                            :wait-on [:cip-verified]
                            :request []}
                           {:bthread :bank/block-opening-until-ofac-cleared
                            :wait-on [:ofac-clear]
                            :request []}]}
             (first blocked)))))

  (testing "order fulfilment explains the partial-payment deadlock and clears on full payment"
    (is (empty? (:blocked (at @orders []))))
    (is (empty? (:blocked (at @orders ["order/placed" ":amount 100"]))))
    (let [[held :as blocked] (:blocked (at @orders ["order/placed" ":amount 50"]))]
      (is (= 1 (count blocked)))
      (is (= :order/shipped (:type held)))
      (is (= "DHL" (get-in held [:event :shipment :carrier])))
      (is (= [:ship-when-paid] (:requested-by held)))
      (is (= [{:bthread :hold-part-paid-orders
               :wait-on []
               :request []}]
             (:blocked-by held)))))

  (testing "a two-lock gate unlocks step by step until the request becomes a choice"
    (let [gate (program/build
                {:id :gate
                 :name "Gate"
                 :description ""
                 :make-config
                 (fn []
                   {:bthreads
                    {:ask (b/scenario [{:request #{:deposit}}])
                     :lock-a (b/scenario [{:block #{:deposit} :wait-on #{:a-ok}}])
                     :lock-b (b/scenario [{:block #{:deposit} :wait-on #{:b-ok}}])
                     :quiet-lock (b/scenario [{:block #{:never-requested} :wait-on #{:never}}])}
                    :environment-bthreads
                    {:env-a (b/scenario [{:request #{:a-ok}}])
                     :env-b (b/scenario [{:request #{:b-ok}}])}})})]
      (is (= [:lock-a :lock-b]
             (map :bthread (:blocked-by (first (:blocked (at gate [])))))
             ) "quiet blocks on unrequested events are omitted")
      (is (= [:lock-b]
             (map :bthread (:blocked-by (first (:blocked (at gate [":a-ok"])))))))
      (let [unlocked (at gate [":a-ok" ":b-ok"])]
        (is (empty? (:blocked unlocked)))
        (is (= [:deposit] (map :type (:choices unlocked)))))))

  (testing "same type with different data stays separate, map blocks match by type, and terminal clears held-back"
    (let [prog (program/build
                {:id :edge-cases
                 :name "Edge cases"
                 :description ""
                 :make-config
                 (fn []
                   {:bthreads
                    {:req-1 (b/scenario [{:request #{{:type :pay :amount 10}}}])
                     :req-2 (b/scenario [{:request #{{:type :pay :amount 20}}}])
                     :req-1-dup (b/scenario [{:request #{{:type :pay :amount 10}}}])
                     :blocker (b/scenario [{:block #{{:type :pay :amount 999}}
                                            :request #{{:type :done :terminal true}}}])}})})
          start (at prog [])]
      (is (= 2 (count (:blocked start))))
      (is (= [{:event {:type :pay :amount 10}
               :type :pay
               :requested-by [:req-1 :req-1-dup]
               :blocked-by [{:bthread :blocker
                             :wait-on []
                             :request [{:type :done :terminal true}]}]}
              {:event {:type :pay :amount 20}
               :type :pay
               :requested-by [:req-2]
               :blocked-by [{:bthread :blocker
                             :wait-on []
                             :request [{:type :done :terminal true}]}]}]
             (:blocked start)))
      (is (empty? (:blocked (at prog [":done"])))
          "nothing is held back once a terminal event ends the program"))))

(deftest locate-reports-deferred-requests
  (testing "unordered demo programs have no priority-deferred requests, including at truncated edges"
    (is (empty? (:deferred (at @orders []))))
    (is (empty? (:deferred (at @orders ["order/placed" ":amount 50"]))))
    (is (empty? (:deferred (at @accounts []))))
    (is (empty? (:deferred (at @tickets [":number 1" ":number 2" ":number 3"
                                         "escalated" ":number 4"])))))

  (testing "higher-priority bids defer lower-priority unblocked requests behind the winner"
    (let [prog (program/build
                {:id :alerts
                 :name "Alerts"
                 :description ""
                 :make-config
                 (fn []
                   {:bthreads
                    {:urgent-push (b/scenario [{:priority 10 :request #{:notify/push}}])
                     :email-digest (b/scenario [{:request #{:notify/email}}])
                     :blocked-low (b/scenario [{:request #{:notify/sms}}])
                     :block-sms (b/scenario [{:block #{:notify/sms} :wait-on #{:sms-ok}}])}})})
          start (at prog [])]
      (is (= [:notify/push] (map :type (:choices start))))
      (is (= [:notify/sms] (map :type (:blocked start)))
          "a request that is both blocked and lower priority is reported as blocked, not deferred")
      (is (= [{:event :notify/email
               :type :notify/email
               :requested-by [:email-digest]
               :deferred-by {:bthreads [:urgent-push]
                             :same-bthread-events []}}]
             (:deferred start)))
      (let [after-push (at prog [":notify/push"])]
        (is (= [:notify/email] (map :type (:choices after-push))))
        (is (empty? (:deferred after-push))))))

  (testing "ordered request vector inside one bthread defers lower-priority requests behind the same bthread's choice"
    (let [prog (program/build
                {:id :fallback
                 :name "Fallback"
                 :description ""
                 :make-config
                 (fn []
                   {:bthreads
                    {:charge (b/scenario [{:request [:charge/primary :charge/backup]}])
                     :audit (b/scenario [{:request #{:audit/ping}}])}})})
          start (at prog [])]
      (is (= [:audit/ping :charge/primary] (sort (map :type (:choices start)))))
      (is (empty? (:blocked start)))
      (is (= [{:event :charge/backup
               :type :charge/backup
               :requested-by [:charge]
               :deferred-by {:bthreads []
                             :same-bthread-events [:charge/primary]}}]
             (:deferred start))
          "a tied-priority peer bthread is not blamed for intra-bthread request ordering")))

  (testing "a reused-bthread-instance error state does not misreport active requests as deferred"
    (let [child (b/scenario [{:request #{:child/step}}])
          prog (program/build
                {:id :bad-spawn
                 :name "Bad spawn"
                 :description ""
                 :make-config
                 (fn []
                   {:bthreads
                    {:spawner-1 (b/scenario [{:request #{:other}
                                              :bthreads {:c1 child :c2 child}}])}})})
          start (at prog [])]
      (is (= [:pavlov/reused-bthread-instance]
             (map :type (:choices start))))
      (is (empty? (:deferred start))))))

(deftest held-back-panel-on-program-page
  (let [handler (make-handler)]
    (testing "shown with empty state when nothing is blocked"
      (let [{:keys [status body]} (GET handler "/p/order-fulfilment")]
        (is (= 200 status))
        (is (str/includes? body "What is being held back"))
        (is (str/includes? body "Nothing is being held back."))))
    (testing "shows multiple blockers and what each waits for"
      (let [{:keys [status body]} (GET handler "/p/account-opening")]
        (is (= 200 status))
        (is (str/includes? body "What is being held back · 1"))
        (is (str/includes? body ":initial-deposit-requested"))
        (is (str/includes? body "blocked by 2"))
        (is (str/includes? body "block-deposit-until-cip-verified"))
        (is (str/includes? body "waiting for "))
        (is (str/includes? body ":cip-verified"))
        (is (str/includes? body ":ofac-clear"))))
    (testing "shows permanent holds on a stuck position"
      (let [fps (trace @orders ["order/placed" ":amount 50"])
            {:keys [status body]} (GET handler (page/href "order-fulfilment" fps nil))]
        (is (= 200 status))
        (is (str/includes? body "What is being held back · 1"))
        (is (str/includes? body ":order/shipped"))
        (is (str/includes? body "blocked by 1"))
        (is (str/includes? body ":hold-part-paid-orders"))
        (is (str/includes? body "waiting for nothing")))))
  (testing "shows priority-deferred requests alongside blocked requests"
    (let [handler (make-handler
                   [{:id :prioritized
                     :name "Prioritized"
                     :description ""
                     :make-config
                     (fn []
                       {:bthreads
                        {:urgent-push (b/scenario [{:priority 10
                                                    :request [:notify/push :notify/push-fallback]}])
                         :email-digest (b/scenario [{:request #{:notify/email}}])
                         :blocked-sms (b/scenario [{:request #{:notify/sms}}])
                         :no-sms (b/scenario [{:block #{:notify/sms} :wait-on #{:sms-ok}}])}})}])
          {:keys [status body]} (GET handler "/p/prioritized")]
      (is (= 200 status))
      (is (str/includes? body "What is being held back · 3"))
      (is (str/includes? body "blocked by 1"))
      (is (str/includes? body "deferred by priority"))
      (is (str/includes? body ":notify/push-fallback"))
      (is (str/includes? body "waiting behind higher-priority request"))
      (is (str/includes? body ":notify/email"))
      (is (str/includes? body "waiting behind"))
      (is (str/includes? body "unblocked, lower priority")))))

(deftest locate-reports-open-promises
  (testing "order fulfilment opens a promise on payment and clears it on shipment"
    (is (empty? (:promises (at @orders []))))
    (is (empty? (:promises (at @orders ["order/placed"]))))
    (let [paid (at @orders ["order/placed" ":amount 100"])]
      (is (= [:ship-when-paid] (map :bthread (:promises paid))))
      (is (empty? (:banners paid))))
    (let [shipped (at @orders ["order/placed" ":amount 100" "shipped"])]
      (is (empty? (:promises shipped)))))

  (testing "premature finish flags an unfulfilled promise, while cooling on terminal finishes cleanly"
    (let [refund-bug (program/build
                      {:id :refund-bug
                       :name "Refund bug"
                       :description ""
                       :make-config
                       (fn []
                         {:bthreads
                          {:close (b/scenario [{:request #{:order/cancelled}}
                                               {:request #{{:type :cancellation/completed
                                                            :terminal true}}}])
                           :refund-sla (b/scenario [{:wait-on #{:order/cancelled}}
                                                    {:wait-on #{:refund/issued}
                                                     :hot true}])}})})
          ended (at refund-bug [":order/cancelled" ":cancellation/completed"])
          [b :as banners] (:banners ended)]
      (is (= 1 (count banners)))
      (is (= :unfulfilled (:kind b)))
      (is (= :finished (:reason b)))
      (is (= [:refund-sla] (:bthreads b)))
      (is (= [{:bthread :refund-sla :wait-on [:refund/issued] :request []}]
             (:promises ended))))
    (let [clean-exit (program/build
                      {:id :clean-exit
                       :name "Clean exit"
                       :description ""
                       :make-config
                       (fn []
                         {:bthreads
                          {:finisher (b/scenario [{:request #{:start}}
                                                  {:request #{{:type :done :terminal true}}
                                                   :hot true}])}})})]
      (is (= [:finisher] (map :bthread (:promises (at clean-exit [":start"])))))
      (let [ended (at clean-exit [":start" ":done"])]
        (is (empty? (:promises ended)))
        (is (= #{:finished} (kinds ended))))))

  (testing "open system (:check-deadlock? false) still flags stopping while hot, but stays quiet when cold"
    (let [open-sys (program/build
                    {:id :open-sys
                     :name "Open system"
                     :description ""
                     :make-config
                     (fn []
                       {:bthreads
                        {:resolve-funded (b/scenario [{:wait-on #{:deposit/paid}}
                                                      {:wait-on #{:account/opened :deposit/refunded}
                                                       :hot true}])}
                        :environment-bthreads
                        {:applicant (b/scenario [{:request #{:application/withdrawn :deposit/paid}}])}
                        :check-deadlock? false})})]
      (is (= #{:nothing} (kinds (at open-sys [":application/withdrawn"]))))
      (let [hot-stop (at open-sys [":deposit/paid"])
            [b] (:banners hot-stop)]
        (is (= :unfulfilled (:kind b)))
        (is (= :stopped (:reason b)))
        (is (= "The program stopped with an unfulfilled promise" (:title b)))
        (is (= [:resolve-funded] (:bthreads b))))))

  (testing "hot treadmill loop flags an unfulfilled cycle, while a loop passing through cold is a normal revisit"
    (let [hot-loop (program/build
                    {:id :hot-loop
                     :name "Hot loop"
                     :description ""
                     :make-config
                     (fn []
                       {:bthreads
                        {:starter (b/scenario [{:request #{:paid}}])
                         :poller (b/step
                                  (fn [s ev]
                                    (case (or s :idle)
                                      :idle (if (= :paid ev)
                                              [:poll {:request #{:poll} :hot true}]
                                              [:idle {:wait-on #{:paid}}])
                                      :poll [:backordered {:request #{:backordered} :hot true}]
                                      :backordered [:poll {:request #{:poll} :hot true}])))}})})
          looped (at hot-loop [":paid" ":poll" ":backordered"])
          [b] (:banners looped)]
      (is (= :unfulfilled (:kind b)))
      (is (= :cycle (:reason b)))
      (is (= 1 (:seen-at b)))
      (is (= [:poller] (:bthreads b))))
    (let [cold-broken (program/build
                       {:id :cold-broken
                        :name "Cold broken"
                        :description ""
                        :make-config
                        (fn []
                          {:bthreads
                           {:starter (b/scenario [{:request #{:setup}}])
                            :looper (b/step
                                     (fn [s ev]
                                       (case (or s :idle)
                                         :idle (if (= :setup ev)
                                                 [:hot {:request #{:ping} :hot true}]
                                                 [:idle {:wait-on #{:setup}}])
                                         :hot [:cold {:request #{:pong}}]
                                         :cold [:hot {:request #{:ping} :hot true}])))}})})
          looped (at cold-broken [":setup" ":ping" ":pong"])]
      (is (= #{:revisit} (kinds looped)))
      (is (= [:looper] (map :bthread (:promises looped))))))

  (testing "a truncated frontier while hot is marked as edge, not unfulfilled"
    (let [endless-hot (program/build
                       {:id :endless-hot
                        :name "Endless hot"
                        :description ""
                        :make-config
                        (fn []
                          {:bthreads
                           {:ticker (b/step (fn [s _] [(inc (or s 0))
                                                       {:request #{{:type :tick :n (inc (or s 0))}}
                                                        :hot true}]))}
                           :max-nodes 3})})]
      (is (= #{:edge} (kinds (at endless-hot [":n 1" ":n 2"])))))))

(deftest open-promises-panel-on-program-page
  (let [handler (make-handler)]
    (testing "shown with empty state when cold"
      (let [{:keys [status body]} (GET handler "/p/order-fulfilment")]
        (is (= 200 status))
        (is (str/includes? body "Open promises"))
        (is (str/includes? body "No open promises."))))
    (testing "shows active hot promise and drawer hot badge after full payment"
      (let [fps (trace @orders ["order/placed" ":amount 100"])
            {:keys [status body]} (GET handler (page/href "order-fulfilment" fps nil) "bthreads=1")]
        (is (= 200 status))
        (is (str/includes? body "Open promises · 1"))
        (is (str/includes? body ":ship-when-paid"))
        (is (str/includes? body "pill hot\">hot</span>"))))
    (testing "shows unfulfilled promise banner and broken promise card on partial-payment deadlock"
      (let [fps (trace @orders ["order/placed" ":amount 50"])
            {:keys [status body]} (GET handler (page/href "order-fulfilment" fps nil))]
        (is (= 200 status))
        (is (str/includes? body "The program is stuck with an unfulfilled promise"))
        (is (str/includes? body "still had an open promise"))
        (is (str/includes? body "unfulfilled</span>")))))
  (testing "a pure {:hot true} bthread is not shown as finished in the Bthreads drawer"
    (let [handler (make-handler
                   [{:id :pure-hot
                     :name "Pure hot"
                     :description ""
                     :make-config (fn [] {:bthreads {:obligation (b/scenario [{:hot true}])}})}])
          {:keys [status body]} (GET handler "/p/pure-hot" "bthreads=1")]
      (is (= 200 status))
      (is (str/includes? body "pill hot\">hot</span>"))
      (is (not (str/includes? body "pill done\">finished</span>"))))))

(deftest wayfinding-radar-badges
  (testing "order fulfilment distinguishes clean paths, traps, and recoverable detours"
    (let [choices (:choices (at @orders ["order/placed"]))
          badges-for (fn [substr]
                       (mapv :kind
                             (wayfinding/radar-badges
                              @orders
                              (first (filter #(str/includes? (pr-str (:event %)) substr) choices)))))]
      (is (= [:finish] (badges-for ":amount 100")))
      (is (= [:promise :no-finish] (badges-for ":amount 50")))
      (is (= [:finish :promise] (badges-for "declined")))))

  (testing "account opening flags safety violations without false no-finish warnings"
    (let [[deposit-edge] (filter #(= :initial-deposit-paid (:type %))
                                 (:choices (at @accounts [])))
          badges (mapv :kind (wayfinding/radar-badges @accounts deposit-edge))]
      (is (= [:violation] badges))))

  (testing "truncated ticket queue badges exploration limit rather than stuck or promise"
    (let [[open-edge] (:choices (at @tickets []))]
      (is (= [:edge] (mapv :kind (wayfinding/radar-badges @tickets open-edge)))))))

(deftest wayfinding-destinations
  (testing "account opening surfaces the hidden OFAC safety violation with its shortest 3-step witness"
    (let [{:keys [findings]} (wayfinding/destinations @accounts (at @accounts []))
          [viol] findings
          landed (position/locate @accounts (:trace viol))]
      (is (= 1 (count findings)))
      (is (= :violation (:kind viol)))
      (is (= 3 (:steps viol)))
      (is (= :here (:scope viol)))
      (is (contains? (kinds landed) :violation))))

  (testing "order fulfilment jumps from current position when reachable and falls back to start when trapped"
    (let [after-placed (at @orders ["order/placed"])
          {:keys [findings endings]} (wayfinding/destinations @orders after-placed)
          [ending] endings
          [finding] findings]
      (is (= :here (:scope ending)))
      (is (= 3 (:steps ending)))
      (is (= (:trace after-placed) (subvec (:trace ending) 0 1)))
      (is (= #{:finished} (kinds (position/locate @orders (:trace ending)))))
      (is (= :unfulfilled (:kind finding)))
      (is (= :here (:scope finding)))
      (is (= 1 (:steps finding))))
    (let [trapped (at @orders ["order/placed" ":amount 50"])
          {:keys [findings endings]} (wayfinding/destinations @orders trapped)
          [ending] endings
          [finding] findings]
      (is (:here? finding) "already at the unfulfilled-promise state")
      (is (= :start (:scope ending)) "clean ending falls back to start once trapped")
      (is (= 4 (:steps ending)))
      (is (= #{:finished} (kinds (position/locate @orders (:trace ending)))))))

  (testing "truncated program omits false stuck/promise findings but still jumps directly to deep events"
    (let [{:keys [findings events]} (wayfinding/destinations @tickets (at @tickets []))
          escalated (first (filter #(= ":ticket/escalated" (:label %)) events))
          landed (position/locate @tickets (:trace escalated))]
      (is (empty? findings))
      (is (= 4 (:steps escalated)))
      (is (= :ticket/escalated (:type (:edge (peek (:steps landed))))))))

  (testing "hot cycle and cold deadlock each produce exact witness traces that trigger their banners"
    (let [hot-loop (program/build
                    {:id :hot-loop
                     :name "Hot loop"
                     :description ""
                     :make-config
                     (fn []
                       {:bthreads
                        {:starter (b/scenario [{:request #{:paid}}])
                         :poller (b/step
                                  (fn [s ev]
                                    (case (or s :idle)
                                      :idle (if (= :paid ev)
                                              [:poll {:request #{:poll} :hot true}]
                                              [:idle {:wait-on #{:paid}}])
                                      :poll [:backordered {:request #{:backordered} :hot true}]
                                      :backordered [:poll {:request #{:poll} :hot true}])))}})})
          {:keys [findings]} (wayfinding/destinations hot-loop (at hot-loop []))
          [cycle-dest] findings
          landed (position/locate hot-loop (:trace cycle-dest))]
      (is (= :unfulfilled (:kind cycle-dest)))
      (is (= :cycle (:reason (first (:banners landed))))))
    (let [cold-stuck (program/build
                      {:id :cold-stuck
                       :name "Cold stuck"
                       :description ""
                       :make-config (fn [] {:bthreads {:a (b/scenario [{:request #{:step}}])}})})
          {:keys [findings]} (wayfinding/destinations cold-stuck (at cold-stuck []))
          [stuck-dest] findings]
      (is (= :stuck (:kind stuck-dest)))
      (is (= #{:stuck} (kinds (position/locate cold-stuck (:trace stuck-dest))))))))

(deftest radar-and-jump-to-on-program-page
  (let [handler (make-handler)
        fps (trace @orders ["order/placed"])]
    (testing "radar is off by default and shows outcome badges when ?radar=1"
      (let [off-body (:body (GET handler (page/href "order-fulfilment" fps nil)))
            on-body (:body (GET handler (page/href "order-fulfilment" fps nil) "radar=1"))]
        (is (not (str/includes? off-body "radar-row")))
        (is (str/includes? on-body "radar-row"))
        (is (str/includes? on-body "radar on"))
        (is (str/includes? on-body "can finish"))
        (is (str/includes? on-body "can break promise"))
        (is (str/includes? on-body "no path to finish"))))
    (testing "radar composes with bthreads and survives reload"
      (let [both-body (:body (GET handler (page/href "order-fulfilment" fps nil) "bthreads=1&radar=1"))]
        (is (str/includes? both-body "class=\"drawer\""))
        (is (str/includes? both-body "radar-row"))
        (is (str/includes? both-body "?bthreads=1&amp;radar=1"))
        (is (str/includes? both-body (str (page/href "order-fulfilment" fps {:radar? true}) "\">Close</a>"))))
      (let [response (handler {:request-method :post
                               :uri "/p/order-fulfilment/reload"
                               :headers {"content-type" "application/x-www-form-urlencoded"}
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes "trace=aa04e4e1&bthreads=1&radar=1"))})]
        (is (= 303 (:status response)))
        (is (= "/p/order-fulfilment/aa04e4e1?bthreads=1&radar=1"
               (get-in response [:headers "location"])))))
    (testing "Jump to dialog lists findings, clean endings, and events with a topbar finding badge"
      (let [body (:body (GET handler (page/href "order-fulfilment" fps nil)))]
        (is (str/includes? body "data-dialog=\"jump-dialog\""))
        (is (str/includes? body "class=\"jump-badge\">1</span>"))
        (is (str/includes? body "id=\"jump-dialog\""))
        (is (str/includes? body "Clean endings · 1"))
        (is (str/includes? body "+3 steps from here"))
        (is (str/includes? body "+1 step from here"))))))

(deftest whatif-rule-muting
  (testing "muting :hold-part-paid-orders genuinely resolves the partial-payment finding while :ship-when-paid stays active"
    (let [variant (program/build (entry :order-fulfilment) #{:hold-part-paid-orders})
          pos (at variant ["order/placed" ":amount 50"])
          dests (wayfinding/destinations variant pos)
          delta (whatif/compare-to-baseline @orders variant dests)]
      (is (= [:order/shipped] (map :type (:choices pos)))
          "underpaid order can now ship once hold rule is muted")
      (is (empty? (:new-findings delta)))
      (is (= 1 (count (:resolved-findings delta))))
      (is (empty? (:unchecked-findings delta)))))

  (testing "muting the reporting bthread itself (:ship-when-paid) marks the finding unchecked rather than resolved"
    (let [variant (program/build (entry :order-fulfilment) #{:ship-when-paid})
          dests (wayfinding/destinations variant (at variant []))
          delta (whatif/compare-to-baseline @orders variant dests)]
      (is (empty? (:resolved-findings delta)))
      (is (= 1 (count (:unchecked-findings delta))))
      (is (= [":order/completed"] (:lost-endings delta)))
      (is (= [":order/completed" ":order/shipped"] (:lost-events delta)))))

  (testing "muting :retry-declined-payment introduces a new deadlock finding with a live witness trace"
    (let [variant (program/build (entry :order-fulfilment) #{:retry-declined-payment})
          dests (wayfinding/destinations variant (at variant []))
          delta (whatif/compare-to-baseline @orders variant dests)
          [new-f] (:new-findings delta)]
      (is (= 1 (count (:new-findings delta))))
      (is (= :stuck (:kind new-f)))
      (is (= #{:stuck} (kinds (position/locate variant (:trace new-f)))))
      (is (= [":payment/retry-requested"] (:lost-events delta)))))

  (testing "account opening: muting both compliance locks unlocks :initial-deposit-requested; muting safety check marks violation unchecked"
    (let [unlocked (program/build (entry :account-opening)
                                  #{:bank/block-deposit-until-cip-verified
                                    :bank/block-opening-until-ofac-cleared})
          delta-unlock (whatif/compare-to-baseline @accounts unlocked
                                                   (wayfinding/destinations unlocked (at unlocked [])))]
      (is (= [":initial-deposit-requested"] (map :label (:gained-events delta-unlock))))
      (is (contains? (set (map :type (:choices (at unlocked [])))) :initial-deposit-requested)))
    (let [no-pay (program/build (entry :account-opening) #{:bank/pay-deposit})
          delta-pay (whatif/compare-to-baseline @accounts no-pay
                                                (wayfinding/destinations no-pay (at no-pay [])))]
      (is (= 1 (count (:resolved-findings delta-pay))))
      (is (empty? (:unchecked-findings delta-pay))))
    (let [no-safety (program/build (entry :account-opening)
                                   #{:bank/account-opening-requires-ofac-screening})
          delta-safety (whatif/compare-to-baseline @accounts no-safety
                                                   (wayfinding/destinations no-safety (at no-safety [])))]
      (is (empty? (:resolved-findings delta-safety)))
      (is (= 1 (count (:unchecked-findings delta-safety))))))

  (testing "muting works on legacy vector bthreads as well as maps"
    (let [entry* {:id :ordered
                  :name "Ordered"
                  :description ""
                  :make-config (fn [] {:bthreads [[:first-bt (b/scenario [{:request #{:a}}])]
                                                  [:second-bt (b/scenario [{:request #{:b}}])]]})}
          variant (program/build entry* #{:first-bt})]
      (is (= [:b] (map :type (:choices (at variant []))))))))

(deftest whatif-on-program-page
  (let [handler (make-handler)]
    (testing "Bthreads drawer renders Mute/Unmute links and What-If banner summarizes baseline delta"
      (let [fps (trace @orders ["order/placed" ":amount 50"])
            {:keys [status body]} (GET handler
                                       (page/href "order-fulfilment" fps nil)
                                       "bthreads=1&mute=hold-part-paid-orders")]
        (is (= 200 status))
        (is (str/includes? body "What-If mode · 1 muted"))
        (is (str/includes? body "Restore all"))
        (is (str/includes? body "no longer occurs"))
        (is (str/includes? body ":order/shipped"))
        (is (str/includes? body "Unmute"))
        (is (str/includes? body "pill muted-bt\">muted</span>"))
        (is (str/includes? body "class=\"mute-badge\">1</span>"))))
    (testing "muting a reporter displays 'not checked' instead of 'no longer occurs'"
      (let [{:keys [status body]} (GET handler "/p/order-fulfilment" "mute=ship-when-paid")]
        (is (= 200 status))
        (is (str/includes? body "not checked"))
        (is (not (str/includes? body "no longer occurs")))))
    (testing "qualified keyword mute tokens round-trip through query string and unknown tokens are ignored"
      (let [{:keys [status body]} (GET handler "/p/account-opening"
                                       "mute=bank%2Fblock-deposit-until-cip-verified&mute=bank%2Fblock-opening-until-ofac-cleared&mute=does-not-exist")]
        (is (= 200 status))
        (is (str/includes? body "What-If mode · 2 muted"))
        (is (str/includes? body "newly reachable"))
        (is (str/includes? body ":initial-deposit-requested"))))
    (testing "reload preserves mute params and clears cached variants"
      (let [!builds (atom 0)
            h (make-handler [{:id "counted"
                              :name "Counted"
                              :description ""
                              :make-config (fn []
                                             (swap! !builds inc)
                                             {:bthreads {:a (b/scenario [{:request #{:a}}])
                                                         :b (b/scenario [{:request #{:b}}])}})}])]
        (GET h "/p/counted" "mute=a")
        (GET h "/p/counted" "mute=a")
        (is (= 2 @!builds) "baseline + one cached muted variant")
        (let [resp (h {:request-method :post
                       :uri "/p/counted/reload"
                       :headers {"content-type" "application/x-www-form-urlencoded"}
                       :body (java.io.ByteArrayInputStream.
                              (.getBytes "trace=&bthreads=1&radar=1&mute=a"))})]
          (is (= 303 (:status resp)))
          (is (= "/p/counted?bthreads=1&radar=1&mute=a"
                 (get-in resp [:headers "location"]))))
        (GET h "/p/counted" "mute=a")
        (is (= 4 @!builds) "reload cleared both baseline and cached variant")))))

(deftest phase-1-showcase-demos
  (testing "Wire transfer approvals: unlocks 2->1->0 blocks cleanly and breaks dual-approval safety when a guardrail is muted"
    (let [wires (program/build (entry :wire-transfer-approvals))
          start (at wires [])
          dests (wayfinding/destinations wires start)]
      (is (empty? (:findings dests)) "passing baseline has zero findings")
      (is (= 2 (count (:blocked-by (first (:blocked start))))))
      (is (= 1 (count (:blocked-by (first (:blocked (at wires ["manager/approved"])))))))
      (let [unlocked (at wires ["manager/approved" "compliance/approved"])]
        (is (empty? (:blocked unlocked)))
        (is (= [:wire/released] (map :type (:choices unlocked)))))
      (is (= #{:finished}
             (kinds (at wires ["manager/approved" "compliance/approved" "wire/released" "wire/completed"]))))
      (let [muted (program/build (entry :wire-transfer-approvals) #{:require-compliance-approval})
            muted-dests (wayfinding/destinations muted (at muted []))
            delta (whatif/compare-to-baseline wires muted muted-dests)
            [new-v] (:new-findings delta)]
        (is (= 1 (count (:new-findings delta))))
        (is (empty? (:gained-endings delta)) "a terminal safety violation is not a clean ending")
        (is (= :violation (:kind new-v)))
        (is (= ":wire/released-without-dual-approval" (:label new-v)))
        (is (= #{:violation} (kinds (position/locate muted (:trace new-v))))
            "a terminal safety violation shows only the violation banner, not a green finished banner"))))

  (testing "Order cancellation & refunds: shows premature finish, hot retry loop, and clean finish with Radar & Jump to"
    (let [cancels (program/build (entry :order-cancellation))
          after-cancel (at cancels ["order/cancelled"])
          {:keys [findings endings]} (wayfinding/destinations cancels after-cancel)
          badges-for (fn [ev-type]
                       (mapv :kind
                             (wayfinding/radar-badges
                              cancels
                              (first (filter #(= ev-type (:type %)) (:choices after-cancel))))))]
      (is (= [:refund-sla] (map :bthread (:promises after-cancel))))
      (is (= [:finish] (badges-for :refund/issued)))
      (is (= [:promise :no-finish] (badges-for :cancellation/completed)))
      (is (= [:finish :promise] (badges-for :refund/gateway-timeout)))
      (is (= 2 (count findings)))
      (is (= 1 (count endings)))
      (let [reasons (set (map #(-> (position/locate cancels (:trace %)) :banners first :reason)
                              findings))]
        (is (= #{:finished :cycle} reasons)))))

  (testing "Incident alerts: shows blocked + bthread-deferred + intra-bthread-deferred together and completes cleanly"
    (let [alerts (program/build (entry :incident-alerts))
          start (at alerts [])]
      (is (= [:alert/page-oncall] (map :type (:choices start))))
      (is (= [:alert/send-sms] (map :type (:blocked start))))
      (is (= [:alert/email-digest :alert/page-backup] (map :type (:deferred start))))
      (is (= #{:finished}
             (kinds (at alerts ["page-oncall" "email-digest" "quiet-hours/ended" "send-sms" "acknowledged"])))))))

(deftest a-program-that-cannot-be-built
  (let [handler (make-handler [{:id "broken" :name "Broken" :description ""
                                :make-config (fn [] (throw (ex-info "no such rule" {})))}])
        {:keys [status body]} (GET handler "/p/broken")]
    (is (= 500 status))
    (is (str/includes? body "This program could not be loaded"))
    (is (str/includes? body "no such rule"))))

(deftest program-assembly-validation-and-safety-priority
  (testing "duplicate bthread names across categories fail fast"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Duplicate bthread names"
         (program/build
          {:id :dup
           :make-config (fn []
                          {:bthreads {:shared (b/bids [{:request #{:a}}])}
                           :environment-bthreads {:shared (b/bids [{:request #{:b}}])}})}))))
  (testing "safety bthreads preempt high-priority domain bthreads at ##Inf"
    (let [built (program/build
                 {:id :safety-preempts
                  :make-config
                  (fn []
                    {:bthreads {:urgent (b/bids [{:request #{:work} :priority 100}])}
                     :safety-bthreads
                     {:no-work (b/bids [{:request #{{:type :bad
                                                     :invariant-violated true}}}])}})})
          root-choices (get-in built [:out (:root built)])]
      (is (= [:bad] (mapv :type root-choices)))
      (is (= 100 (get-in built [:nodes (:root built) :urgent :priority])))
      (is (= ##Inf (get-in built [:nodes (:root built) :no-work :priority]))))))

(deftest bthread-drawer-shows-non-default-priorities
  (let [catalogue
        [{:id :prioritized
          :name "Prioritized"
          :description "Priority test"
          :make-config
          (fn []
            {:bthreads {:urgent (b/bids [{:request #{:urgent-ev} :priority 10}])
                        :normal (b/bids [{:request #{:normal-ev}}])}
             :environment-bthreads
             {:external (b/with-priority -1000000
                          (b/bids [{:request #{:ext-ev}}]))}
             :safety-bthreads
             {:guard (b/bids [{:wait-on #{:never}}])}})}]
        handler (make-handler catalogue)
        {:keys [status body]} (GET handler "/p/prioritized" "bthreads=1")]
    (is (= 200 status))
    (testing "non-default rule and environment priorities appear as pills and chips"
      (is (re-find #":urgent</div><div class=\"bt-sum\"><span class=\"pill priority\">priority 10</span>" body))
      (is (re-find #":external</div><div class=\"bt-sum\"><span class=\"pill priority\">priority -1000000</span>" body))
      (is (str/includes? body "<span class=\"chip priority\">10</span>"))
      (is (str/includes? body "<span class=\"chip priority\">-1000000</span>")))
    (testing "default 0 on rule and default ##Inf on safety are omitted"
      (is (str/includes? body ":normal</div><div class=\"bt-sum\">requesting 1</div>"))
      (is (str/includes? body ":guard</div><div class=\"bt-sum\">waiting for 1</div>")))))

(deftest bthread-drawer-shows-wait-where-and-block-where
  (let [catalogue
        [{:id :where-demo
          :name "Where demo"
          :description "Event matchers test"
          :make-config
          (fn []
            {:bthreads
             {:sender (b/bids [{:request #{{:type :account/withdraw :account-id "acct-42"}
                                           {:type :account/withdraw :account-id "acct-99"}}}])
              :fraud-hold {:block-where {:account/withdraw {:account-id "acct-42"}}
                           :wait-where {:fraud/cleared {:account-id "acct-42"}}}}})}]
        built (program/build (first catalogue))
        root-bt (get-in built [:nodes (:root built) :fraud-hold])
        handler (make-handler catalogue)
        {:keys [status body]} (GET handler "/p/where-demo" "bthreads=1")]
    (is (= 200 status))
    (is (= {:fraud/cleared {:account-id "acct-42"}} (:wait-where root-bt)))
    (is (= {:account/withdraw {:account-id "acct-42"}} (:block-where root-bt)))
    (is (not (str/includes? body ":fraud-hold</div><div class=\"bt-sum\"><span class=\"pill done\">finished</span>")))
    (is (str/includes? body "waiting where 1"))
    (is (str/includes? body "blocking where 1"))
    (is (str/includes? body "Waiting where"))
    (is (str/includes? body "Blocking where"))
    (is (str/includes? body ":account/withdraw {:account-id \"acct-42\"}"))))

(deftest held-back-and-promises-support-where-matchers
  (testing "block-where classifies only matching requests as blocked, not deferred, and threads wait-where"
    (let [catalogue
          [{:id :where-held-back
            :name "Where held back"
            :description ""
            :make-config
            (fn []
              {:bthreads
               {:sender (b/bids [{:request #{{:type :account/withdraw :account-id "acct-42"}
                                             {:type :account/withdraw :account-id "acct-99"}}}])
                :fraud-hold {:block-where {:account/withdraw {:account-id "acct-42"}}
                             :wait-where {:fraud/cleared {:account-id "acct-42"}}
                             :hot true}}})}]
          built (program/build (first catalogue))
          pos (at built [])
          handler (make-handler catalogue)
          {:keys [status body]} (GET handler "/p/where-held-back")]
      (is (= 200 status))
      (is (= ["acct-99"] (map (comp :account-id :event) (:choices pos))))
      (is (empty? (:deferred pos))
          "conditionally blocked request must not be misclassified as deferred by priority")
      (is (= [{:event {:type :account/withdraw :account-id "acct-42"}
               :type :account/withdraw
               :requested-by [:sender]
               :blocked-by [{:bthread :fraud-hold
                             :wait-on []
                             :wait-where {:fraud/cleared {:account-id "acct-42"}}
                             :request []}]}]
             (:blocked pos)))
      (is (= [{:bthread :fraud-hold
               :wait-on []
               :wait-where {:fraud/cleared {:account-id "acct-42"}}
               :request []}]
             (:promises pos)))
      (is (str/includes? body "What is being held back · 1"))
      (is (str/includes? body "blocked by 1"))
      (is (str/includes? body "Open promises · 1"))
      (is (str/includes? body "waiting where "))
      (is (not (str/includes? body "waiting for nothing")))
      (is (str/includes? body ":fraud/cleared {:account-id \"acct-42\"}"))))

  (testing "a bthread blocking the same event via both :block and :block-where appears once"
    (let [built (program/build
                 {:id :both-blocks
                  :name "Both blocks"
                  :description ""
                  :make-config
                  (fn []
                    {:bthreads
                     {:sender (b/bids [{:request #{{:type :account/withdraw :account-id "acct-42"}}}])
                      :both {:block #{:account/withdraw}
                             :block-where {:account/withdraw {:account-id "acct-42"}}
                             :wait-on #{:reset}
                             :wait-where {:cleared {:account-id "acct-42"}}}}})})
          pos (at built [])]
      (is (= [{:bthread :both
               :wait-on [:reset]
               :wait-where {:cleared {:account-id "acct-42"}}
               :request []}]
             (:blocked-by (first (:blocked pos)))))))

  (testing "custom :event-matcher in config flows through program/build and position/locate"
    (let [string-tag-matcher
          (reify match-proto/EventMatcher
            (matches? [_ m event]
              (if (string? m)
                (= m (:tag event))
                (match-proto/matches? match/default-matcher m event)))
            (matcher-problem [_ m]
              (if (string? m)
                nil
                (match-proto/matcher-problem match/default-matcher m))))
          built (program/build
                 {:id :custom-matcher
                  :name "Custom matcher"
                  :description ""
                  :make-config
                  (fn []
                    {:event-matcher string-tag-matcher
                     :bthreads
                     {:sender (b/bids [{:request #{{:type :job/run :tag "blocked"}
                                                   {:type :job/run :tag "ok"}}}])
                      :gate {:block-where {:job/run "blocked"}
                             :wait-where {:gate/open "now"}}}})})
          pos (at built [])]
      (is (= ["ok"] (map (comp :tag :event) (:choices pos))))
      (is (empty? (:deferred pos)))
      (is (= [{:event {:type :job/run :tag "blocked"}
               :type :job/run
               :requested-by [:sender]
               :blocked-by [{:bthread :gate
                             :wait-on []
                             :wait-where {:gate/open "now"}
                             :request []}]}]
             (:blocked pos))))))
