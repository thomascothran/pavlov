(ns tech.thomascothran.pavlov.bprogram.where-index-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing]])
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            #?(:clj [tech.thomascothran.pavlov.event.match.internal :as match-internal])
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]))

(deftest index-kv-classification
  (testing "flat scalar plain maps and 2-arg := extract canonical [k v]"
    (is (= [:request-id "req-1"]
           (where-index/index-kv {:request-id "req-1"})))
    (is (= [:n 42]
           (where-index/index-kv {:n 42})))
    (is (= [:ok? true]
           (where-index/index-kv {:ok? true})))
    (is (= [:request-id 7]
           (where-index/index-kv [:= :request-id 7])))
    (is (= [:id 1]
           (where-index/index-kv {:nested {:a 2} :id 1})))
    (is (= (where-index/index-kv {:b 2 :a 1})
           (where-index/index-kv {:a 1 :b 2}))))

  (testing "general matchers return nil and live in :general"
    (is (nil? (where-index/index-kv {})))
    (is (nil? (where-index/index-kv {:error nil})))
    (is (nil? (where-index/index-kv {:a {:b 1}})))
    (is (nil? (where-index/index-kv [:> :amount 10000])))
    (is (nil? (where-index/index-kv [:or {:id 1} {:id 2}])))
    (is (nil? (where-index/index-kv [:= :id nil])))
    (is (nil? (where-index/index-kv [:= 42])))))

(deftest by-kv-and-general-matching-semantics
  (testing "flat maps, multi-key maps, 2-arg :=, and general matchers all match accurately"
    (let [bids {:flat {:wait-where {:ev {:req-id 1}}}
                :multi {:wait-where {:ev {:req-id 1 :status :ok}}}
                :eq2 {:wait-where {:ev [:= :req-id 2]}}
                :range {:wait-where {:ev [:> :amount 100]}}
                :nested {:wait-where {:ev {:meta {:env :prod}}}}
                :nil-val {:wait-where {:ev {:error nil}}}
                :empty-map {:wait-where {:ev {}}}}
          idx (where-index/index-from-bids bids :wait-where)]
      (is (= #{:flat :multi :nil-val :empty-map}
             (set (where-index/matching-bthreads
                   idx :ev {:type :ev :req-id 1 :status :ok} nil))))
      (is (= #{:flat :nil-val :empty-map}
             (set (where-index/matching-bthreads
                   idx :ev {:type :ev :req-id 1 :status :err} nil))))
      (is (= #{:eq2 :range :nested :empty-map}
             (set (where-index/matching-bthreads
                   idx :ev {:type :ev :req-id 2 :amount 500 :meta {:env :prod} :error :boom} nil))))
      (is (true? (where-index/any-match? idx :ev {:type :ev :req-id 2} nil)))
      (is (false? (where-index/any-match? idx :other {:type :other :req-id 1} nil)))
      (is (nil? (where-index/matching-bthreads idx :other {:type :other :req-id 1} nil)))))

  (testing "skip-set skips already-notified bthreads"
    (let [idx (where-index/index-from-bids
               {:a {:wait-where {:ev {:id 1}}}
                :b {:wait-where {:ev {:id 1}}}}
               :wait-where)]
      (is (= [:b]
             (where-index/matching-bthreads idx :ev {:type :ev :id 1} nil #{:a})))
      (is (nil?
           (where-index/matching-bthreads idx :ev {:type :ev :id 1} nil #{:a :b})))))

  (testing "2-arg := works on vector events while plain maps do not match vectors"
    (let [idx (where-index/index-from-bids
               {:vec-eq {:wait-where {:ev [:= 0 :ev]}}
                :map-m {:wait-where {:ev {0 :ev}}}}
               :wait-where)]
      (is (= [:vec-eq]
             (where-index/matching-bthreads idx :ev [:ev :payload] nil))))))

(deftest incremental-update-and-empty-map-pruning
  (testing "add, update, and retire prune all empty maps back to empty-index"
    (let [b0 {:w1 {:wait-where {:ev {:id 1}}}
              :w2 {:wait-where {:ev {:id 2}}}
              :g1 {:wait-where {:ev [:> :n 10]}}}
          idx0 (where-index/index-from-bids b0 :wait-where)
          b1 {:w1 {:wait-where {:ev {:id 3}}}
              :w2 {:wait-where {:ev {:id 2}}}}
          idx1 (where-index/update-index idx0 b0 b1 #{:w1 :g1} :wait-where)]
      (is (nil? (where-index/matching-bthreads idx1 :ev {:type :ev :id 1} nil)))
      (is (= [:w2] (where-index/matching-bthreads idx1 :ev {:type :ev :id 2} nil)))
      (is (= [:w1] (where-index/matching-bthreads idx1 :ev {:type :ev :id 3} nil)))
      (is (nil? (where-index/matching-bthreads idx1 :ev {:type :ev :n 99} nil)))
      (let [idx2 (where-index/update-index idx1 b1 {} #{:w1 :w2} :wait-where)]
        (is (= (where-index/empty-index) idx2))
        (is (false? (where-index/any-match? idx2 :ev {:type :ev :id 2} nil)))))))

(deftest scalar-type-isolation-and-prototype-key-safety
  (testing "numeric 1 vs string \"1\", boolean true vs \"true\", and Object.prototype keys"
    (let [bids {:num1 {:wait-where {:ev {:k 1}}}
                :str1 {:wait-where {:ev {:k "1"}}}
                :bool-t {:wait-where {:ev {:k true}}}
                :str-t {:wait-where {:ev {:k "true"}}}
                :proto-ts {:wait-where {:ev {:k "toString"}}}
                :proto-ctor {:wait-where {:ev {:k "constructor"}}}}
          idx (where-index/index-from-bids bids :wait-where)]
      (is (= [:num1] (where-index/matching-bthreads idx :ev {:type :ev :k 1} nil)))
      (is (= [:str1] (where-index/matching-bthreads idx :ev {:type :ev :k "1"} nil)))
      (is (= [:bool-t] (where-index/matching-bthreads idx :ev {:type :ev :k true} nil)))
      (is (= [:str-t] (where-index/matching-bthreads idx :ev {:type :ev :k "true"} nil)))
      (is (= [:proto-ts] (where-index/matching-bthreads idx :ev {:type :ev :k "toString"} nil)))
      (is (= [:proto-ctor] (where-index/matching-bthreads idx :ev {:type :ev :k "constructor"} nil)))
      (is (nil? (where-index/matching-bthreads idx :ev {:type :ev :other 1} nil)))
      (let [empty-again (where-index/update-index idx bids {} (keys bids) :wait-where)]
        (is (= (where-index/empty-index) empty-again))))))

(deftest custom-event-matcher-bypasses-default-kv-pruning
  (testing "custom EventMatcher evaluates all matchers for event-type even when :by-kv differs"
    (let [eval-count (atom 0)
          ;; Custom matcher treats {:id "ABC"} as case-insensitive string equality
          ci-matcher (reify match-proto/EventMatcher
                       (matches? [_ matcher event]
                         (swap! eval-count inc)
                         (and (map? matcher)
                              (= (some-> (:id matcher) .toLowerCase)
                                 (some-> (:id event) .toLowerCase))))
                       (matcher-problem [_ _] nil))
          idx (where-index/index-from-bids
               {:w1 {:wait-where {:ev {:id "ABC"}}}
                :w2 {:wait-where {:ev {:id "XYZ"}}}}
               :wait-where)]
      (is (= [:w1]
             (where-index/matching-bthreads idx :ev {:type :ev :id "abc"} ci-matcher)))
      (is (= 2 @eval-count))
      (is (true? (where-index/any-match? idx :ev {:type :ev :id "xyz"} ci-matcher))))))

(deftest scaling-200-parked-workers-is-o1
  (testing "200 parked {:request-id i} workers evaluate only the matching bucket"
    (let [n 200
          bids (into {}
                     (map (fn [i]
                            [(keyword (str "w-" i))
                             {:wait-where {:http/response {:request-id i}}}]))
                     (range n))
          idx (where-index/index-from-bids bids :wait-where)]
      #?(:clj
         (let [calls (atom 0)
               orig match-internal/safe-matches?]
           (with-redefs [match-internal/safe-matches?
                         (fn [& args]
                           (swap! calls inc)
                           (apply orig args))]
             (is (= [:w-42]
                    (where-index/matching-bthreads
                     idx :http/response {:type :http/response :request-id 42} nil)))
             (is (= 1 @calls) "matching hit evaluates safe-matches? once, not 200 times")
             (reset! calls 0)
             (is (nil? (where-index/matching-bthreads
                        idx :http/response {:type :http/response :request-id 999} nil)))
             (is (= 0 @calls) "non-matching key evaluates safe-matches? zero times")
             (reset! calls 0)
             (is (true? (where-index/any-match?
                         idx :http/response {:type :http/response :request-id 199} nil)))
             (is (= 1 @calls) "any-match? hit evaluates safe-matches? once"))))
      (is (= [:w-42]
             (where-index/matching-bthreads
              idx :http/response {:type :http/response :request-id 42} nil)))
      (is (nil? (where-index/matching-bthreads
                 idx :http/response {:type :http/response :request-id 999} nil)))
      (let [after-retire (where-index/update-index idx bids {} (keys bids) :wait-where)]
        (is (= (where-index/empty-index) after-retire))))))

#?(:clj
   (deftest jvm-float-double-hash-equivalence-beyond-array-map-threshold
     (testing "Float vs Double match accurately even when :by-kv promotes past 8 entries to PersistentHashMap"
       (let [extra-bids (into {}
                              (for [i (range 12)]
                                [(keyword (str "extra-" i))
                                 {:block-where {:tick {:x (double (+ 10 i))}}}]))
             bids-double-matcher (assoc extra-bids :target {:block-where {:tick {:x 1.5}}})
             idx-double (where-index/index-from-bids bids-double-matcher :block-where)
             bids-float-matcher (assoc extra-bids :target {:block-where {:tick {:x (float 1.5)}}})
             idx-float (where-index/index-from-bids bids-float-matcher :block-where)]
         (is (true? (where-index/any-match? idx-double :tick {:type :tick :x (float 1.5)} nil)))
         (is (= [:target] (where-index/matching-bthreads idx-double :tick {:type :tick :x (float 1.5)} nil)))
         (is (true? (where-index/any-match? idx-float :tick {:type :tick :x 1.5} nil)))
         (is (= [:target] (where-index/matching-bthreads idx-float :tick {:type :tick :x 1.5} nil)))
         (let [removed (where-index/update-index idx-float bids-float-matcher {} (keys bids-float-matcher) :block-where)]
           (is (= (where-index/empty-index) removed)))))))
