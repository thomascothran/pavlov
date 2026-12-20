(ns tech.thomascothran.pavlov.explorer.demo
  "Example programs for the explorer, also used by its tests.

  Events are deliberately mixed: most are maps, some carry nested maps, and
  some are bare keywords.

    (require '[tech.thomascothran.pavlov.explorer :as explorer]
             '[tech.thomascothran.pavlov.explorer.demo :as demo])
    (explorer/start! {:catalogue #'demo/catalogue})"
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]))
;; ---------------------------------------------------------------------------
;; Account opening: the bank demo from `dev/demo/bank/domain.cljc`, with
;; events that carry data.

(defn make-request-cip-verification-bthread
  []
  (b/scenario [{:wait-on #{:application-submitted}}
               {:request #{:request-cip-verification}}]))

(defn make-request-ofac-screening-bthread
  []
  (b/scenario [{:wait-on #{:application-submitted}}
               {:request #{{:type :ofac-screening-requested
                            :lists [:sdn :consolidated]
                            :subject {:name "Ada Okafor" :country "NG"}}}}]))

(defn make-cip-failure-rule-bthread
  []
  (b/on :cip-failed
        (constantly
         {:request #{{:type :application-declined :reason :cip-failed}}})))

(defn make-ofac-hit-rule-bthread
  []
  (b/on :ofac-hit
        (constantly
         {:request #{{:type :application-declined :reason :ofac-hit}}})))

(defn make-request-initial-deposit-bthread
  []
  (b/scenario [{:request #{:initial-deposit-requested}}]))

(defn make-block-deposit-until-cip-verified
  []
  (b/scenario [{:block #{:initial-deposit-requested}
                :wait-on #{:cip-verified}}]))

(defn make-block-opening-until-ofac-cleared
  []
  (b/scenario [{:block #{:initial-deposit-requested}
                :wait-on #{:ofac-clear}}]))

(defn make-open-on-funding-bthread
  []
  (b/scenario [{:wait-on #{:initial-deposit-paid}}
               {:request #{{:type :account-opened
                            :account {:number "0042-7781"
                                      :kind :checking
                                      :holder {:name "Ada Okafor"}}}}}]))

(defn make-application-submitted-bthread
  []
  (b/scenario
   [{:request #{{:type :application-submitted
                 :product :checking
                 :applicant {:name "Ada Okafor"
                             :date-of-birth "1990-04-12"
                             :address {:street "14 Marina Road"
                                       :city "Lagos"
                                       :country "NG"}}}}}]))

(defn make-pay-deposit-bthread
  []
  (b/scenario [{:request #{{:type :initial-deposit-paid
                            :amount 250
                            :currency "USD"}}}]))

(defn make-account-opening-requires-ofac-screening-bthread
  []
  (b/scenario [{:wait-on #{:account-opened}}
               {:wait-on #{:ofac-clear}
                :request #{{:type :account-opened
                            :invariant-violated true}}}]))

;; ---------------------------------------------------------------------------
;; Order fulfilment: has a loop, a proper ending, a dead end, and two events
;; of the same type that differ only in their data.

(defn make-customer-bthread
  []
  (b/scenario
   [{:request #{{:type :order/placed
                 :order {:id "ord-1042"
                         :customer {:name "Sam Reyes" :tier :gold}
                         :items [{:sku "kb-75" :qty 1 :price 80}
                                 {:sku "cable-usb-c" :qty 2 :price 10}]
                         :total 100}}}}]))

(defn make-payment-bthread
  []
  (b/step
   (fn [state event]
     (let [ask [:awaiting-payment
                {:request #{{:type :payment/received
                             :amount 100
                             :method {:kind :card :last4 "4242"}}
                            {:type :payment/received
                             :amount 50
                             :method {:kind :gift-card :code "GC-7F2"}}
                            {:type :payment/declined
                             :reason :insufficient-funds
                             :attempt {:method {:kind :card :last4 "4242"}
                                       :processor {:code "51"
                                                   :message "Insufficient funds"}}}}}]]
       (case [state (e/type event)]
         [nil nil] [:no-order {:wait-on #{:order/placed}}]
         [:no-order :order/placed] ask
         [:awaiting-payment :payment/declined] [:declined {:wait-on #{:payment/retry-requested}}]
         [:declined :payment/retry-requested] ask
         [:paid nil])))))

(defn make-retry-declined-payment-bthread
  []
  (b/step
   (fn [state event]
     (if (and (= :waiting state) (= :payment/declined (e/type event)))
       [:retrying {:request #{:payment/retry-requested}}]
       [:waiting {:wait-on #{:payment/declined}}]))))

(defn make-ship-when-paid-bthread
  []
  (b/scenario [{:wait-on #{:payment/received}}
               {:request #{{:type :order/shipped
                            :shipment {:carrier "DHL"
                                       :tracking "JD014600003"
                                       :to {:city "Porto" :country "PT"}}}}
                :hot true}
               {:request #{{:type :order/completed :terminal true}}}]))

(defn make-hold-part-paid-orders-bthread
  []
  (b/step
   (fn [state event]
     (cond
       (nil? state) [:watching {:wait-on #{:payment/received}}]
       (and (= :watching state) (< (:amount event 0) 100))
       [:holding {:block #{:order/shipped}}]
       (= :holding state) [:holding {:block #{:order/shipped}}]
       :else [:satisfied nil]))))

;; ---------------------------------------------------------------------------
;; Ticket queue: never ends, so exploration stops at the configured limit.

(defn make-open-tickets-bthread
  []
  (b/step
   (fn [state _event]
     (let [n (inc (or state -1))]
       [n {:request #{{:type :ticket/opened
                       :number (inc n)
                       :from {:channel :email}}}}]))))

(defn make-escalate-every-third-ticket-bthread
  []
  (b/step
   (fn [state event]
     (let [n (if (= :ticket/opened (e/type event)) (inc (or state 0)) (or state 0))]
       (if (and (pos? n) (zero? (mod n 3)) (= :ticket/opened (e/type event)))
         [n {:request #{:ticket/escalated}}]
         [n {:wait-on #{:ticket/opened}}])))))

;; ---------------------------------------------------------------------------
;; Wire transfer approvals: two-lock gate that unlocks step by step, with a
;; passing dual-approval safety check that breaks if you mute a guardrail.

(defn make-release-wire-bthread
  []
  (b/scenario [{:request #{{:type :wire/released
                            :wire {:id "wire-8841"
                                   :amount 50000
                                   :currency "USD"
                                   :to "Meridian Logistics"}}}}
               {:request #{{:type :wire/completed :terminal true}}}]))

(defn make-require-manager-approval-bthread
  []
  (b/scenario [{:block #{:wire/released}
                :wait-on #{:manager/approved}}]))

(defn make-require-compliance-approval-bthread
  []
  (b/scenario [{:block #{:wire/released}
                :wait-on #{:compliance/approved}}]))

(defn make-manager-approves-bthread
  []
  (b/scenario [{:request #{{:type :manager/approved :approver "Priya Nair"}}}]))

(defn make-compliance-approves-bthread
  []
  (b/scenario [{:request #{{:type :compliance/approved :officer "Devon Brooks"}}}]))

(defn make-dual-approval-safety-bthread
  []
  (b/step
   (fn [approved event]
     (let [approved (or approved #{})
           t (e/type event)]
       (cond
         (= :wire/released t)
         (if (= #{:manager/approved :compliance/approved} approved)
           [approved nil]
           [approved {:request #{{:type :wire/released-without-dual-approval
                                  :missing (vec (sort (remove approved #{:manager/approved :compliance/approved})))
                                  :invariant-violated true
                                  :terminal true}}}])

         (contains? #{:manager/approved :compliance/approved} t)
         [(conj approved t) {:wait-on #{:manager/approved :compliance/approved :wire/released}}]

         :else
         [approved {:wait-on #{:manager/approved :compliance/approved :wire/released}}])))))

;; ---------------------------------------------------------------------------
;; Order cancellation & refunds: demonstrates an open refund promise (:hot true)
;; with three branches — clean finish, premature finish while hot, and a hot
;; retry loop on gateway timeouts.

(defn make-customer-cancels-bthread
  []
  (b/scenario [{:request #{{:type :order/cancelled
                            :order-id "ord-2091"
                            :paid-amount 120}}}]))

(defn make-refund-gateway-bthread
  []
  (b/step
   (fn [state event]
     (let [offer [:awaiting-refund
                  {:request #{{:type :refund/issued
                               :amount 120
                               :method :card}
                              {:type :refund/gateway-timeout
                               :provider "stripe"}}}]]
       (case [state (e/type event)]
         [nil nil] [:idle {:wait-on #{:order/cancelled}}]
         [:idle :order/cancelled] offer
         [:awaiting-refund :refund/gateway-timeout] [:timed-out {:wait-on #{:refund/retry-requested}}]
         [:timed-out :refund/retry-requested] offer
         [:done nil])))))

(defn make-refund-sla-bthread
  []
  (b/scenario [{:wait-on #{:order/cancelled}}
               {:wait-on #{:refund/issued}
                :hot true}]))

(defn make-close-cancelled-order-bthread
  []
  (b/scenario [{:wait-on #{:order/cancelled}}
               {:request #{{:type :cancellation/completed :terminal true}}}]))

(defn make-retry-refund-timeout-bthread
  []
  (b/step
   (fn [state event]
     (if (and (= :watching state) (= :refund/gateway-timeout (e/type event)))
       [:retrying {:request #{:refund/retry-requested}}]
       [:watching {:wait-on #{:refund/gateway-timeout}}]))))

;; ---------------------------------------------------------------------------
;; Incident alerts: bid-level priority and an ordered request vector,
;; showing blocked and priority-deferred requests together.

(defn make-pager-bthread
  []
  (b/scenario [{:priority 10
                :request [{:type :alert/page-oncall
                           :service "checkout"
                           :severity :sev1}
                          {:type :alert/page-backup
                           :service "checkout"
                           :severity :sev1}]}]))

(defn make-email-digest-bthread
  []
  (b/scenario [{:request #{{:type :alert/email-digest
                            :channel "ops@example.com"}}}]))

(defn make-sms-fallback-bthread
  []
  (b/scenario [{:request #{{:type :alert/send-sms
                            :to "+1-555-0199"}}}]))

(defn make-quiet-hours-block-sms-bthread
  []
  (b/scenario [{:block #{:alert/send-sms}
                :wait-on #{:quiet-hours/ended}}]))

(defn make-end-quiet-hours-bthread
  []
  (b/scenario [{:wait-on #{:alert/email-digest}}
               {:request #{:quiet-hours/ended}}]))

(defn make-acknowledge-incident-bthread
  []
  (b/scenario [{:wait-on #{:alert/send-sms}}
               {:request #{{:type :incident/acknowledged :terminal true}}}]))

;; ---------------------------------------------------------------------------
;; Catalogue

(defn make-account-opening-config
  []
  {:bthreads {:bank/request-cip-verification (make-request-cip-verification-bthread)
              :bank/request-ofac-screening (make-request-ofac-screening-bthread)
              :bank/cip-failure-rule (make-cip-failure-rule-bthread)
              :bank/ofac-hit-rule (make-ofac-hit-rule-bthread)
              :bank/request-initial-deposit (make-request-initial-deposit-bthread)
              :bank/block-deposit-until-cip-verified (make-block-deposit-until-cip-verified)
              :bank/block-opening-until-ofac-cleared (make-block-opening-until-ofac-cleared)
              :bank/open-on-funding (make-open-on-funding-bthread)}
   :environment-bthreads {:bank/application-submitted (make-application-submitted-bthread)
                          :bank/pay-deposit (make-pay-deposit-bthread)}
   :safety-bthreads {:bank/account-opening-requires-ofac-screening
                     (make-account-opening-requires-ofac-screening-bthread)}
   :check-deadlock? false})

(defn make-order-fulfilment-config
  []
  {:bthreads {:ship-when-paid (make-ship-when-paid-bthread)
              :retry-declined-payment (make-retry-declined-payment-bthread)
              :hold-part-paid-orders (make-hold-part-paid-orders-bthread)}
   :environment-bthreads {:customer (make-customer-bthread)
                          :payment (make-payment-bthread)}})

(defn make-ticket-queue-config
  []
  {:bthreads {:escalate-every-third-ticket (make-escalate-every-third-ticket-bthread)}
   :environment-bthreads {:open-tickets (make-open-tickets-bthread)}
   :max-nodes 8})

(defn make-wire-transfer-approvals-config
  []
  {:bthreads {:release-wire (make-release-wire-bthread)
              :require-manager-approval (make-require-manager-approval-bthread)
              :require-compliance-approval (make-require-compliance-approval-bthread)}
   :environment-bthreads {:manager (make-manager-approves-bthread)
                          :compliance (make-compliance-approves-bthread)}
   :safety-bthreads {:dual-approval-safety (make-dual-approval-safety-bthread)}})

(defn make-order-cancellation-config
  []
  {:bthreads {:refund-sla (make-refund-sla-bthread)
              :close-cancelled-order (make-close-cancelled-order-bthread)
              :retry-refund-timeout (make-retry-refund-timeout-bthread)}
   :environment-bthreads {:customer-cancels (make-customer-cancels-bthread)
                          :refund-gateway (make-refund-gateway-bthread)}})

(defn make-incident-alerts-config
  []
  {:bthreads {:pager (make-pager-bthread)
              :email-digest (make-email-digest-bthread)
              :sms-fallback (make-sms-fallback-bthread)
              :quiet-hours-block-sms (make-quiet-hours-block-sms-bthread)
              :end-quiet-hours (make-end-quiet-hours-bthread)
              :acknowledge-incident (make-acknowledge-incident-bthread)}})

(def catalogue
  [{:id :account-opening
    :name "Account opening"
    :description "Opening a bank account: identity (CIP) and sanctions (OFAC) checks, the initial deposit, and a safety check that catches opening an account before sanctions clear."
    :make-config #'make-account-opening-config
    :sources {:bank/request-cip-verification #'make-request-cip-verification-bthread
              :bank/request-ofac-screening #'make-request-ofac-screening-bthread
              :bank/cip-failure-rule #'make-cip-failure-rule-bthread
              :bank/ofac-hit-rule #'make-ofac-hit-rule-bthread
              :bank/request-initial-deposit #'make-request-initial-deposit-bthread
              :bank/block-deposit-until-cip-verified #'make-block-deposit-until-cip-verified
              :bank/block-opening-until-ofac-cleared #'make-block-opening-until-ofac-cleared
              :bank/open-on-funding #'make-open-on-funding-bthread
              :bank/application-submitted #'make-application-submitted-bthread
              :bank/pay-deposit #'make-pay-deposit-bthread
              :bank/account-opening-requires-ofac-screening
              #'make-account-opening-requires-ofac-screening-bthread}}

   {:id :order-fulfilment
    :name "Order fulfilment"
    :description "A customer places an order and pays. Declined payments can be retried, full payment fulfills the shipping promise, and part payment holds shipment with an unfulfilled promise."
    :make-config #'make-order-fulfilment-config
    :sources {:ship-when-paid #'make-ship-when-paid-bthread
              :retry-declined-payment #'make-retry-declined-payment-bthread
              :hold-part-paid-orders #'make-hold-part-paid-orders-bthread
              :customer #'make-customer-bthread
              :payment #'make-payment-bthread}}

   {:id :wire-transfer-approvals
    :name "Wire transfer approvals"
    :description "A $50,000 wire needs both manager and compliance approval before release. Watch the two locks unlock step by step, or mute a guardrail in Bthreads to break the dual-approval safety check."
    :make-config #'make-wire-transfer-approvals-config
    :sources {:release-wire #'make-release-wire-bthread
              :require-manager-approval #'make-require-manager-approval-bthread
              :require-compliance-approval #'make-require-compliance-approval-bthread
              :manager #'make-manager-approves-bthread
              :compliance #'make-compliance-approves-bthread
              :dual-approval-safety #'make-dual-approval-safety-bthread}}

   {:id :order-cancellation
    :name "Order cancellation & refunds"
    :description "Cancelling a paid order opens a refund promise. Turn on Radar or open Jump to to compare a clean refund, a premature close that breaks the promise, and a hot timeout retry loop."
    :make-config #'make-order-cancellation-config
    :sources {:refund-sla #'make-refund-sla-bthread
              :close-cancelled-order #'make-close-cancelled-order-bthread
              :retry-refund-timeout #'make-retry-refund-timeout-bthread
              :customer-cancels #'make-customer-cancels-bthread
              :refund-gateway #'make-refund-gateway-bthread}}

   {:id :incident-alerts
    :name "Incident alerts"
    :description "Priority-ordered escalation rules with quiet-hours SMS blocking. Shows blocked requests, bthread priority deferral, and intra-bthread fallback deferral side by side."
    :make-config #'make-incident-alerts-config
    :sources {:pager #'make-pager-bthread
              :email-digest #'make-email-digest-bthread
              :sms-fallback #'make-sms-fallback-bthread
              :quiet-hours-block-sms #'make-quiet-hours-block-sms-bthread
              :end-quiet-hours #'make-end-quiet-hours-bthread
              :acknowledge-incident #'make-acknowledge-incident-bthread}}

   {:id :ticket-queue
    :name "Ticket queue"
    :description "Support tickets keep arriving and every third one is escalated. This program never ends, so it is only explored up to a limit."
    :make-config #'make-ticket-queue-config
    :sources {:escalate-every-third-ticket #'make-escalate-every-third-ticket-bthread
              :open-tickets #'make-open-tickets-bthread}}])
