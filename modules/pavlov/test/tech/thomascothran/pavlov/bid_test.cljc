(ns tech.thomascothran.pavlov.bid-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :squint [cljs.test :refer [deftest is testing]]
               :cljs [cljs.test :refer-macros [deftest is testing]])
            [tech.thomascothran.pavlov.bid :as bid]
            [tech.thomascothran.pavlov.bid.proto :as proto]))

(defrecord LegacyBid [req waits blk children hot? prio]
  proto/Bid
  (request [_] req)
  (wait-on [_] waits)
  (block [_] blk)
  (bthreads [_] children)
  (hot [_] hot?)
  (priority [_] prio))

(defrecord LegacyFieldBid [req wait-where block-where]
  proto/Bid
  (request [_] req)
  (wait-on [_] #{})
  (block [_] #{})
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] nil))

(defrecord CustomBid [req waits blk wait-w block-w children hot? prio]
  proto/Bid
  (request [_] req)
  (wait-on [_] waits)
  (block [_] blk)
  (bthreads [_] children)
  (hot [_] hot?)
  (priority [_] prio)
  proto/ConditionalBid
  (wait-where [_] wait-w)
  (block-where [_] block-w))

(deftest bid->map-handles-nil
  (is (nil? (bid/->map nil)))
  (is (nil? (bid/->map nil {:priority 5})))
  (is (nil? (proto/wait-where nil)))
  (is (nil? (proto/block-where nil))))

(deftest bid->map-normalizes-plain-maps
  (testing "minimal map includes canonical keys and omits nil optional keys"
    (let [m (bid/->map {:request #{:a}})]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             m))
      (is (not (contains? m :wait-where)))
      (is (not (contains? m :block-where)))
      (is (not (contains? m :bthreads)))
      (is (not (contains? m :hot)))
      (is (not (contains? m :priority)))))

  (testing "empty map normalizes to empty canonical sets"
    (is (= {:request #{}
            :wait-on #{}
            :block #{}}
           (bid/->map {}))))

  (testing "explicit nil optional keys are omitted"
    (let [m (bid/->map {:request #{:a}
                        :bthreads nil
                        :hot nil
                        :priority nil})]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             m))
      (is (not (contains? m :bthreads)))
      (is (not (contains? m :hot)))
      (is (not (contains? m :priority)))))

  (testing "waited-events strips requested events from :wait-on"
    (is (= {:request #{:a}
            :wait-on #{:b}
            :block #{}}
           (bid/->map {:request #{:a}
                       :wait-on #{:a :b}})))
    (is (= {:request [:a :b]
            :wait-on #{:c}
            :block #{}}
           (bid/->map {:request [:a :b]
                       :wait-on #{:a :c}}))))

  (testing "non-nil optional keys including false and 0 are preserved"
    (let [child {:request #{:child}}]
      (is (= {:request #{:a}
              :wait-on #{:w}
              :block #{:blk}
              :bthreads {:c child}
              :hot false
              :priority 0}
             (bid/->map {:request #{:a}
                         :wait-on #{:w}
                         :block #{:blk}
                         :bthreads {:c child}
                         :hot false
                         :priority 0})))
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}
              :hot true
              :priority 10}
             (bid/->map {:request #{:a}
                         :hot true
                         :priority 10})))))

  (testing "explicit nil collection keys default to empty sets"
    (let [m {:request nil :wait-on nil :block nil}]
      (is (= #{} (proto/request m)))
      (is (= #{} (proto/wait-on m)))
      (is (= #{} (proto/block m)))
      (is (= {:request #{}
              :wait-on #{}
              :block #{}}
             (bid/->map m)))))

  (testing "2-arity applies overrides with canonical defaults"
    (is (= {:request #{:a}
            :wait-on #{}
            :block #{}
            :priority 5}
           (bid/->map {:request #{:a}} {:priority 5})))
    (is (= {:request #{:a}
            :wait-on #{}
            :block #{}
            :priority 10}
           (bid/->map {:request #{:a} :priority 2} {:priority 10})))
    (is (= {:request #{:a}
            :wait-on #{}
            :block #{}}
           (bid/->map {:request #{:a}} nil)))
    (let [cleared (bid/->map {:request #{:a} :wait-on #{:w} :priority 2 :hot true}
                             {:request nil :wait-on nil :block nil :priority nil :hot nil})]
      (is (= {:request #{}
              :wait-on #{}
              :block #{}}
             cleared))
      (is (not (contains? cleared :priority)))
      (is (not (contains? cleared :hot))))))

(deftest legacy-5-1-bid-defrecord-without-conditional-bid
  (testing "defrecord implementing only proto/Bid returns nil for ConditionalBid methods"
    (let [legacy (->LegacyBid #{:a} #{:w} #{:blk} {:c {:request #{:c}}} true 5)
          m (bid/->map legacy)]
      (is (nil? (proto/wait-where legacy)))
      (is (nil? (proto/block-where legacy)))
      (is (= {:request #{:a}
              :wait-on #{:w}
              :block #{:blk}
              :bthreads {:c {:request #{:c}}}
              :hot true
              :priority 5}
             m))
      (is (not (contains? m :wait-where)))
      (is (not (contains? m :block-where)))
      (is (= {:request #{:a}
              :wait-on #{:w :extra}
              :block #{:blk}
              :bthreads {:c {:request #{:c}}}
              :hot true
              :priority 5}
             (bid/update legacy :wait-on conj :extra)))
      (is (= {:request #{:a}
              :wait-on #{:w}
              :block #{:blk}
              :wait-where {:ev {:id 1}}
              :bthreads {:c {:request #{:c}}}
              :hot true
              :priority 5}
             (bid/update legacy :wait-where (constantly {:ev {:id 1}}))))))

  (testing "defrecord implementing only proto/Bid does not leak fields named wait-where/block-where"
    (let [legacy-fields (->LegacyFieldBid #{:a} {:w {:id 1}} {:b {:id 2}})
          m (bid/->map legacy-fields)]
      (is (nil? (proto/wait-where legacy-fields)))
      (is (nil? (proto/block-where legacy-fields)))
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             m))
      (is (not (contains? m :wait-where)))
      (is (not (contains? m :block-where))))))

(deftest legacy-5-1-bid-reify-without-conditional-bid
  (let [legacy-reify (reify proto/Bid
                       (request [_] #{:r})
                       (wait-on [_] #{:w})
                       (block [_] #{:blk})
                       (bthreads [_] {:child {:request #{:c}}})
                       (hot [_] true)
                       (priority [_] 3))
        m (bid/->map legacy-reify)]
    (is (nil? (proto/wait-where legacy-reify)))
    (is (nil? (proto/block-where legacy-reify)))
    (is (= {:request #{:r}
            :wait-on #{:w}
            :block #{:blk}
            :bthreads {:child {:request #{:c}}}
            :hot true
            :priority 3}
           m))
    (is (not (contains? m :wait-where)))
    (is (not (contains? m :block-where)))
    (is (= {:request #{:r}
            :wait-on #{:w :more}
            :block #{:blk}
            :bthreads {:child {:request #{:c}}}
            :hot true
            :priority 3}
           (bid/update legacy-reify :wait-on conj :more)))))

(deftest bid->map-normalizes-defrecord-bids
  (let [minimal (->CustomBid #{:a} #{:w} #{:blk} nil nil nil nil nil)
        full (->CustomBid #{:a} #{:w} #{:blk}
                          {:ev {:id 1}} {:blk-ev [:> :n 10]}
                          {:c {:request #{:c}}} true 7)]
    (is (nil? (proto/wait-where minimal)))
    (is (nil? (proto/block-where minimal)))
    (is (= {:ev {:id 1}} (proto/wait-where full)))
    (is (= {:blk-ev [:> :n 10]} (proto/block-where full)))
    (is (= {:request #{:a}
            :wait-on #{:w}
            :block #{:blk}}
           (bid/->map minimal)))
    (is (= {:request #{:a}
            :wait-on #{:w}
            :block #{:blk}
            :priority 3}
           (bid/->map minimal {:priority 3})))
    (is (= {:request #{:a}
            :wait-on #{:w}
            :block #{:blk}
            :wait-where {:ev {:id 1}}
            :block-where {:blk-ev [:> :n 10]}
            :bthreads {:c {:request #{:c}}}
            :hot true
            :priority 7}
           (bid/->map full)))
    (is (= {:ev {:id 1} :ev2 {:id 2}}
           (:wait-where (bid/update full :wait-where assoc :ev2 {:id 2}))))
    (is (= {:blk-ev [:> :n 10] :blk2 {:x 1}}
           (:block-where (bid/update full :block-where assoc :blk2 {:x 1}))))
    #?(:squint nil
       :default (is (not (record? (bid/->map full)))))))

(deftest bid->map-normalizes-reify-bids
  (let [all-nil (reify proto/Bid
                  (request [_] nil)
                  (wait-on [_] nil)
                  (block [_] nil)
                  (bthreads [_] nil)
                  (hot [_] nil)
                  (priority [_] nil))
        nil-record (->CustomBid nil nil nil nil nil nil nil nil)
        minimal (reify proto/Bid
                  (request [_] #{:r})
                  (wait-on [_] nil)
                  (block [_] #{})
                  (bthreads [_] nil)
                  (hot [_] nil)
                  (priority [_] nil)
                  proto/ConditionalBid
                  (wait-where [_] {})
                  (block-where [_] {}))
        full (reify proto/Bid
               (request [_] #{:r})
               (wait-on [_] #{:w})
               (block [_] #{:blk})
               (bthreads [_] {:child {:request #{:c}}})
               (hot [_] false)
               (priority [_] -5)
               proto/ConditionalBid
               (wait-where [_] {:w {:id 1}})
               (block-where [_] {:b {:blocked? true}}))]
    (is (= {:request #{}
            :wait-on #{}
            :block #{}}
           (bid/->map all-nil)))
    (is (= #{} (proto/request (bid/->map all-nil))))
    (is (= #{} (proto/wait-on (bid/->map all-nil))))
    (is (= #{} (proto/block (bid/->map all-nil))))
    (is (= {:request #{}
            :wait-on #{}
            :block #{}}
           (bid/->map nil-record)))
    (is (= {:request #{:r}
            :wait-on #{}
            :block #{}}
           (bid/->map minimal)))
    (is (= {:request #{:r}
            :wait-on #{}
            :block #{}
            :priority 4}
           (bid/->map minimal {:priority 4})))
    (is (= {:request #{:r}
            :wait-on #{:w}
            :block #{:blk}
            :wait-where {:w {:id 1}}
            :block-where {:b {:blocked? true}}
            :bthreads {:child {:request #{:c}}}
            :hot false
            :priority -5}
           (bid/->map full)))))

(deftest map-variants-implement-bid-and-conditional-bid
  (testing "large hash-map (PersistentHashMap) supports Bid and ConditionalBid"
    (let [m (hash-map :request #{:a}
                      :wait-on #{:a :w}
                      :block #{:blk}
                      :wait-where {:b {:id 1}}
                      :block-where {:c {:id 2}}
                      :bthreads {:child {:request #{:d}}}
                      :hot true
                      :priority 4
                      :extra-1 1
                      :extra-2 2)]
      (is (= #{:a} (proto/request m)))
      (is (= #{:w} (proto/wait-on m)))
      (is (= #{:blk} (proto/block m)))
      (is (= {:b {:id 1}} (proto/wait-where m)))
      (is (= {:c {:id 2}} (proto/block-where m)))
      (is (= {:request #{:a}
              :wait-on #{:w}
              :block #{:blk}
              :wait-where {:b {:id 1}}
              :block-where {:c {:id 2}}
              :bthreads {:child {:request #{:d}}}
              :hot true
              :priority 4}
             (bid/->map m)))))

  #?(:squint nil
     :default
     (testing "sorted-map (PersistentTreeMap) supports Bid and ConditionalBid"
       (let [sm (sorted-map :request #{:a}
                            :wait-on #{:a :w}
                            :block #{:blk}
                            :wait-where {:b {:id 1}}
                            :block-where {:c {:id 2}}
                            :hot false
                            :priority 9)]
         (is (= #{:a} (proto/request sm)))
         (is (= #{:w} (proto/wait-on sm)))
         (is (= #{:blk} (proto/block sm)))
         (is (= {:b {:id 1}} (proto/wait-where sm)))
         (is (= {:c {:id 2}} (proto/block-where sm)))
         (is (= false (proto/hot sm)))
         (is (= 9 (proto/priority sm)))
         (is (= {:request #{:a}
                 :wait-on #{:w}
                 :block #{:blk}
                 :wait-where {:b {:id 1}}
                 :block-where {:c {:id 2}}
                 :hot false
                 :priority 9}
                (bid/->map sm)))
         (is (= {:b {:id 1} :b2 {:id 3}}
                (:wait-where (bid/update sm :wait-where assoc :b2 {:id 3})))))))

  #?(:squint nil
     :cljs
     (testing "CLJS ObjMap supports Bid and ConditionalBid"
       (let [om (cljs.core/obj-map :request #{:a}
                                   :wait-where {:b {:id 1}}
                                   :block-where {:c {:id 2}}
                                   :priority 2)]
         (is (= #{:a} (proto/request om)))
         (is (= #{} (proto/wait-on om)))
         (is (= #{} (proto/block om)))
         (is (= {:b {:id 1}} (proto/wait-where om)))
         (is (= {:c {:id 2}} (proto/block-where om)))
         (is (= 2 (proto/priority om)))
         (is (= {:request #{:a}
                 :wait-on #{}
                 :block #{}
                 :wait-where {:b {:id 1}}
                 :block-where {:c {:id 2}}
                 :priority 2}
                (bid/->map om)))))))

(deftest bid-update-transforms-canonical-bid-maps
  (testing "returns nil on nil bid"
    (is (nil? (bid/update nil :wait-on conj :a))))

  (testing "updates plain maps after waited-events normalization"
    (is (= {:request #{:a}
            :wait-on #{:b :c}
            :block #{}}
           (bid/update {:request #{:a} :wait-on #{:a :b}}
                       :wait-on conj :c)))
    (is (= {:request #{:a}
            :wait-on #{:x :y :b}
            :block #{}
            :hot true
            :priority 5}
           (bid/update {:request #{:a} :wait-on #{:b} :hot true :priority 5}
                       :wait-on #(into #{:x :y} %))))
    (is (= {:request #{:a}
            :wait-on #{}
            :block #{}
            :priority 6}
           (bid/update {:request #{:a} :priority 1}
                       :priority + 2 3))))

  (testing "updates custom defrecord Bid"
    (let [custom (->CustomBid #{:a} #{:w} #{:blk} nil nil {:c {:request #{:c}}} true 2)]
      (is (= {:request #{:a}
              :wait-on #{:w :extra}
              :block #{:blk}
              :bthreads {:c {:request #{:c}}}
              :hot true
              :priority 2}
             (bid/update custom :wait-on (fnil conj #{}) :extra)))))

  (testing "updates reify Bid including nil wait-on without requiring fnil"
    (let [reified (reify proto/Bid
                    (request [_] #{:r})
                    (wait-on [_] nil)
                    (block [_] #{:blk})
                    (bthreads [_] nil)
                    (hot [_] true)
                    (priority [_] nil))]
      (is (= {:request #{:r}
              :wait-on #{:ev}
              :block #{:blk}
              :hot true}
             (bid/update reified :wait-on conj :ev)))
      (is (= {:request #{:r}
              :wait-on #{:a :b}
              :block #{:blk}
              :hot true}
             (bid/update reified :wait-on #(into #{:a :b} %))))))

  (testing "preserves and omits :wait-where and :block-where"
    (let [with-where (bid/->map {:request #{:a}
                                 :wait-where {:w {:id 1}}
                                 :block-where {:b [:> :n 5]}})]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}
              :wait-where {:w {:id 1}}
              :block-where {:b [:> :n 5]}}
             with-where)))
    (let [empty-where (bid/->map {:request #{:a}
                                  :wait-where {}
                                  :block-where nil})]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             empty-where))
      (is (not (contains? empty-where :wait-where)))
      (is (not (contains? empty-where :block-where))))
    (let [updated (bid/update {:request #{:a}
                               :wait-where {:w {:id 1}}}
                              :wait-where assoc :w2 {:id 2})
          cleared (bid/update updated :wait-where (constantly {}))]
      (is (= {:w {:id 1} :w2 {:id 2}} (:wait-where updated)))
      (is (not (contains? cleared :wait-where)))))

  (testing "preserves canonical defaults when update produces nil"
    (let [cleared-prio (bid/update {:request #{:a} :priority 5}
                                   :priority (constantly nil))]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             cleared-prio))
      (is (not (contains? cleared-prio :priority))))
    (is (= {:request #{}
            :wait-on #{}
            :block #{}}
           (bid/update {:request #{:a}} :request (constantly nil))))))
