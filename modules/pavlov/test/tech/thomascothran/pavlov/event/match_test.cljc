(ns tech.thomascothran.pavlov.event.match-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing]])
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.internal :as match-internal]
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]
            [tech.thomascothran.pavlov.event.proto :as event-proto]))

(defmethod match/matches? ::outside-cutoff?
  [[_ cutoff-hour] event]
  (>= (get event :submitted-hour-utc 0) cutoff-hour))

(defmethod match/matches? ::exploding-matcher
  [[_ label] _event]
  (throw (ex-info (str "boom:" label) {:label label})))

(defmethod match/matches? ::validated-cutoff?
  [[_ cutoff-hour] event]
  (>= (get event :submitted-hour-utc 0) cutoff-hour))

(defmethod match/matcher-problem ::validated-cutoff?
  [matcher]
  (cond
    (not= (count matcher) 2)
    {:reason :invalid-arity
     :op ::validated-cutoff?
     :expected 1
     :actual (dec (count matcher))
     :matcher matcher}

    (not (number? (second matcher)))
    {:reason :invalid-cutoff-hour
     :op ::validated-cutoff?
     :value (second matcher)
     :matcher matcher}))

(defmethod match/matches? ::xor
  [[_ left right] target]
  (not= (boolean (match/matches? left target))
        (boolean (match/matches? right target))))

(defmethod match/matcher-problem ::xor
  [matcher]
  (if (not= (count matcher) 3)
    {:reason :invalid-arity
     :op ::xor
     :expected 2
     :actual (dec (count matcher))
     :matcher matcher}
    (or (when-some [problem (match/matcher-problem (nth matcher 1))]
          {:reason :invalid-sub-matcher
           :op ::xor
           :arg-index 0
           :cause problem
           :matcher matcher})
        (when-some [problem (match/matcher-problem (nth matcher 2))]
          {:reason :invalid-sub-matcher
           :op ::xor
           :arg-index 1
           :cause problem
           :matcher matcher}))))

;; Custom defrecord matchers (B2)
(defrecord ThresholdMatcher [field min-amount])
(defrecord UnregisteredRecordMatcher [field])

(defmethod match/matches? ThresholdMatcher
  [{:keys [field min-amount]} event]
  (let [v (get event field)]
    (and (number? v) (>= v min-amount))))

(defrecord ValidatedRangeMatcher [field low high])

(defmethod match/matches? ValidatedRangeMatcher
  [{:keys [field low high]} event]
  (let [v (get event field)]
    (and (number? v) (<= low v high))))

(defmethod match/matcher-problem ValidatedRangeMatcher
  [{:keys [low high] :as matcher}]
  (when-not (and (number? low) (number? high) (<= low high))
    {:reason :invalid-range :matcher matcher}))

;; Non-keyword custom dispatch token (C3)
(defmethod match/matches? 'custom/divisible-by?
  [[_ k divisor] event]
  (let [v (get event k)]
    (and (integer? v) (zero? (rem v divisor)))))

;; Custom ILookup event type (C5) and custom Event type (B5)
(deftype LookupOnlyEvent [ev-type data]
  event-proto/Event
  (type [_] ev-type)
  (terminal? [_] false)
  #?@(:clj
      [clojure.lang.ILookup
       (valAt [_ k] (get data k))
       (valAt [_ k not-found] (get data k not-found))]
      :cljs
      [ILookup
       (-lookup [_ k] (get data k))
       (-lookup [_ k not-found] (get data k not-found))]))

(deftest plain-map-submap-matching
  (testing "shallow and nested submaps ignore extra keys at every level"
    (is (true? (match/matches? {:a 1} {:type :ev :a 1 :b 2})))
    (is (false? (match/matches? {:a 1} {:type :ev :a 2 :b 2})))
    (is (true? (match/matches? {:a {:b 1}}
                               {:type :ev :a {:b 1 :c 2} :x :z})))
    (is (false? (match/matches? {:a {:b 1}}
                                {:type :ev :a {:b 2 :c 2}})))
    (is (false? (match/matches? {:a {:b 1}}
                                {:type :ev :a "not-a-map"})))
    (is (false? (match/matches? {:a 1} :bare-keyword-event)))
    (is (false? (match/matches? {} :bare-keyword-event)))
    (is (false? (match/matches? {} nil)))
    (is (false? (match/matches? {:a 1} [1 2 3])))
    (is (false? (match/matches? {} [1 2 3])))
    (is (false? (match/matches? {} #{:a})))
    (is (true? (match/matches? {} {:type :ev}))))

  (testing "vectors and sets inside plain maps are literal data values"
    (is (true? (match/matches? {:tags [:urgent :vip]}
                               {:type :ev :tags [:urgent :vip]})))
    (is (false? (match/matches? {:tags [:urgent :vip]}
                                {:type :ev :tags [:urgent]})))
    (is (true? (match/matches? {:expr [:> :amount 10]}
                               {:type :ev :expr [:> :amount 10]})))
    (is (false? (match/matches? {:expr [:> :amount 10]}
                                {:type :ev :amount 20}))))

  (testing "nil expected values match missing or explicit nil when enclosing map exists"
    (is (true? (match/matches? {:error nil} {:type :ev})))
    (is (true? (match/matches? {:error nil} {:type :ev :error nil})))
    (is (false? (match/matches? {:error nil} {:type :ev :error :boom})))
    (is (true? (match/matches? {:a {:b nil}} {:type :ev :a {}})))
    (is (true? (match/matches? {:a {:b nil}} {:type :ev :a {:b nil}})))
    (is (false? (match/matches? {:a {:b nil}} {:type :ev})))))

(deftest leaf-field-and-scalar-operators
  (testing "2-arg := checks exact equality on lookupable targets (B8 alignment)"
    (is (true? (match/matches? [:= :status :approved]
                               {:type :ev :status :approved})))
    (is (false? (match/matches? [:= :status :approved]
                                {:type :ev :status :denied})))
    (is (true? (match/matches? [:= :a {:b 1}]
                               {:type :ev :a {:b 1}})))
    (is (false? (match/matches? [:= :a {:b 1}]
                                {:type :ev :a {:b 1 :c 2}})))
    (is (true? (match/matches? [:= :path [:order1 :name]]
                               {:type :ev :path [:order1 :name]})))
    (is (true? (match/matches? [:= :error nil] {:type :ev})))
    (is (true? (match/matches? [:= :error nil] {:type :ev :error nil})))
    (is (false? (match/matches? [:= :error nil] :bare-keyword-event)))
    (is (false? (match/matches? [:= :error nil] nil)))
    (is (false? (match/matches? [:at [:a :b] [:= :c nil]] {:type :ev})))
    (is (true? (match/matches? [:at [:a :b] [:= :c nil]] {:type :ev :a {:b {}}})))
    (is (true? (match/matches? [:at [:a :b] [:= :c nil]] {:type :ev :a {:b {:c nil}}}))))

  (testing "1-arg := checks current target directly"
    (is (true? (match/matches? [:= :hazmat] :hazmat)))
    (is (false? (match/matches? [:= :hazmat] :fragile)))
    (is (true? (match/matches? [:= nil] nil)))
    (is (false? (match/matches? [:= nil] false)))
    (is (true? (match/matches? [:= {:a 1}] {:a 1})))
    (is (false? (match/matches? [:= {:a 1}] {:a 1 :b 2}))))

  (testing ":contains? checks key presence safely on maps, vectors, sets, and non-colls"
    (is (true? (match/matches? [:contains? :error] {:type :ev :error nil})))
    (is (false? (match/matches? [:contains? :error] {:type :ev})))
    (is (false? (match/matches? [:contains? :error] :bare-keyword-event)))
    (is (false? (match/matches? [:contains? :error] nil)))
    (is (false? (match/matches? [:contains? 0] "abc")))
    (is (true? (match/matches? [:contains? 0] [:first])))
    (is (false? (match/matches? [:contains? 1] [:first])))
    (is (true? (match/matches? [:contains? :x] #{:x :y}))))

  (testing "2-arg numeric comparators handle missing, nil, NaN, and non-numeric values safely"
    (is (true? (match/matches? [:> :amount 10000] {:amount 15000})))
    (is (false? (match/matches? [:> :amount 10000] {:amount 10000})))
    (is (true? (match/matches? [:>= :amount 10000] {:amount 10000})))
    (is (true? (match/matches? [:< :amount 10000] {:amount 9999})))
    (is (false? (match/matches? [:< :amount 10000] {:amount 10000})))
    (is (true? (match/matches? [:<= :amount 10000] {:amount 10000})))
    (doseq [op [:< :<= :> :>=]]
      (is (false? (match/matches? [op :amount 100] {:amount nil})))
      (is (false? (match/matches? [op :amount 100] {})))
      (is (false? (match/matches? [op :amount 100] {:amount "200"})))
      (is (false? (match/matches? [op :amount 100] {:amount ##NaN})))
      (is (false? (match/matches? [op :amount 100] :bare-keyword-event)))))

  (testing "1-arg numeric comparators test target directly"
    (is (true? (match/matches? [:> 100] 120)))
    (is (false? (match/matches? [:> 100] 100)))
    (is (true? (match/matches? [:>= 100] 100)))
    (is (true? (match/matches? [:< 100] 50)))
    (is (false? (match/matches? [:< 100] 100)))
    (is (true? (match/matches? [:<= 100] 100)))
    (doseq [op [:< :<= :> :>=]]
      (is (false? (match/matches? [op 100] nil)))
      (is (false? (match/matches? [op 100] "200")))
      (is (false? (match/matches? [op 100] ##NaN)))
      (is (false? (match/matches? [op 100] {:amount 200})))))

  (testing ":member? supports 2-arg and 1-arg across sets and sequential colls including nil"
    (is (true? (match/matches? [:member? :status #{:shipped :delivered}]
                               {:status :shipped})))
    (is (false? (match/matches? [:member? :status #{:shipped :delivered}]
                                {:status :pending})))
    (is (true? (match/matches? [:member? :status [:shipped :delivered]]
                               {:status :delivered})))
    (is (true? (match/matches? [:member? :status '(:shipped :delivered)]
                               {:status :shipped})))
    (is (true? (match/matches? [:member? :error #{:timeout nil}]
                               {:type :ev})))
    (is (true? (match/matches? [:member? :error #{:timeout nil}]
                               {:type :ev :error nil})))
    (is (true? (match/matches? [:member? :error [:timeout nil]]
                               {:type :ev :error nil})))
    (is (true? (match/matches? [:member? :flag [false true]]
                               {:flag false})))
    (is (false? (match/matches? [:member? :error #{:timeout nil}]
                                :bare-keyword-event)))
    (is (false? (match/matches? [:member? :error [:timeout nil]]
                                nil)))
    ;; 1-arg :member?
    (is (true? (match/matches? [:member? #{:hazmat :explosive}] :hazmat)))
    (is (false? (match/matches? [:member? #{:hazmat :explosive}] :fragile)))
    (is (true? (match/matches? [:member? [:a nil :b]] nil)))
    (is (true? (match/matches? [:member? #{:a nil}] nil)))
    (is (false? (match/matches? [:member? #{:a :b}] nil)))))

(deftest boolean-and-conditional-combinators
  (testing ":and, :or, :not, and 3-branch :if"
    (is (true? (match/matches? [:and] {:a 1})))
    (is (false? (match/matches? [:or] {:a 1})))
    (is (true? (match/matches? [:and
                                {:currency :usd}
                                [:> :amount 10000]
                                [:not {:dual-approved? true}]]
                               {:type :wire/send
                                :currency :usd
                                :amount 25000})))
    (is (false? (match/matches? [:and
                                 {:currency :usd}
                                 [:> :amount 10000]
                                 [:not {:dual-approved? true}]]
                                {:type :wire/send
                                 :currency :usd
                                 :amount 25000
                                 :dual-approved? true})))
    (let [wire-limit [:if {:currency :eur}
                      [:> :amount 8000]
                      [:> :amount 10000]]]
      (is (true? (match/matches? wire-limit {:currency :eur :amount 9000})))
      (is (false? (match/matches? wire-limit {:currency :usd :amount 9000})))
      (is (true? (match/matches? wire-limit {:currency :usd :amount 12000}))))))

(deftest nested-navigation-and-collection-quantifiers
  (testing ":at navigates via get-in path vector (and :in is removed)"
    (is (true? (match/matches? [:at [:order :payment]
                                [:and {:currency :usd}
                                 [:> :amount 10000]]]
                               {:type :order/placed
                                :order {:payment {:currency :usd
                                                  :amount 12000}}})))
    (is (true? (match/matches? [:at [:order]
                                [:= :name [:order1 :name]]]
                               {:type :ev
                                :order {:name [:order1 :name]}})))
    (is (true? (match/matches? [:at [:order :tier] [:= :vip]]
                               {:order {:tier :vip}})))
    (is (false? (match/matches? [:at [:order :payment] {:currency :usd}]
                                {:type :order/placed :order "not-a-map"})))
    (is (false? (match/matches? [:at [:a 0] [:= :x 1]]
                                {:a "str"})))
    ;; :in is no longer a built-in operator
    (is (false? (match/matches? [:in [:order] {:tier :vip}]
                                {:order {:tier :vip}})))
    (is (= :unknown-matcher-op
           (:reason (match/matcher-problem [:in [:order] {:tier :vip}])))))

  (testing ":some and :every with submaps and 1-arg scalar operators"
    (let [hazmat-bulk [:some :items [:and {:hazmat? true} [:> :qty 10]]]]
      (is (true? (match/matches? hazmat-bulk
                                 {:items [{:sku "A" :qty 2}
                                          {:sku "B" :qty 15 :hazmat? true}]})))
      (is (false? (match/matches? hazmat-bulk
                                  {:items [{:sku "A" :qty 2}]})))
      (is (false? (match/matches? hazmat-bulk {:items []})))
      (is (false? (match/matches? hazmat-bulk {:items nil})))
      (is (false? (match/matches? hazmat-bulk {:items {:hazmat? true :qty 20}})))
      (is (false? (match/matches? hazmat-bulk {:items "hazmat"}))))

    ;; 1-arg scalar matchers inside :some and :every
    (is (true? (match/matches? [:some :tags [:= :hazmat]]
                               {:tags [:fragile :hazmat]})))
    (is (false? (match/matches? [:some :tags [:= :hazmat]]
                                {:tags [:fragile :heavy]})))
    (is (true? (match/matches? [:some :tags [:member? #{:hazmat :explosive}]]
                               {:tags [:fragile :explosive]})))
    (is (true? (match/matches? [:some :scores [:> 100]]
                               {:scores [10 120]})))
    (is (false? (match/matches? [:some :scores [:> 100]]
                                {:scores [10 99]})))
    (is (true? (match/matches? [:every :scores [:>= 0]]
                               {:scores [0 10 50]})))
    (is (false? (match/matches? [:every :scores [:>= 0]]
                                {:scores [0 -1 50]})))

    (let [nested-items [:at [:order] [:some :items [:> :price 500]]]]
      (is (true? (match/matches? nested-items
                                 {:order {:items [{:price 100} {:price 750}]}}))))

    (let [all-valid [:every :approvals {:valid? true}]]
      (is (true? (match/matches? all-valid {:approvals [{:valid? true}]})))
      (is (true? (match/matches? all-valid {:approvals #{{:valid? true}}})))
      (is (true? (match/matches? all-valid {:approvals []})))
      (is (false? (match/matches? all-valid {:approvals [{:valid? true}
                                                         {:valid? false}]})))
      (is (false? (match/matches? all-valid {})))
      (is (false? (match/matches? all-valid {:approvals nil})))
      (is (false? (match/matches? all-valid {:approvals {:valid? true}})))
      (is (false? (match/matches? all-valid {:approvals "yes"}))))))

(deftest custom-defrecord-and-dispatch-safety
  (testing "custom defrecord matchers dispatch on record type, not :pavlov/submap (B2)"
    (let [m (->ThresholdMatcher :amount 1000)]
      (is (match/valid-matcher? m))
      (is (true? (match/matches? m {:amount 1500})))
      (is (false? (match/matches? m {:amount 500})))
      (is (true? (match/matches? [:and {:currency :usd} m]
                                 {:currency :usd :amount 1500}))))

    (let [valid-range (->ValidatedRangeMatcher :score 10 20)
          invalid-range (->ValidatedRangeMatcher :score 30 10)]
      (is (match/valid-matcher? valid-range))
      (is (true? (match/matches? valid-range {:score 15})))
      (is (false? (match/matches? valid-range {:score 25})))
      (is (= :invalid-range (:reason (match/matcher-problem invalid-range)))))

    (let [unregistered (->UnregisteredRecordMatcher :amount)]
      (is (false? (match/matches? unregistered {:field :amount})))
      (is (= :invalid-matcher-type (:reason (match/matcher-problem unregistered)))))

    ;; defrecord value inside plain map compares by exact equality, not submap recursion
    (let [r1 (->UnregisteredRecordMatcher :amount)
          r2 (->UnregisteredRecordMatcher :other)]
      (is (true? (match/matches? {:meta r1} {:meta r1 :extra 1})))
      (is (false? (match/matches? {:meta r1} {:meta r2})))
      (is (false? (match/matches? {:meta r1} {:meta {:field :amount}})))))

  (testing "direct matches? calls on reserved ops and empty vector return false safely (B7)"
    (is (false? (match/matches? [:pavlov/submap :foo] {:a 1})))
    (is (false? (match/matches? [:pavlov/submap {:a 1}] {:a 1})))
    (is (false? (match/matches? [:default :foo] {:a 1})))
    (is (false? (match/matches? [] {:a 1}))))

  (testing "non-keyword custom dispatch tokens work when registered on matches? (C3)"
    (is (match/valid-matcher? ['custom/divisible-by? :qty 5]))
    (is (true? (match/matches? ['custom/divisible-by? :qty 5] {:qty 15})))
    (is (false? (match/matches? ['custom/divisible-by? :qty 5] {:qty 14})))
    (is (= :unknown-matcher-op
           (:reason (match/matcher-problem ['custom/unregistered-sym :qty 5]))))))

(deftest squint-object-prototype-safety
  (testing "Object.prototype keys do not leak through :contains?, :=, plain maps, or :at (B4)"
    (let [ev {:type :ev :a 1}]
      (is (false? (match/matches? [:contains? :toString] ev)))
      (is (false? (match/matches? [:contains? "toString"] ev)))
      (is (false? (match/matches? [:contains? :constructor] ev)))
      (is (false? (match/matches? [:contains? "valueOf"] ev)))
      (is (false? (match/matches? [:contains? "hasOwnProperty"] ev)))
      (is (true? (match/matches? [:= :toString nil] ev)))
      (is (true? (match/matches? {:toString nil} ev)))
      (is (false? (match/matches? [:at [:toString :name] [:= "toString"]] ev)))
      (is (false? (match/matches? [:contains? "push"] [1 2 3]))))
    (let [own-ev {:type :ev :toString "custom-label"}]
      (is (true? (match/matches? [:contains? :toString] own-ev)))
      (is (true? (match/matches? [:= :toString "custom-label"] own-ev)))
      (is (true? (match/matches? {:toString "custom-label"} own-ev))))
    #?(:squint
       (let [null-proto (js/Object.create nil)]
         (aset null-proto "a" 1)
         (is (true? (match/matches? {:a 1} null-proto)))
         (is (true? (match/matches? [:contains? :a] null-proto)))
         (is (false? (match/matches? [:contains? :toString] null-proto)))))))

(deftest custom-ilookup-event-support
  (testing "custom ILookup events work with submaps, :=, :contains?, comparators, :member?, :at, :some (C5)"
    (let [ev (->LookupOnlyEvent :order/placed
                                {:amount 250
                                 :status :paid
                                 :note nil
                                 :nested {:tier :vip}
                                 :tags [:fast :insured]})]
      (is (true? (match/matches? {:amount 250 :nested {:tier :vip}} ev)))
      (is (false? (match/matches? {:amount 999} ev)))
      (is (true? (match/matches? [:= :status :paid] ev)))
      (is (true? (match/matches? [:= :note nil] ev)))
      (is (true? (match/matches? [:= :missing nil] ev)))
      (is (true? (match/matches? [:contains? :amount] ev)))
      (is (true? (match/matches? [:contains? :note] ev)))
      (is (false? (match/matches? [:contains? :missing] ev)))
      (is (true? (match/matches? [:> :amount 100] ev)))
      (is (true? (match/matches? [:member? :status #{:paid :settled}] ev)))
      (is (true? (match/matches? [:at [:nested] {:tier :vip}] ev)))
      (is (true? (match/matches? [:some :tags [:= :insured]] ev))))))

(deftest event-matcher-protocol-and-safe-matches
  (testing "default-matcher implements EventMatcher protocol (C3)"
    (is (true? (match-proto/matches? match/default-matcher {:a 1} {:a 1 :b 2})))
    (is (false? (match-proto/matches? match/default-matcher {:a 2} {:a 1 :b 2})))
    (is (nil? (match-proto/matcher-problem match/default-matcher {:a 1})))
    (is (= :unknown-matcher-op
           (:reason (match-proto/matcher-problem match/default-matcher [::unloaded-op 1])))))

  (testing "custom EventMatcher implementation works with safe-matches? and where-map-problem (C3)"
    (let [scoped-matcher (reify match-proto/EventMatcher
                           (matches? [_ matcher event]
                             (if (and (vector? matcher) (= :scoped/even? (first matcher)))
                               (let [v (get event (second matcher))]
                                 (and (integer? v) (even? v)))
                               (match/matches? matcher event)))
                           (matcher-problem [_ matcher]
                             (if (and (vector? matcher) (= :scoped/even? (first matcher)))
                               (when (not= (count matcher) 2)
                                 {:reason :invalid-arity :op :scoped/even? :matcher matcher})
                               (match-proto/matcher-problem match/default-matcher matcher))))]
      (is (nil? (match/where-map-problem {:ev [:scoped/even? :n]}
                                         {:event-matcher scoped-matcher})))
      (is (= :invalid-arity
             (:reason (match/where-map-problem {:ev [:scoped/even? :n :extra]}
                                               {:event-matcher scoped-matcher}))))
      (is (= :unknown-matcher-op
             (:reason (match/where-map-problem {:ev [:scoped/even? :n]}))))
      (is (true? (match-internal/safe-matches? scoped-matcher [:scoped/even? :n] {:n 4} :bt :ev)))
      (is (false? (match-internal/safe-matches? scoped-matcher [:scoped/even? :n] {:n 3} :bt :ev)))))

  (testing "custom defmethod operators compose with built-in combinators"
    (let [m [:or [:> :amount 50000]
                 [::outside-cutoff? 17]]]
      (is (true? (match/valid-matcher? m)))
      (is (true? (match/matches? m {:amount 100 :submitted-hour-utc 18})))
      (is (false? (match/matches? m {:amount 100 :submitted-hour-utc 16})))
      (is (true? (match/matches? m {:amount 60000 :submitted-hour-utc 10})))))

  (testing "internal/safe-matches? coerces to boolean and wraps matcher exceptions with context"
    (is (true? (match-internal/safe-matches? match/default-matcher {:a 1} {:a 1 :b 2} nil nil)))
    (is (false? (match-internal/safe-matches? match/default-matcher {:a 2} {:a 1} nil nil)))
    (let [ex (try
               (match-internal/safe-matches? match/default-matcher
                                             [::exploding-matcher :internal]
                                             {:type :wire/send :amount 10}
                                             :compliance
                                             :wire/send)
               nil
               (catch #?(:clj Throwable :cljs :default) e e))]
      (is (some? ex))
      (is (= :compliance (:bthread (ex-data ex))))
      (is (= :wire/send (:event-type (ex-data ex))))
      (is (= [::exploding-matcher :internal] (:matcher (ex-data ex))))
      (is (= {:type :wire/send :amount 10} (:event (ex-data ex)))))
    (let [pred (match/where :wire/send [::exploding-matcher :via-where])
          ex (try
               (pred {:type :wire/send :amount 10})
               nil
               (catch #?(:clj Throwable :cljs :default) e e))]
      (is (some? ex))
      (is (= :wire/send (:event-type (ex-data ex))))
      (is (= [::exploding-matcher :via-where] (:matcher (ex-data ex))))
      (is (not (contains? (ex-data ex) :bthread))))))

(deftest any-of-and-combine-matchers
  (testing "any-of flattens nested :or trees and deduplicates preserving first-seen order (C4)"
    (is (nil? (match/any-of [])))
    (is (nil? (match/any-of nil)))
    (is (nil? (match/any-of [nil [:or]])))
    (is (= {:a 1} (match/any-of [{:a 1}])))
    (is (= {:a 1} (match/any-of [{:a 1} {:a 1}])))
    (is (= {:a 1} (match/any-of [[:or {:a 1} {:a 1}]])))
    (is (= [:or {:a 1} {:b 2} {:c 3}]
           (match/any-of [{:a 1}
                          [:or {:b 2} [:or {:a 1} {:c 3}]]
                          {:b 2}])))
    (is (= [:or [:= :x 1] [:= :x 2] [:= :x 3]]
           (match/combine-matchers [:or [:= :x 1] [:= :x 2]]
                                   [:or [:= :x 2] [:= :x 3]])))
    (is (= {:a 1} (match/combine-matchers {:a 1} {:a 1})))))

(deftest validation-and-problems
  (testing "valid matchers"
    (is (match/valid-matcher? {:a 1 :b {:c [:x :y]}}))
    (is (match/valid-matcher? [:= :a {:b 1}]))
    (is (match/valid-matcher? [:= :hazmat]))
    (is (match/valid-matcher? [:contains? :a]))
    (is (match/valid-matcher? [:< :n 10]))
    (is (match/valid-matcher? [:< 10]))
    (is (match/valid-matcher? [:<= :n 10.5]))
    (is (match/valid-matcher? [:<= 10.5]))
    (is (match/valid-matcher? [:> :n ##-Inf]))
    (is (match/valid-matcher? [:> 0]))
    (is (match/valid-matcher? [:>= :n ##Inf]))
    (is (match/valid-matcher? [:>= 0]))
    (is (match/valid-matcher? [:member? :status #{:a :b}]))
    (is (match/valid-matcher? [:member? :status [:a :b]]))
    (is (match/valid-matcher? [:member? #{:a :b}]))
    (is (match/valid-matcher? [:member? [:a nil]]))
    (is (match/valid-matcher? [:and]))
    (is (match/valid-matcher? [:or {:a 1} [:not [:= :b 2]]]))
    (is (match/valid-matcher? [:if {:a 1} [:> :x 0] [:< :x 0]]))
    (is (match/valid-matcher? [:at [:a :b] {:c 1}]))
    (is (match/valid-matcher? [:some :xs {:ok? true}]))
    (is (match/valid-matcher? [:some :tags [:= :hazmat]]))
    (is (match/valid-matcher? [:every :xs [:> :n 0]]))
    (is (match/valid-matcher? [:every :scores [:>= 0]]))
    (is (match/valid-matcher? [::outside-cutoff? 17])))

  (testing "invalid matchers are rejected with structured problem details"
    (is (= :invalid-matcher-type (:reason (match/matcher-problem (fn [_] true)))))
    (is (= :invalid-matcher-type (:reason (match/matcher-problem nil))))
    (is (= :invalid-matcher-type (:reason (match/matcher-problem :not-a-matcher))))
    (is (= :fn-in-matcher (:reason (match/matcher-problem {:a (fn [_] true)}))))
    (is (= :empty-matcher-vector (:reason (match/matcher-problem []))))
    (is (= :unknown-matcher-op (:reason (match/matcher-problem [:nope :a 1]))))
    (is (= :unknown-matcher-op (:reason (match/matcher-problem [:default :a 1]))))
    (is (= :unknown-matcher-op (:reason (match/matcher-problem [:pavlov/submap {:a 1}]))))
    (is (= :unknown-matcher-op (:reason (match/matcher-problem [nil :a]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:=]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:= :a :b :c]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:contains? :a :b]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:>]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:> :a 1 2]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:member?]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:member? :a #{:x} :extra]))))
    (is (= :invalid-member-coll (:reason (match/matcher-problem [:member? :status {:a 1}]))))
    (is (= :invalid-member-coll (:reason (match/matcher-problem [:member? :status :shipped]))))
    (is (= :invalid-member-coll (:reason (match/matcher-problem [:member? {:a 1}]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:not :a :b]))))
    (is (= :invalid-arity (:reason (match/matcher-problem [:if {:a 1} {:b 2}]))))
    (is (= :invalid-numeric-bound (:reason (match/matcher-problem [:> :amount "10"]))))
    (is (= :invalid-numeric-bound (:reason (match/matcher-problem [:> :amount ##NaN]))))
    (is (= :invalid-numeric-bound (:reason (match/matcher-problem [:> "10"]))))
    (is (= :invalid-numeric-bound (:reason (match/matcher-problem [:< ##NaN]))))
    (is (= :invalid-at-path (:reason (match/matcher-problem [:at :order {:a 1}]))))
    (is (= :invalid-at-path (:reason (match/matcher-problem [:at [] {:a 1}]))))
    (is (= :invalid-sub-matcher (:reason (match/matcher-problem [:and {:a 1} [:nope]]))))
    (is (= :invalid-sub-matcher (:reason (match/matcher-problem [:at [:a] (fn [_] true)]))))
    (is (= :invalid-sub-matcher (:reason (match/matcher-problem [:some :xs [:> :n "bad"]]))))
    (is (= :fn-in-matcher (:reason (match/matcher-problem [::outside-cutoff? (fn [_] true)])))))

  (testing "non-value-equal Pattern/RegExp and IDeref values are rejected everywhere (B7)"
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem {:code (re-pattern "^ERR")}))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem [:= :code (re-pattern "^ERR")]))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem [::outside-cutoff? (re-pattern "^ERR")]))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem {:ref (atom 1)}))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem [:= :ref (volatile! 1)]))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem [:member? :refs [(atom 1)]]))))
    (is (= :non-value-equal-in-matcher
           (:reason (match/matcher-problem (->ThresholdMatcher :amount (atom 10))))))
    #?(:clj
       (do
         (is (= :non-value-equal-in-matcher
                (:reason (match/matcher-problem {:r (ref 1)}))))
         (is (= :non-value-equal-in-matcher
                (:reason (match/matcher-problem {:a (agent 1)}))))
         (is (= :non-value-equal-in-matcher
                (:reason (match/matcher-problem {:d (delay 1)}))))
         (is (= :non-value-equal-in-matcher
                (:reason (match/matcher-problem {:p (promise)})))))))

  (testing "any-of preserves malformed sub-matchers so runtime validation still catches them"
    (is (= [:or {:a 1} [:not]]
           (match/any-of [{:a 1} [:not]])))
    (is (= :invalid-sub-matcher
           (:reason (match/matcher-problem (match/any-of [{:a 1} [:not]]))))))

  (testing "custom defmethod matcher-problem validates custom operators and combinators"
    (is (match/valid-matcher? [::validated-cutoff? 17]))
    (is (= :invalid-arity (:reason (match/matcher-problem [::validated-cutoff?]))))
    (is (= :invalid-cutoff-hour (:reason (match/matcher-problem [::validated-cutoff? "17"]))))

    (is (match/valid-matcher? [::xor {:a 1} {:b 2}]))
    (is (true? (match/matches? [::xor {:a 1} {:b 2}] {:a 1})))
    (is (false? (match/matches? [::xor {:a 1} {:b 2}] {:a 1 :b 2})))
    (is (= :invalid-arity (:reason (match/matcher-problem [::xor {:a 1}]))))
    (let [problem (match/matcher-problem [:and {:a 1} [::xor {:b 2} [:nope :x]]])]
      (is (= :invalid-sub-matcher (:reason problem)))
      (is (= :invalid-sub-matcher (get-in problem [:cause :reason])))
      (is (= :unknown-matcher-op (get-in problem [:cause :cause :reason])))))

  (testing "where-map-problem and validate-where-map! enforce scalar event-type keys (B5)"
    (is (nil? (match/where-map-problem nil)))
    (is (nil? (match/where-map-problem {})))
    (is (nil? (match/where-map-problem {:ev {:a 1}})))
    (is (= :where-must-be-map (:reason (match/where-map-problem #{:ev}))))
    (is (= :where-must-be-map (:reason (match/where-map-problem (->UnregisteredRecordMatcher :ev)))))
    #?(:squint
       (do
         (is (= :invalid-event-type-key
                (:reason (match/where-map-problem (js/Map. [[{:type :resp} {:id 1}]])))))
         (is (= :invalid-event-type-key
                (:reason (match/where-map-problem (js/Map. [[[:a :b] {:id 1}]])))))
         (is (= :invalid-event-type-key
                (:reason (match/where-map-problem (js/Map. [[nil {:a 1}]])))))
         (is (= :invalid-event-type-key
                (:reason (match/where-map-problem (js/Map. [[(->LookupOnlyEvent :resp {:id 1}) {:id 1}]]))))))
       :default
       (do
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {nil {:a 1}}))))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {{:type :resp} {:id 1}}))))
         (is (nil? (match/where-map-problem {[:a :b] {:id 1}})))
         (is (nil? (match/where-map-problem {#{:a} {:id 1}})))
         (is (nil? (match/where-map-problem {'(:a) {:id 1}})))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {[:a (fn [_] true)] {:id 1}}))))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {[:a (atom :ev)] {:id 1}}))))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {(fn [_] true) {:id 1}}))))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {(atom :ev) {:id 1}}))))
         (is (= :invalid-event-type-key (:reason (match/where-map-problem {(re-pattern "ev") {:id 1}}))))
         (is (= :invalid-event-type-key
                (:reason (match/where-map-problem {(->LookupOnlyEvent :resp {:id 1}) {:id 1}}))))))
    (is (= :unknown-matcher-op (:reason (match/where-map-problem {:ev [:bad]}))))
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo :squint js/Error :cljs ExceptionInfo)
                 (match/validate-where-map! {:ev [:bad]} {:source :test})))))

(deftest match-where-predicate-helper
  (testing "returns a validated predicate function matching event type and payload"
    (let [pred (match/where :account/withdraw {:account-id "acct-99"})]
      (is (fn? pred))
      (is (true? (pred {:type :account/withdraw :account-id "acct-99" :amount 250})))
      (is (false? (pred {:type :account/withdraw :account-id "acct-42" :amount 250})))
      (is (false? (pred {:type :account/deposit :account-id "acct-99" :amount 250})))
      (is (false? (pred :account/withdraw)))
      (is (false? (pred nil)))))

  #?(:squint nil
     :default
     (testing "supports vector event types without heuristic ambiguity"
       (let [pred (match/where [:x :wins] {:score 10})]
         (is (true? (pred {:type [:x :wins] :score 10 :board []})))
         (is (false? (pred {:type [:x :wins] :score 5})))
         (is (false? (pred {:type :x :score 10}))))))

  (testing "supports custom :event-matcher via opts"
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
          pred (match/where :order/submit [:custom/vip? :gold]
                            {:event-matcher custom-matcher})]
      (is (true? (pred {:type :order/submit :tier :gold})))
      (is (false? (pred {:type :order/submit :tier :silver})))))

  (testing "validates event-type and matcher eagerly"
    (doseq [[et m] [[nil {:a 1}]
                    [{:type :a} {:a 1}]
                    [:a [:> :x "not-a-number"]]
                    [:a [:unregistered/op 1]]
                    [:a (fn [_] true)]]]
      (is (thrown? #?(:clj clojure.lang.ExceptionInfo :squint js/Error :cljs ExceptionInfo)
                   (match/where et m))
          (str "Expected ex-info for: " (pr-str [et m]))))))

(deftest nil-matcher-can-be-extended-polymorphically
  (defmethod match/matches? nil [_ _] true)
  (try
    (is (true? (match/matches? nil :bare-event)))
    (is (true? (match/matches? nil {:type :ev})))
    (is (nil? (match/matcher-problem nil)))
    (finally
      (remove-method match/matches? nil))))

(deftest malformed-at-and-set-lookup-cross-platform-consistency
  (testing "direct matches? on malformed :at paths returns false without throwing"
    (is (false? (match/matches? [:at :foo [:= 1]] {:foo 1})))
    (is (false? (match/matches? [:at [] {:a 1}] {:a 1}))))
  (testing "sets are not treated as field-lookupable targets on CLJ, CLJS, or Squint"
    (is (false? (match/matches? [:at [:tags] [:= :a :a]] {:tags #{:a}})))
    (is (false? (match/matches? [:at [:tags :a] [:= :a]] {:tags #{:a}})))
    (is (true? (match/matches? [:at [:tags] [:contains? :a]] {:tags #{:a}})))))
