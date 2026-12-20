# State and environment bthreads

Use separate namespaces for bthreads that simulate external systems in tests. Two common kinds are state stubs and environment bthreads.

## State stubs

State stub bthreads mimic stateful collaborators such as repositories, databases, or HTTP services. They often create branching by requesting multiple possible result events.

```clojure
(ns test.your.domain.foo-store
  (:require [tech.thomascothran.pavlov.bthread :as b]))

(defn- make-find-foo
  []
  (b/scenario [{:wait-on #{:foo/find}}
               (fn [{{foo-id :foo/id} :event}]
                 {:bid {:request #{{:type :foo/found
                                    :foo/id foo-id
                                    :foo/color :red}
                                   {:type :foo/found
                                    :foo/id foo-id
                                    :foo/color :purple}
                                   {:type :foo/not-found
                                    :foo/id foo-id}}}})]))

(defn make-bthreads
  []
  {:test.your.domain.foo-store/find-foo (make-find-foo)})
```

## Environment bthreads

Environment bthreads request events spontaneously. Use them to model initiating requests, user actions, timers, or incoming Kafka messages. Sets are useful because they establish branching in the state space.

```clojure
(ns test.your.domain.environment
  (:require [tech.thomascothran.pavlov.bthread :as b]))

(defn- make-init-requests
  []
  (b/scenario [{:request #{{:type :workflow/initialize-workflow-a
                            :foo/id 1}
                           {:type :workflow/initialize-workflow-a
                            :foo/id 2}}}]))

(defn- make-user-actions
  []
  (let [user-actions #{{:type :action/bar}
                       {:type :action/baz}}]
    (b/repeat 3 {:request user-actions})))

(defn- kafka-messages
  []
  #{{:type :kafka/foo-received}
    {:type :kafka/bar-received}})

(defn- make-simulate-kafka-messages
  []
  (b/repeat 3 {:request (kafka-messages)}))

(defn make-bthreads
  []
  {:test.your.domain.environment/init-requests           (make-init-requests)
   :test.your.domain.environment/user-actions            (make-user-actions)
   :test.your.domain.environment/simulate-kafka-messages (make-simulate-kafka-messages)})
```

## Matching stub priority to runtime transport

`model.check/check` leaves `:environment-bthreads` at default priority `0`. Match each stub's priority to how those events arrive at runtime:

- **Priority `0` (default):** Use for in-bthread synchronous IO adapters and sibling domain-module stubs that live in the same bprogram map in production. Keeping them at `0` explores interleavings with domain bids and catches missing `:block` rules loudly.
- **`bp/external-priority` (`-1000000`):** Use for stubs modeling queued external inputs—`bp/submit-event!`, UI clicks, WebSockets, Kafka consumers, or `pavlov.io` handlers—which wait for internal domain cascades (including negative domain fallbacks) to reach super-step quiescence before entering.

Wrap queued external stubs at the check site with `update-vals` and `b/with-priority` (or `b/shift-priority` if an external stub or imported subsystem already uses multiple internal priority tiers and you want to shift them together while preserving their relative ordering) so both kinds of stubs can coexist in one `:environment-bthreads` map:

```clojure
(require '[tech.thomascothran.pavlov.bprogram :as bp]
         '[tech.thomascothran.pavlov.bthread :as b])

{:bthreads (domain/make-bthreads)
 :environment-bthreads
 (merge (foo-store/make-bthreads) ;; in-bthread/sibling collaborator (priority 0)
        (update-vals (environment/make-bthreads) ;; submit-event! / pavlov.io
                     #(b/with-priority bp/external-priority %)))}
```

Keep these namespaces in test code unless they are part of the real runtime behavior you are intentionally modeling.
