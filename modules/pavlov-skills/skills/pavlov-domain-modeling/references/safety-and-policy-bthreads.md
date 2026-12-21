# Safety and policy bthreads

Use safety bthreads to state invariants and policy bthreads to add blocking or compensating behavior without rewriting the main scenarios.

## Safety bthreads

Safety bthreads monitor the trace and request an event with `:invariant-violated true` when a forbidden condition appears. `model.check/check` automatically wraps `:safety-bthreads` with `(b/with-priority ##Inf bt)` so higher-priority domain bids cannot starve violation events once triggered (wait-only safety bids have no priority effect).

```clojure
(ns your.domain.safety
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]))

(defn- make-no-green-foos
  []
  (b/scenario
   [(fn [{:keys [event]}]
      {:bid (cond-> {:wait-on #{:foo/found}}
              (and (= :foo/found (e/type event))
                   (= :green (:foo/color event)))
              (assoc :request #{{:type :your.domain.safety/foo-too-ripe
                                 :invariant-violated true}}))
       :next-step :current})]))

(defn make-bthreads
  []
  {:your.domain.safety/no-green-foos (make-no-green-foos)})
```

## Policy bthreads

Policy bthreads let you constrain scenarios additively. They are useful when one business rule should block or redirect behavior without changing the original scenario bthread.

```clojure
(ns your.domain.rules
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]))

(defn- make-dont-color-orange-foos
  []
  (b/scenario
   [(fn [{:keys [event]}]
      {:bid (cond-> {:wait-on #{:foo/found}}
              (and (= :foo/found (e/type event))
                   (= :orange (:foo/color event)))
              (assoc :request #{{:type :workflow/workflow-a-aborted
                                 :reason :tried-to-color-orange-foo}}
                     :block #{:foo/colorize}))
       :next-step :current})]))

(defn make-bthreads
  []
  {:your.domain.rules/dont-color-orange-foos (make-dont-color-orange-foos)})
```

Both examples keep waiting for `:foo/found` and use `:next-step :current` to handle each notification with the same function. The event-type check prevents their own requested events from triggering the rule again.

The policy example blocks `:foo/colorize` without modifying the scenario namespace. That is the core benefit: additive constraints with low co-change.

When a policy rule applies only to a subset of events sharing an event type (e.g. blocking withdrawals for a specific `account-id`, or blocking unapproved wires above a threshold), prefer `:block-where` and `:wait-where` with pure-EDN event matchers (`tech.thomascothran.pavlov.event.match` — supporting plain submaps, 2-arg/1-arg `:=`, `:<`, `:<=`, `:>`, `:>=`, `:member?`, `[:contains? k]`, `:and`, `:or`, `:not`, 3-branch `:if`, `:at` path navigation, `:some`, and `:every`) instead of encoding entity IDs or thresholds into event type names. For payload-matched joins, use `b/after-all-where` (keeping `b/after-all` for unconditional `#{event-types}` sets); in model checks, verify allowed vs. blocked payloads with `:possible-where`:

```clojure
{:block-where
 {:wire/send [:and
              [:> :amount 10000]
              [:not {:dual-approved? true}]]}}
```

Prefer explicit `:block` / `:block-where` and `:wait-on` / `:wait-where` for behavioral ordering between scenarios. Reach for bid `:priority` (or `b/with-priority` for a single default tier, and `b/shift-priority` to shift a multi-tier subsystem while preserving its internal tier order) only when you genuinely need urgent preemption (positive priority) or a fallback that runs only after normal domain work settles (negative priority).
