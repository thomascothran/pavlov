# Designing Pavlov model-checking models

This guide focuses on model-first development: define the behavior and properties in a small model, check it, then iterate on implementation.

The model checker will take *all* the positive scenarios (what the application should do), *all* your safety and progress constraints, and examine all the execution paths to check the properties of your program.

Generally, there should be one model for your entire feature.

## Terminology

### Safety properties

Safety properties say "something bad never happens." In Pavlov, safety checks are defined as *safety bthreads* and passed under `:safety-bthreads`. They monitor the trace and emit an event with `:invariant-violated true` when the rule is broken.

### Hot-state liveness

Hot-state liveness says that once the model reaches certain bids, progress is required. In Pavlov, express that directly on bids with `:hot true`.

- A hot-state violation happens when execution terminates while hot, deadlocks while hot, or can remain hot forever.
- `check/check` returns at most one hot-state witness under `:liveness-violation`.

### Possibility checks

Use `:possible` to assert that an event can occur on at least one reachable path.

### Deadlocks

A deadlock means no events are possible and no terminal event occurred. Deadlocks matter when you expect the model to make progress or terminate. If you are modeling an open system, you can add environment bthreads or disable `:check-deadlock?` while refining the model.

### Livelocks

A livelock means the model cycles forever without reaching a terminal event. Livelocks matter when progress should eventually happen; if cycles are intentional, consider `:check-livelock? false` or add a terminal event to represent completion.

## Workflow: model-first with scenarios

### 1) Encode positive scenarios as sequences of events

Positive scenarios describe the different scenarios that the application should support.

Use `b/scenario` to define each scenario as a sequence of bids. Literal bids can request flat event types. Dynamic functions receive `{:event event :state state}` and return a result map containing `:bid`.

**Flat event types (keywords):**

```clojure
(defn scenario-flat []
  (b/scenario [{:request #{:order/placed}}
               {:request #{:order/paid}}
               {:request #{{:type :order/done}}}
               {:request #{{:type ::order-done-scenario-complete}}}]))
```

Note that you normally will want a namespaced event that only exists in your test suite to indicate that particular scenario is satisfied.

**Dynamic event maps (functions):**

```clojure
(defn order-done-scenario-complete []
  (b/scenario [{:request #{{:type :order/placed :order-id 42}}}
               ;; The system answers with an :order/decided event.
               {:wait-on #{:order/decided}}
               (fn [{:keys [event]}]
                 (cond
                   ;; Waits match every event of the type, so skip decisions
                   ;; about other orders and keep waiting.
                   (not= 42 (:order-id event))
                   {:bid {:wait-on #{:order/decided}}
                    :next-step :current}

                   (:order-accepted event)
                   {:bid {:request #{{:type :order/paid :order-id 42}}}}

                   :else
                   {:bid {}})) ;; parks if the order wasn't accepted
               {:request #{{:type :order/done}}}
               {:request #{{:type ::order-done-scenario-complete}}}]))

(defn positive-scenarios
  []
  {::order-done-scenario-complete (order-done-scenario-complete)
   ;; rest of positive scenarios here
   })
```

The function approach lets you add a bit more logic. However, these should still be linear.

A request is satisfied only by the exact event requested, so read the outcome of a request from a separate event, as `:order/decided` does here, not from extra data on the requested event. Waits and blocks match by event type: `{:wait-on #{:order/decided}}` wakes on every decision, which is why the function checks `:order-id`.

### 2) Turn scenario completion into possibility checks

For each scenario, use the final event name in `:possible`. This asserts the scenario is reachable on at least one path.

```clojure
{:possible #{::order-done-scenario-complete}}
```

Use hot-state liveness when some in-progress state must eventually be resolved on every path.

```clojure
{:bthreads
 {:order (b/scenario [{:request #{:order/placed}}])
  :await-resolution
  (b/scenario [{:wait-on #{:order/placed}}
               {:wait-on #{:order/done :order/cancelled}
                :hot true}])}}
```

Add all your scenario completion events to `:possible`, and use `:hot true` where progress is required.

### 3) Add safety bthreads

Once the positive scenarios are modeled, add safety bthreads that emit `:invariant-violated true` for forbidden states (e.g., "no negative payment"). `check/check` automatically wraps `:safety-bthreads` with `(b/with-priority ##Inf bt)` so once a safety bthread requests a violation, higher-priority domain bids cannot starve it (while wait-only safety bids do not affect selection). Keep bthread names disjoint across `:bthreads`, `:environment-bthreads`, and `:safety-bthreads`.

```clojure
(require '[tech.thomascothran.pavlov.event :as e])

(defn no-negative-payment
  []
  (b/scenario
   [(fn [{:keys [event]}]
      (let [amount (:amount event)]
        {:bid (cond-> {:wait-on #{:order/paid}}
                (and (= :order/paid (e/type event))
                     (number? amount)
                     (neg? amount))
                (assoc :request #{{:type ::negative-payment-violation
                                   :amount amount
                                   :invariant-violated true}}))
         :next-step :current}))]))
```

This scenario needs no private state. It keeps waiting for `:order/paid` and repeats its function with `:next-step :current`, so valid payments do not stop it from checking later ones. Keep safety scenarios small and targeted to a single violation.

### 4) Match environment stub priority to runtime transport

`:environment-bthreads` stay at default priority `0`. Match each stub's priority to how its events enter in production:

- **In-bthread sync IO adapters and sibling domain modules** run at priority `0`: pass their stubs directly in `:environment-bthreads` without changing priority.
- **Queued external inputs (`bp/submit-event!`, UI clicks, WebSockets, `pavlov.io`)** run at `bp/external-priority` (`-1000000`) at runtime: wrap those stubs with `b/with-priority` (or `b/shift-priority` when shifting a multi-tier subsystem so its internal tier order is preserved) so domain cascades complete their super-step before the next external event fires.

```clojure
(require '[tech.thomascothran.pavlov.bprogram :as bp]
         '[tech.thomascothran.pavlov.bthread :as b])

{:bthreads (domain/make-bthreads)
 :environment-bthreads
 (merge (sibling-module-stub/make-bthreads)
        (update-vals (ui-and-io-stub/make-bthreads)
                     #(b/with-priority bp/external-priority %)))
 :safety-bthreads (safety/make-bthreads)}
```

### 5) Iterate with the model checker

Run `check/check`, inspect violations (see `references/interpret-results.md`), and refine the model and properties before committing to implementation details.
