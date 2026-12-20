(ns tech.thomascothran.pavlov.bid-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :squint [cljs.test :refer [deftest is testing]]
               :cljs [cljs.test :refer-macros [deftest is testing]])
            [tech.thomascothran.pavlov.bid :as bid]
            [tech.thomascothran.pavlov.bid.proto :as proto]))

(defrecord CustomBid [req waits blk children hot? prio]
  proto/Bid
  (request [_] req)
  (wait-on [_] waits)
  (block [_] blk)
  (bthreads [_] children)
  (hot [_] hot?)
  (priority [_] prio))

(deftest bid->map-handles-nil
  (is (nil? (bid/->map nil)))
  (is (nil? (bid/->map nil {:priority 5}))))

(deftest bid->map-normalizes-plain-maps
  (testing "minimal map includes canonical keys and omits nil optional keys"
    (let [m (bid/->map {:request #{:a}})]
      (is (= {:request #{:a}
              :wait-on #{}
              :block #{}}
             m))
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

(deftest bid->map-normalizes-defrecord-bids
  (let [minimal (->CustomBid #{:a} #{:w} #{:blk} nil nil nil)
        full (->CustomBid #{:a} #{:w} #{:blk} {:c {:request #{:c}}} true 7)]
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
            :bthreads {:c {:request #{:c}}}
            :hot true
            :priority 7}
           (bid/->map full)))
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
        nil-record (->CustomBid nil nil nil nil nil nil)
        minimal (reify proto/Bid
                  (request [_] #{:r})
                  (wait-on [_] nil)
                  (block [_] #{})
                  (bthreads [_] nil)
                  (hot [_] nil)
                  (priority [_] nil))
        full (reify proto/Bid
               (request [_] #{:r})
               (wait-on [_] #{:w})
               (block [_] #{:blk})
               (bthreads [_] {:child {:request #{:c}}})
               (hot [_] false)
               (priority [_] -5))]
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
            :bthreads {:child {:request #{:c}}}
            :hot false
            :priority -5}
           (bid/->map full)))))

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
    (let [custom (->CustomBid #{:a} #{:w} #{:blk} {:c {:request #{:c}}} true 2)]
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
