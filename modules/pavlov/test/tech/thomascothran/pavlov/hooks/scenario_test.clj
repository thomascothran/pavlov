(ns tech.thomascothran.pavlov.hooks.scenario-test
  "Runs clj-kondo with the exported config over snippets."
  (:require [clj-kondo.core :as clj-kondo]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private export-dir
  (-> (io/resource "clj-kondo.exports/tech.thomascothran/pavlov/config.edn")
      io/file .getParentFile .getAbsolutePath))

(defn- findings
  "What clj-kondo reports for `body`, with the linter at `level`, or left at
  its default when `level` is nil."
  [level body]
  (let [dir (.toFile (Files/createTempDirectory "pavlov-kondo" (make-array FileAttribute 0)))
        config-file (io/file dir "config.edn")]
    (try
      (spit config-file
            (pr-str (cond-> {:config-paths [export-dir]}
                      level (assoc :linters {:pavlov/scenario-closes-over-local
                                             {:level level}
                                             :pavlov/scenario-steps-not-literal
                                             {:level level}}))))
      (:findings
       (with-in-str (str "(ns example (:require [tech.thomascothran.pavlov.bthread :as b]))\n"
                         body)
         (clj-kondo/run! {:lint ["-"] :lang :clj :config-dir dir :cache false})))
      (finally
        (.delete config-file)
        (.delete dir)))))

(defn- closed-over
  "The locals reported in `body`, in source order."
  [body]
  (->> (findings :warning body)
       (filter #(= :pavlov/scenario-closes-over-local (:type %)))
       (sort-by (juxt :row :col))
       (mapv #(second (re-find #"closes over (\S+)\. " (:message %))))))

(deftest reports-locals-from-outside-the-step
  (testing "in a literal step"
    (is (= ["fact"]
           (closed-over "(defn f [fact]
                           (b/scenario [{:request #{{:type :saved :fact fact}}}]))"))))
  (testing "in a function step, even for a constant"
    (is (= ["table"]
           (closed-over "(defn f []
                           (let [table \"t\"]
                             (b/scenario [(fn [_] {:bid {:request #{table}}})])))"))))
  (testing "in an anonymous function literal"
    (is (= ["n"] (closed-over "(defn f [n] (b/scenario [#(assoc % :n n)]))"))))
  (testing "when it is called"
    (is (= ["g"] (closed-over "(defn f [g] (b/scenario [(fn [_] {:bid (g)})]))"))))
  (testing "in an :or default"
    (is (= ["fact"]
           (closed-over "(defn f [fact]
                           (b/scenario [(fn [{:keys [state] :or {state fact}}] {:bid state})]))"))))
  (testing "in the init of a binding that then shadows it"
    (is (= ["fact"]
           (closed-over "(defn f [fact]
                           (b/scenario [(fn [_] (let [fact fact] {:bid {:request #{fact}}}))]))")))))

(deftest accepts-locals-of-the-step-itself
  (doseq [[description body]
          {"state, under the same name"
           "(defn f [fact]
              (b/scenario [(fn [{{:keys [fact]} :state}] {:bid {:request #{fact}}})]
                          {:initial-state {:fact fact}}))"

           "the options map"
           "(defn f [stop] (b/scenario [{:wait-on #{:a}}] {:until #{stop}}))"

           "top-level vars"
           "(def busy #{:a}) (defn f [] (b/scenario [{:wait-on busy}]))"

           "let, for, and nested fn"
           "(defn f [x y z]
              (b/scenario [(fn [{:keys [state]}]
                             (let [x state
                                   ys (for [y x :let [z y]] [y z])]
                               {:bid {:request (into #{} (map (fn [z] [z x])) ys)}}))]
                          {:initial-state [x y z]}))"

           "quoted symbols"
           "(defn f [fact] (b/scenario [(fn [_] {:bid {:wait-on #{'fact}}})]
                                       {:initial-state fact}))"}]
    (testing description
      (is (= [] (closed-over body))))))

(deftest reports-steps-that-are-not-a-vector-in-the-call
  (let [reported (fn [body]
                   (->> (findings :warning body)
                        (filter #(= :pavlov/scenario-steps-not-literal (:type %)))
                        (mapv (juxt :row :col))))]
    (doseq [[description expected body]
            [["a local" [[2 29]] "(defn f [steps] (b/scenario steps))"]
             ["a top-level var" [[2 39]] "(def steps []) (defn f [] (b/scenario steps {}))"]
             ["a computed vector" [[2 25]] "(defn f [x] (b/scenario (into [] x)))"]
             ["a vector, with a function's name in it" []
              "(defn step [_] {}) (defn f [] (b/scenario [step {:wait-on #{:a}}]))"]
             ["a vector threaded into the call" []
              "(defn f [] (-> [{:wait-on #{:a}}] (b/scenario {})))"]]]
      (testing description
        (is (= expected (reported body)))))))

(deftest is-off-until-enabled-and-hides-nothing-else
  (let [body "(defn f [fact] (b/scenario [{:request #{fact}}]))"]
    (is (= [] (findings nil body)))
    (is (= [] (findings nil "(defn f [steps] (b/scenario steps))"))))
  (testing "clj-kondo still analyzes the scenario"
    (is (some #(str/includes? (:message %) "nope")
              (findings nil "(defn f [] (b/scenario [{:request #{nope}}]))")))))
