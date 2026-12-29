(ns tech.thomascothran.pavlov.hooks.scenario
  "Two linters for `b/scenario`.

  `:pavlov/scenario-closes-over-local`: a step of `b/scenario` may only
  use locals bound inside that step.

  The model checker tells bthreads apart by their state and current bid. It
  cannot see a value that a step closed over, so two bthreads that differ only
  in that value look like one, and one of them is never explored. Put the value
  in `:initial-state`, and read it from the step's `:state`.

  The options map is not checked.

  `:pavlov/scenario-steps-not-literal`: the steps must be a vector written in the
  call. In `(b/scenario steps)`, the first linter cannot see what they use. An
  item of the vector may be the name of a function."
  (:require [clj-kondo.hooks-api :as api]))

(declare check check-all)

(defn- sym
  [node]
  (when (api/token-node? node)
    (let [s (api/sexpr node)]
      (when (symbol? s) s))))

(defn- pattern-names
  "The names a binding pattern binds."
  [node]
  (cond
    (sym node) (when-not (= '& (sym node)) [(symbol (name (sym node)))])
    (api/vector-node? node) (mapcat pattern-names (:children node))
    (api/map-node? node)
    (mapcat (fn [[k v]]
              (cond
                (not (api/keyword-node? k)) (pattern-names k)
                (= "as" (name (api/sexpr k))) (pattern-names v)
                (contains? #{"keys" "syms" "strs"} (name (api/sexpr k)))
                (map (fn [child] (symbol (name (api/sexpr child)))) (:children v))))
            (partition 2 (:children node)))))

(defn- check-pattern-defaults
  "Check the `:or` defaults of a binding pattern."
  [node outer]
  (cond
    (api/vector-node? node)
    (run! #(check-pattern-defaults % outer) (:children node))

    (api/map-node? node)
    (doseq [[k v] (partition 2 (:children node))]
      (if (and (api/keyword-node? k) (= :or (api/sexpr k)))
        (check-all (take-nth 2 (rest (:children v))) outer)
        (check-pattern-defaults k outer)))))

(defn- bind
  "`outer` without the names that `pattern` shadows."
  [outer pattern]
  (check-pattern-defaults pattern outer)
  (reduce disj outer (pattern-names pattern)))

(defn- check-let
  [bindings body outer]
  (check-all body
             (reduce (fn [outer [pattern init]]
                       (check init outer)
                       (bind outer pattern))
                     outer
                     (partition 2 (:children bindings)))))

(defn- check-for
  [bindings body outer]
  (check-all body
             (reduce (fn [outer [pattern init]]
                       (cond
                         (not (api/keyword-node? pattern))
                         (do (check init outer) (bind outer pattern))

                         (= :let (api/sexpr pattern))
                         (reduce (fn [outer [pattern init]]
                                   (check init outer)
                                   (bind outer pattern))
                                 outer
                                 (partition 2 (:children init)))

                         :else (do (check init outer) outer)))
                     outer
                     (partition 2 (:children bindings)))))

(defn- check-arities
  "The rest of an `fn`, or of a function in `letfn`, after its name."
  [nodes outer]
  (if (api/vector-node? (first nodes))
    (check-all (rest nodes) (bind outer (first nodes)))
    (doseq [arity nodes :when (api/list-node? arity)]
      (check-arities (:children arity) outer))))

(def ^:private let-like
  '#{let let* loop when-let if-let when-some if-some when-first with-open
     with-redefs binding dotimes})

(defn- check-list
  [{[head & args] :children :as node} outer]
  (let [op (some-> (sym head) name symbol)
        shadowed? (and (sym head) (contains? outer (sym head)))]
    (cond
      shadowed? (check-all (:children node) outer)

      (contains? '#{quote var} op) nil

      (contains? '#{fn fn*} op)
      (if-let [fn-name (sym (first args))]
        (check-arities (rest args) (disj outer fn-name))
        (check-arities args outer))

      (and (contains? let-like op) (api/vector-node? (first args)))
      (check-let (first args) (rest args) outer)

      (and (contains? '#{for doseq} op) (api/vector-node? (first args)))
      (check-for (first args) (rest args) outer)

      (= 'letfn op)
      (let [fns (:children (first args))
            outer (reduce disj outer (keep (comp sym first :children) fns))]
        (run! #(check-arities (rest (:children %)) outer) fns)
        (check-all (rest args) outer))

      (= 'as-> op)
      (do (check (first args) outer)
          (check-all (drop 2 args) (disj outer (sym (second args)))))

      (= 'catch op)
      (check-all (drop 2 args) (disj outer (sym (second args))))

      :else (check-all (:children node) outer))))

(defn- check
  "Report each use in `node` of a name in `outer`, the locals bound outside the
  step."
  [node outer]
  (cond
    (nil? node) nil

    (sym node)
    (when (contains? outer (sym node))
      (api/reg-finding!
       (assoc (meta node)
              :type :pavlov/scenario-closes-over-local
              :message (str "Scenario step closes over " (sym node)
                            ". Put it in :initial-state and read it from :state."))))

    (= :quote (api/tag node)) nil
    (api/list-node? node) (check-list node outer)
    :else (check-all (:children node) outer)))

(defn- check-all
  [nodes outer]
  (run! #(check % outer) nodes))

(defn analyze
  [{:keys [node]}]
  (let [steps (second (:children node))
        outer (into #{} (filter symbol?) (keys (api/env)))]
    (cond
      (nil? steps) nil

      (api/vector-node? steps)
      (when (seq outer)
        (check-all (:children steps) outer))

      :else
      (api/reg-finding!
       (assoc (meta (if (:row (meta steps)) steps node))
              :type :pavlov/scenario-steps-not-literal
              :message "Write the scenario's steps as a vector in the call, so that what they use can be checked.")))))
