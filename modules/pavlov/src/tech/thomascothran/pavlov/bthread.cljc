(ns tech.thomascothran.pavlov.bthread
  "Behavioral threads (bthreads) are the fundamental building blocks of
   behavioral programs in Pavlov. Each bthread encapsulates a single,
   isolated unit of behavior that communicates with other bthreads
   exclusively through events.

   ## What is a Bthread?

   A bthread is a stateful component that:
   - Receives notifications about events
   - Returns *bids* describing what events to request, wait for, or block
   - Parks until events it cares about occur
   - Never directly communicates with other bthreads

   Bthreads are composed into behavioral programs (bprograms) which
   coordinate event selection and notification.

   ## Bid Maps

   Every bthread returns a bid map (or nil to terminate) See `tech.thomascothran.pavlov.bid.proto/Bid`.

   Maps implement the bid protocol. Bid maps contain:
   - `:request` - events this bthread would like to trigger
   - `:wait-on` - event types that should wake this bthread
   - `:block`   - event types to prevent while this bid is active
   - `:bthreads` - child bthreads to spawn, keyed by name. Each must be a new
     instance each time it is spawned (see below).
   - `:priority` - optional non-NaN number (default `0`); higher values win
     (see `with-priority` for a non-zero default and `shift-priority` for
     shifting all bids in a bthread or subsystem by a finite delta)

   ```clojure
   {:request #{{:type :account-created}}  ; request this event
    :wait-on #{:user-action}              ; wake me on user actions
    :block   #{:dangerous-operation}}     ; prevent this while active
   ```

  The bthread is notified for its next bid when an event it requested is
  selected, or when an event of a type it waits on occurs. A request is
  satisfied only by an equal (`=`) event: a request for
  `{:type :order-food :entree :steak}` is not satisfied by
  `{:type :order-food :entree :vegan-salad}`, and `:x` is not satisfied by
  `{:type :x}`. A `:wait-on` or `:block` entry stands for its whole event
  type, even if it carries data.

  Spawn child bthreads by returning `:bthreads` on a bid. Build them in a
  function step, so that each spawn gets a new instance:

  ```clojure
  (defn make-child
    []
    (b/scenario [{:wait-on #{:start}}
                 {:request #{{:type :done
                              :terminal true}}}]))

  (defn make-parent
    []
    (b/scenario [(fn [_]
                   {:bid {:request #{:start}
                          :bthreads {:child (make-child)}}})]))
  ```

  A bthread given in `:bthreads` must be a new instance each time it is
  spawned. Do not spawn from a literal step such as
  `{:bthreads {:child (make-child)}}`, or from a `def`: the literal is
  evaluated once, so the step hands over the same instance every time it runs
  (in a loop, on a second spawn, or on a second model-checker path). A reused
  instance does not start over; it carries on from where it was.

  The model checker reports a spawned instance that has been spawned before,
  on any explored path, or that is spawned under two names at once, as a
  terminal `:pavlov/reused-bthread-instance` event with `:bthread-name`, `:parent`
  (when known), `:message` and `:invariant-violated true`. Plain maps are
  stateless and may be spawned any number of times.

  ## Available Bthread Constructors

  `scenario` is the bthread constructor that will be appropriate the
  vast majority of the time. However, there are cases when you might
  use other bthread constructors:


  | Constructor       | Use Case                                           |
  |-------------------|----------------------------------------------------|
  | `scenario`        | Stateful sequence with dynamic cursor control      |
  | `after-all`       | Coordinate multiple event-type prerequisites       |
  | `after-all-where` | Coordinate payload-matched prerequisites |
  | `request-each`    | Request remaining events until all selected        |
  | `repeat`      | Repeat a bid n times or forever             |
  | `round-robin` | Cycle through bthreads in order             |
  | `step`        | Full control with state management          |

   A plain map is also a valid bthread that always has the same bid (itself!):
   ```clojure
   {:request #{:heartbeat}}  ; Always requests :heartbeat
   ```

   ## Important Notes

   - Bthreads are stateful; create new instances via functions, rather than `def`
     + Functions that take bthreads will almost always mutate them
     + Spawn children from function steps, so each spawn gets a new instance
   - `notify!` is for REPL/testing only; bprograms call it internally
   - Errors in bthreads emit `:pavlov/unhandled-step-fn-error`, bids with an invalid `:priority` emit `:pavlov/invalid-bid-priority`, and bids with an invalid `:wait-where`/`:block-where` emit `:pavlov/invalid-bid-matcher` (all non-terminal, invariant-violating, at `##Inf` priority; each retires only the offending bthread so consumers decide whether to terminate). You should catch your own errors and not rely on this
   - Return `nil` from a bid to terminate and deregister the bthread

   ## Related namespaces and functions
   - `tech.thomascothran.pavlov.graph/->lts`: create a graph representation of the state space of a group of bthreads
   - `tech.thomascothran.pavlov.nav` - programmatically navigate bthreads with clojure's `nav`
   - `tech.thomascothran.pavlov.bprogram` for running bprograms.
   - `tech.thomascothran.pavlov.event. Do not assume events are simple maps - use the `event/type` function.
   - `tech.thomascothran.pavlov.model.check` for model checking bthreads and bprograms"

  (:refer-clojure :exclude [repeat])
  (:require [tech.thomascothran.pavlov.bthread.proto :as proto]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.internal :as match-internal]
            [tech.thomascothran.pavlov.event.proto :as event-proto]
            [tech.thomascothran.pavlov.bid :as bid]
            [tech.thomascothran.pavlov.bid.proto :as bid-proto]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.defaults])
  #?(:squint (:refer-clojure :exclude [])
     :cljs (:require-macros [tech.thomascothran.pavlov.bthread])))

(defn notify!
  "Notify a bthread of an event and receive its next bid.

  Returns the bid map with `:pavlov/bthread` metadata attached, or nil
  if the bthread has terminated. Squint returns the bid unchanged because
  attaching metadata to native JavaScript values can discard their prototype.

  NOTE: This is primarily for REPL exploration and testing. In production,
  the bprogram handles notification automatically.

  Example:
  ```clojure
  (def my-bthread (b/scenario [{:request #{:a}} {:request #{:b}}]))
  (b/notify! my-bthread nil)        ;=> {:request #{:a}}
  (b/notify! my-bthread :a)         ;=> {:request #{:b}}
  (b/notify! my-bthread :b)         ;=> nil
  ```"
  [bthread event]
  #?(:squint (proto/notify! bthread event)
     :default (some-> (proto/notify! bthread event)
                      (vary-meta assoc :pavlov/bthread bthread))))

(defn state
  "Get the current internal state of a bthread.

  Useful for serialization and debugging. The structure of the state
  depends on how the bthread was constructed.

  Example:
  ```clojure
  (def counter (b/step (fn [s _] [(inc (or s 0)) {:wait-on #{:tick}}])))
  (b/notify! counter nil)
  (b/state counter) ;=> 1
  ```"
  [bthread]
  (proto/state bthread))

(defn set-state
  "Restore a bthread's internal state from a serialized value.

  Used for deserialization and state restoration in durable programs.
  Returns the serialized state.

  Example:
  ```clojure
  (defn make-counter
    []
    (b/step (fn [s _] [(inc (or s 0)) {:wait-on #{:tick}}])))

  (let [counter (make-counter)]
    (b/notify! counter nil)
    (b/set-state counter 10)
    (b/state counter)) ;=> 10
  ```"
  [bthread serialized]
  (proto/set-state bthread serialized))

(defn- default-label
  [bthread]
  (proto/state bthread))

(defn- throwable->data
  [error]
  #?(:squint {:message (ex-message error)
              :data (ex-data error)}
     :default (Throwable->map error)))

(defn step
  "Create a bthread from a step function for full state control.

  The step function signature is:
    `(fn [current-state event] -> [next-state bid])`

  On initialization, `event` is nil. Thereafter, the bthread is only
  notified of events it requested or waited on.

  The step function should be pure (no side effects). If it throws,
  an error event is emitted that terminates the program.

  Options:
  - `:label` - a function `(fn [bthread] -> label)` for debugging

  Example:
  ```clojure
  (defn make-counter
    []
    (b/step (fn [count event]
              (cond
                (nil? event)  [0 {:wait-on #{:tick}}]
                (< count 2)   [(inc count) {:wait-on #{:tick}}]
                :else         [(inc count) {:request #{{:type :done}}}]))))

  (let [counter (make-counter)]
    (b/notify! counter nil)            ;=> {:wait-on #{:tick}}
    (b/notify! counter {:type :tick})  ;=> {:wait-on #{:tick}}
    (b/notify! counter {:type :tick})  ;=> {:wait-on #{:tick}}
    (b/notify! counter {:type :tick})) ;=> {:request #{{:type :done}}}

  Prefer higher level functions to this one when possible.

  The `state` is also used by the model checker when building an execution graph.
  ```"
  ([f] (step f nil))
  ([f opts]
   (let [state (volatile! nil)
         label-fn (get opts :label default-label)]
     (reify proto/BThread
       (state [_] @state)
       (set-state [_ serialized] (vreset! state serialized))
       (label [this] (label-fn this))
       (notify! [_ event]
         (try (let [result (f @state event)
                    next-state (first result)
                    bid (second result)]
                (vreset! state next-state)
                bid)
              (catch #?(:clj Throwable :cljs :default) e
                (let [error-event-type :pavlov/unhandled-step-fn-error]
                  (when-not (= error-event-type (event/type event))
                    {:request #{{:type error-event-type
                                 :event event
                                 :error (throwable->data e)
                                 :invariant-violated true}}
                     :priority ##Inf})))))))))

(defn bids
  "Create a bthread from a finite sequence of bids.

  Walks through `xs` in order, returning one bid per notification until
  the sequence is exhausted, then returns nil (terminating the bthread).

  Items in `xs` may be:
  - Bid values, usually maps (e.g., `{:request #{:event-a}}`)
  - Functions `(fn [event] -> bid)` for dynamic computation

  Bthread instances, including nested `bids` calls, are not valid sequence
  items. To create child bthreads, return a bid containing `:bthreads`,
  keyed by child name. Those children may spawn further children in their bids.
  Create each child in a function, so every spawn gets a new instance.

  Prefer `scenario` for new scripted behavior. The examples below show the
  scenario equivalents, using context arguments and result maps for functions:

  ```clojure
  (b/scenario [(fn [_]
                 {:bid {:bthreads
                        {:child (b/scenario [{:request #{:child-event}}])}}})])
  ```

  The sequence is fully realized in memory.

  Example with literal bids:
  ```clojure
  (defn make-workflow
    []
    (b/scenario [{:request #{:step-1}}
                 {:request #{:step-2}}
                 {:request #{:step-3}}]))
  (let [workflow (make-workflow)]
    (b/notify! workflow nil)     ;=> {:request #{:step-1}}
    (b/notify! workflow :step-1)) ;=> {:request #{:step-2}}
  ```

  Scenario example with a dynamic function:

  ```clojure
  (defn make-dynamic-scenario
    []
    (b/scenario [{:wait-on #{:order/placed}}
                 (fn [{:keys [event]}]
                   {:bid {:request #{{:type :confirm
                                      :order-id (:order-id event)}}}})]))
  ```

  For `bids`, provide the `:repeat` option to start the bids over. After the last
  bid in `xs`, instead of closing the bthread, it starts over at the
  first bid in xs.

  With `scenario`, return `:next-step :first` from the final function step:
  ```clojure
  (defn make-alternative-between-a-and-b-forever
    []
    (b/scenario [{:request #{:a}}
                 (fn [_]
                   {:bid {:request #{:b}}
                    :next-step :first})]))
  ```"
  ([xs]
   (bids xs nil))
  ([xs config]
   (let [repeat? (get config :repeat)
         nxs (count xs)
         xs' (into [] xs)]
     (step (fn [idx event]
             (let [rollover? (and (true? repeat?)
                                  (= nxs idx))
                   idx' (if rollover? 0 (or idx 0))
                   x    (if rollover?
                          (first xs')
                          (get xs' idx'))
                   bid  (if (fn? x)
                          (x event)
                          x)]

               [(inc idx') bid]))))))

(defn- scenario-function-result
  [result cursor scenario-state]
  (let [next-step-present? (contains? result :next-step)
        next-step (get result :next-step)
        next-cursor
        (if next-step-present?
          (case next-step
            :current cursor
            :first 0
            (throw (ex-info "A scenario function's :next-step must be :current or :first"
                            {:next-step next-step
                             :cursor cursor})))
          (inc cursor))
        bid (get result :bid)]
    (when (and (nil? bid) next-step-present?)
      (throw (ex-info "A terminating scenario bid cannot specify :next-step"
                      {:next-step next-step
                       :cursor cursor})))
    [{:cursor next-cursor
      :scenario-state (if (contains? result :state)
                        (get result :state)
                        scenario-state)}
     bid]))

(defn- live-bid?
  "A bid keeps a bthread alive if it has a
  request, wait, block, wait-where, or block-where - but not spawned bthreads"
  [bid]
  (and bid
       (or (seq (bid-proto/request bid))
           (seq (bid-proto/wait-on bid))
           (seq (bid-proto/block bid))
           (seq (bid-proto/wait-where bid))
           (seq (bid-proto/block-where bid)))))

(defn- combine-slot-matchers
  [matchers]
  (cond
    (= 1 (count matchers))
    (first matchers)

    (some nil? matchers)
    (let [non-nil (match/any-of (remove nil? matchers))]
      (cond
        (nil? non-nil) nil
        (and (vector? non-nil) (= :or (first non-nil))) (into [:or nil] (rest non-nil))
        :else [:or nil non-nil]))

    :else
    (match/any-of matchers)))

(defn- merge-until-into-bid
  [b until until-where]
  (let [b (if (map? b) b (bid/->map b))
        b (if (seq until)
            (update b :wait-on (fnil into #{}) until)
            b)]
    (if (some? until-where)
      (cond
        (not (map? until-where))
        (assoc b :wait-where until-where)

        (empty? until-where)
        b

        :else
        (let [existing (get b :wait-where)]
          (if (or (nil? existing) (map? existing))
            (assoc b :wait-where (merge-with (fn [m1 m2]
                                               (combine-slot-matchers [m1 m2]))
                                             (or existing {})
                                             until-where))
            b)))
      b)))

(defn- matches-until?
  [event until until-where event-matcher]
  (when event
    (let [et (event-proto/type event)]
      (or (and until (contains? until et))
          (boolean
           (when (and (map? until-where) (contains? until-where et))
             (match-internal/safe-matches? event-matcher
                                           (get until-where et)
                                           event
                                           nil
                                           et)))))))
(defn scenario
  "Create a stateful bthread from a finite sequence of scenario steps.

  A step may be a literal bid or a function. Literal bids preserve the local
  scenario state and advance to the following step. Functions receive:

    `{:event selected-event :state current-scenario-state}`

  A function must return a result map containing `:bid`. It may also contain:

  - `:state` - the next local state. When omitted, the current state is kept.
    Key presence is significant, so `:state nil` explicitly clears the state.
  - `:next-step` - cursor control for the next notification. `:current` repeats
    the current step and `:first` returns to the first step. When omitted, the
    cursor advances to the following step.

  A nil bid terminates the bthread. A terminating result cannot also specify
  `:next-step`. Cursor movement never invokes another step immediately.

  Spawn children from a function step, e.g.
  `(fn [_] {:bid {:bthreads {:child (make-child)}}})`, so each spawn gets a new
  instance. See the namespace docstring.

  Options:
  - `:initial-state` - any immutable value supplied to the first function step
  - `:label` - a function `(fn [bthread] -> label)` for debugging, as in `step`
  - `:until` - a set of event types on which the bthread should shut down
  - `:until-where` - a `{event-type matcher}` map of event matchers on which
    the bthread should shut down (validated by the bprogram on bid collection,
    emitting `:pavlov/invalid-bid-matcher` on invalid matchers)
  - `:event-matcher` - optional `EventMatcher` implementation used to evaluate
    `:until-where` when using an isolated non-global matcher (defaults to
    `match/default-matcher`)

  Example:
  ```clojure
  (b/scenario
   [{:wait-on #{:order/placed}}
    (fn [context]
      (let [event (get context :event)
            state (get context :state)]
        {:bid {:request #{{:type :payment/requested
                           :order-id (:order-id event)}}}
         :state (assoc state :order-id (:order-id event))}))
    (fn [context]
      (let [state (get context :state)]
        {:bid {:request #{{:type :workflow/completed
                           :order-id (:order-id state)}}}
         :next-step :first}))]
   {:initial-state {}
    :until #{:workflow/cancelled}
    :until-where {:order/cancelled {:order-id order-id}}})
  ```"
  ([xs]
   (scenario xs nil))
  ([xs config]
   (let [until (get config :until)
         until-where (get config :until-where)
         event-matcher (or (get config :event-matcher) match/default-matcher)
         has-until-where? (and (some? until-where)
                               (not (and (map? until-where) (empty? until-where))))
         has-until? (boolean (or (seq until) has-until-where?))
         wait-on-wrapper
         (fn [step]
           (cond (not has-until?) step
                 (fn? step)
                 (fn [m]
                   (let [result (step m)]
                     (cond-> result
                       (live-bid? (:bid result))
                       (update :bid merge-until-into-bid until until-where))))
                 (live-bid? step)
                 (merge-until-into-bid step until until-where)
                 :else step))

         steps (into [] (map wait-on-wrapper) xs)
         initial-state (get config :initial-state)]

     (step
      (fn [internal-state event]
        (when-not (and has-until?
                       (matches-until? event until until-where event-matcher))
          (let [internal-state (or internal-state
                                   {:cursor 0
                                    :scenario-state initial-state})
                cursor (get internal-state :cursor)
                scenario-state (get internal-state :scenario-state)
                scenario-step (get steps cursor)]
            (if (fn? scenario-step)
              (scenario-function-result
               (scenario-step {:event event
                               :state scenario-state})
               cursor
               scenario-state)
              [{:cursor (inc cursor)
                :scenario-state scenario-state}
               scenario-step]))))
      config))))

(defn repeat
  "Create a bthread that returns the same bid repeatedly.

  With one argument, repeats forever:
  ```clojure
  (b/repeat {:request #{:heartbeat}})  ; Never stops
  ```

  With two arguments, repeats `n` times then returns nil:
  ```clojure
  (def ping (b/repeat 3 {:request #{:ping}}))
  (b/notify! ping nil)   ;=> {:request #{:ping}}
  (b/notify! ping :ping) ;=> {:request #{:ping}}
  (b/notify! ping :ping) ;=> {:request #{:ping}}
  (b/notify! ping :ping) ;=> nil
  ```"
  ([x] (repeat nil x))
  ([n x]
   (let [repeat-forever? (nil? n)
         infinite-step-fn (fn [_ _] [:infinite x])
         finite-step-fn
         (fn [invocations _]
           (let [invocations' (or invocations 1)]
             (if (and (not repeat-forever?)
                      (< n invocations'))
               [(inc invocations') nil]
               [(inc invocations') x])))

         step-fn
         (if repeat-forever?
           infinite-step-fn
           finite-step-fn)]
     (step step-fn))))

(defn ^:deprecated on
  "Deprecated. Use `scenario` instead.

  Create a bthread that reacts to exactly one event type.

  When `event-type` is selected, `f` is called with the event and should
  return a bid. The bthread automatically continues waiting on `event-type`
  after each invocation (merged with any `:wait-on` in the returned bid).

  `f` is only called when `event-type` occurs - even if `f` returns a bid
  that requests or waits on other events.

  Example:
  ```clojure
  (defn make-on-invoice
    []
    (b/on :invoice/received
          (fn [event]
            {:request #{{:type :invoice/processed
                         :id (:invoice/id event)}}})))
  ```"
  [event-type f]
  (step (fn [_prev-state event]
          (if-not (and event
                       (= event-type (event-proto/type event)))
            [:initialized {:wait-on #{event-type}}] ;; initialize
            [:initialized
             (or (bid/update (f event) :wait-on (fnil conj #{}) event-type)
                 {:wait-on #{event-type}})]))))

(defn ^:deprecated on-any
  "Deprecated. Use `scenario` instead.

  bthread that reacts to any of the members of the `event-types` set

  Example:
  ```clojure
  (defn make-request-c-on-a-or-b
    []
    (b/on #{:a :b}
          (fn [event]
             {:request #{:c}})))
  ```
  "
  [event-types f]
  (step (fn [prev-state event]
          (if (or (nil? event)
                  (not (get event-types
                            (event-proto/type event))))
            [:initialized {:wait-on event-types}]
            [prev-state
             (or (bid/update (f event) :wait-on #(into event-types %))
                 {:wait-on event-types})]))))

(defn after-all
  "Create a bthread that waits for all specified events before proceeding.

  Waits until every event type in `event-types` has occurred (in any order),
  then calls `f` with a vector of all the collected events. After `f`'s bid
  is emitted, the bthread terminates.

  Perfect for coordinating prerequisites from independent sources.

  Parameters:
  - `event-types` - set of event types to wait for (must be a set)
  - `f` - function `(fn [events] -> bid)` receiving events in arrival order

  Example:
  ```clojure
  (def order-ready
    (b/after-all #{:payment/authorized :packing/completed}
                 (fn [events]
                   {:request #{{:type :order/ready
                                :order-id (->> events (keep :order-id) first)}}})))

  (b/notify! order-ready nil)
  ;=> {:wait-on #{:payment/authorized :packing/completed}}

  (b/notify! order-ready {:type :packing/completed :order-id 42})
  ;=> {:wait-on #{:payment/authorized :packing/completed}}

  (b/notify! order-ready {:type :payment/authorized :order-id 42})
  ;=> {:request #{{:type :order/ready :order-id 42}}}

  (b/notify! order-ready {:type :order/ready :order-id 42})
  ;=> nil  ; terminated
  ```"
  [event-types f]
  (assert (set? event-types))
  (step (fn [prev-state event]
          (let [done (get prev-state :done)
                previous-events (get prev-state :previous-events [])
                seen-event-types (into #{}
                                       (comp (filter identity)
                                             (map event-proto/type))
                                       (conj previous-events event))
                default-bid {:wait-on event-types}
                new-events (if event
                             (conj previous-events event)
                             previous-events)
                new-state (assoc prev-state :previous-events new-events)]
            (when-not done
              (if (= event-types seen-event-types)
                [(assoc new-state :done true) (f new-events)]
                [new-state default-bid]))))))

(defn- normalize-after-all-clause
  [clause idx]
  (when-not (and (vector? clause)
                 (= 2 (count clause)))
    (throw (ex-info "after-all-where clause must be a [event-type matcher] vector"
                    {:clause clause
                     :index idx})))
  {:event-type (nth clause 0)
   :matcher (nth clause 1)})

(defn- pending-after-all-where-bid
  [slots remaining-indices]
  #?(:squint
     (if (some (fn [idx]
                 (not (string? (:event-type (nth slots idx)))))
               remaining-indices)
       (let [m (js/Map.)]
         (doseq [idx remaining-indices]
           (let [{:keys [event-type matcher]} (nth slots idx)]
             (.set m event-type matcher)))
         (when (pos? (.-size m))
           {:wait-where m}))
       (let [grouped-matchers
             (reduce (fn [acc idx]
                       (let [{:keys [event-type matcher]} (nth slots idx)]
                         (update acc event-type (fnil conj []) matcher)))
                     {}
                     remaining-indices)
             pending-wait-where
             (reduce-kv (fn [acc event-type matchers]
                          (assoc acc event-type (combine-slot-matchers matchers)))
                        {}
                        grouped-matchers)]
         (when (seq pending-wait-where)
           {:wait-where pending-wait-where})))
     :default
     (let [grouped-matchers
           (reduce (fn [acc idx]
                     (let [{:keys [event-type matcher]} (nth slots idx)]
                       (update acc event-type (fnil conj []) matcher)))
                   {}
                   remaining-indices)
           pending-wait-where
           (reduce-kv (fn [acc event-type matchers]
                        (assoc acc event-type (combine-slot-matchers matchers)))
                      {}
                      grouped-matchers)]
       (when (seq pending-wait-where)
         {:wait-where pending-wait-where}))))

(defn- find-matching-slot-index
  [slots remaining-indices event event-matcher]
  (let [et (event-proto/type event)]
    (reduce (fn [_ idx]
              (let [slot (nth slots idx)]
                (when (= (:event-type slot) et)
                  (when (match-internal/safe-matches? event-matcher
                                                      (:matcher slot)
                                                      event
                                                      nil
                                                      et)
                    (reduced idx)))))
            nil
            remaining-indices)))

(defn after-all-where
  "Create a bthread that waits for all specified prerequisite clauses before
  proceeding.

  `clauses` must be a non-empty, non-map collection (vector, list/seq, or set)
  where every clause is a 2-element vector `[event-type matcher]`. Matchers and
  event types are validated by the bprogram on bid collection (emitting
  `:pavlov/invalid-bid-matcher` on invalid matchers or event types), keeping
  construction load-order safe and polymorphic via `match/matches?` (no special
  sentinel value is reserved). For unconditional event-type joins, use
  `after-all`.

  Optional `opts` supports:
  - `:event-matcher` - optional `EventMatcher` implementation used when using
    an isolated non-global matcher (defaults to `match/default-matcher`)

  Each pending clause retires independently when satisfied, and each incoming
  event consumes at most one pending clause (the first matching remaining
  clause in declaration order), so duplicate clauses require distinct events
  and scatter-gather joins on the same event type are supported. If multiple
  clauses for the same event type overlap (one matcher subsumes another),
  order more specific clauses before broader ones—or keep clauses disjoint—so
  an earlier broader clause does not greedily consume an event intended for a
  narrower clause.

  Intermediate bids emit only still-pending `:wait-where` matchers (combining
  multiple remaining matchers for the same event type via `match/any-of`).

  Once every clause is satisfied, calls `(f matched-events)` and terminates on
  the following notification. When `clauses` is sequential (vector, list, seq),
  `matched-events` is a vector ordered positionally by clause declaration; when
  `clauses` is a set, `matched-events` is a vector in arrival order.

  Example:
  ```clojure
  (b/after-all-where
   [[:http/response {:request-id \"r1\"}]
    [:http/response {:request-id \"r2\"}]]
   (fn [[r1 r2]]
     {:request #{{:type :order/ready :r1 r1 :r2 r2}}}))
  ```"
  ([clauses f]
   (after-all-where clauses f nil))
  ([clauses f opts]
   (when-not (or (sequential? clauses) (set? clauses))
     (throw (ex-info "after-all-where clauses must be a vector, sequence, or set"
                     {:clauses clauses})))
   (let [sequential-input? (sequential? clauses)
         event-matcher (or (get opts :event-matcher) match/default-matcher)
         raw-clauses (vec clauses)
         _ (when (empty? raw-clauses)
             (throw (ex-info "after-all-where requires at least one clause"
                             {:clauses clauses})))
         slots (vec (map-indexed (fn [idx clause]
                                   (normalize-after-all-clause clause idx))
                                 raw-clauses))
         initial-state {:done false
                        :remaining-indices (vec (range (count slots)))
                        :matched (if sequential-input?
                                   (mapv (constantly nil) slots)
                                   [])}]
     (step (fn [prev-state event]
             (let [state (or prev-state initial-state)]
               (if (get state :done)
                 [state nil]
                 (let [remaining-indices (get state :remaining-indices)]
                   (if (nil? event)
                     [state (pending-after-all-where-bid slots remaining-indices)]
                     (if-some [matched-idx (find-matching-slot-index slots remaining-indices event event-matcher)]
                       (let [next-remaining (into [] (remove #(= % matched-idx)) remaining-indices)
                             matched (get state :matched)
                             next-matched (if sequential-input?
                                            (assoc matched matched-idx event)
                                            (conj matched event))]
                         (if (empty? next-remaining)
                           [(assoc state
                                   :done true
                                   :remaining-indices next-remaining
                                   :matched next-matched)
                            (f next-matched)]
                           [(assoc state
                                   :remaining-indices next-remaining
                                   :matched next-matched)
                            (pending-after-all-where-bid slots next-remaining)]))
                       [state (pending-after-all-where-bid slots remaining-indices)]))))))))))

(defn- request-each-bid
  [remaining]
  {:request remaining
   :wait-on (into #{} (map event-proto/type) remaining)})

(defn request-each
  "Create a bthread that requests each event in `events` until all have
  been selected, then emits the bid returned by `f`.

  On initialization, requests all events. Whenever one of the remaining
  events is selected, removes it from the remaining set and requests the
  rest. When none remain, calls `(f selected-events)`, where
  `selected-events` is a vector in selection order.

  Events are matched by equality. For map events, this means the selected
  event must equal the requested event to be removed. The bid waits on the
  remaining event types, so the bthread can observe matching events even
  when another bthread requested them.

  The final function is optional. When omitted, the bthread terminates after
  all events have been selected.

  Example:
  ```clojure
  (defn make-request-all-bt
    []
    (b/request-each #{:a :b :c}
                    (fn [events]
                      {:request #{{:type :done
                                   :selected-events events}}})))
  ```"
  ([events]
   (request-each events (constantly nil)))
  ([events f]
   (assert (set? events))
   (step (fn [prev-state event]
           (let [initialized? (contains? prev-state :remaining)
                 remaining (if initialized?
                             (:remaining prev-state)
                             events)
                 selected-events (get prev-state :selected-events [])
                 final-emitted? (:final-emitted? prev-state)]
             (when-not final-emitted?
               (let [selected? (and event (contains? remaining event))
                     remaining' (if selected?
                                  (disj remaining event)
                                  remaining)
                     selected-events' (if selected?
                                        (conj selected-events event)
                                        selected-events)
                     state' {:remaining remaining'
                             :selected-events selected-events'
                             :final-emitted? (empty? remaining')}]
                 (if (empty? remaining')
                   [state' (f selected-events')]
                   [state' (request-each-bid remaining')]))))))))

(defn ^:deprecated round-robin
  "Deprecated. Use `scenario` instead.

  Create a bthread that cycles through sub-bthreads in order.

  On each notification, asks the next bthread in sequence for its bid.
  Cycles back to the first bthread after reaching the end.
  Terminates when any sub-bthread returns nil.

  Useful for alternating behaviors, like interleaving hot and cold water.

  Example:
  ```clojure
  (def alternator
    (b/round-robin
      [(b/repeat {:wait-on #{:cold-water} :block #{:hot-water}})
       (b/repeat {:wait-on #{:hot-water} :block #{:cold-water}})]))

  ;; First notification goes to first bthread
  (b/notify! alternator nil)
  ;=> {:wait-on #{:cold-water} :block #{:hot-water}}

  ;; Second notification goes to second bthread
  (b/notify! alternator {:type :cold-water})
  ;=> {:wait-on #{:hot-water} :block #{:cold-water}}

  ;; Third goes back to first bthread
  (b/notify! alternator {:type :hot-water})
  ;=> {:wait-on #{:cold-water} :block #{:hot-water}}
  ```"
  [bthreads]
  (let [bthreads (vec bthreads)
        initial-child-states (mapv proto/state bthreads)
        bthread-count (count bthreads)
        step-fn (fn [state event]
                  (let [idx (get state :idx 0)
                        active-bthread (nth bthreads idx)
                        next-idx (if (= (inc idx) bthread-count) 0 (inc idx))
                        current-bid (notify! active-bthread event)]
                    [{:idx next-idx
                      :bid-states (mapv proto/state bthreads)} ;; helps w/lasso detection
                     current-bid]))
        delegate (step step-fn)]
    (reify proto/BThread
      (state [_] (proto/state delegate))
      (label [_] (proto/label delegate))
      (notify! [_ event] (proto/notify! delegate event))
      (set-state [_ serialized]
        ;; A nil outer snapshot represents the children at construction.
        (doseq [[child child-state]
                (map vector bthreads
                     (if (nil? serialized)
                       initial-child-states
                       (:bid-states serialized)))]
          (proto/set-state child child-state))
        (proto/set-state delegate serialized)))))

(defn- plain-map?
  [x]
  (and (map? x)
       #?(:squint (and (= (js/Object.getPrototypeOf x) js/Object.prototype)
                       (zero? (.-length (js/Object.getOwnPropertySymbols x))))
          :default (not (record? x)))))

(defn- assocable-custom-map?
  [x]
  #?(:squint false
     :default (map? x)))

(defn- set-bid-priority
  [bid p]
  (cond
    (plain-map? bid) (assoc bid :priority p)
    (assocable-custom-map? bid)
    (let [updated (assoc bid :priority p)]
      (if (= p (bid-proto/priority updated))
        updated
        (bid/->map bid {:priority p})))
    :else
    (bid/->map bid {:priority p})))

(defn- apply-default-priority
  [bid default-priority]
  (cond
    (nil? bid) nil
    (some? (bid-proto/priority bid)) bid
    :else (set-bid-priority bid default-priority)))

(defn- apply-priority-shift
  [bid delta]
  (if (nil? bid)
    nil
    (let [p (bid-proto/priority bid)]
      (if (and (some? p) (not (priority/valid-priority? p)))
        bid
        (let [base (if (nil? p) priority/default-priority p)
              shifted (+ base delta)]
          (set-bid-priority bid shifted))))))

(defn- wrap-bid-priority
  [bthread transform-fn arg]
  (cond
    (nil? bthread) nil
    (plain-map? bthread) (transform-fn bthread arg)
    :else
    (reify proto/BThread
      (notify! [_ event]
        (transform-fn (proto/notify! bthread event) arg))
      (state [this]
        (let [inner-state (proto/state bthread)]
          (if (identical? bthread inner-state)
            this
            inner-state)))
      (label [_]
        (proto/label bthread))
      (set-state [_ serialized]
        (proto/set-state bthread serialized)))))

(defn with-priority
  "Set a non-zero default bid priority for `bthread`.

  Bids that omit `:priority` already default to `0` without this wrapper.
  Use `with-priority` when you want a bthread—such as an imported module's
  bthread, a safety bthread, or a multi-step `b/bids`/`b/scenario`—to default
  to a different priority (e.g. `10`, `-10`, or `##Inf`) without adding
  `:priority` to each individual bid.

  `default-priority` must be a non-NaN number. Any bid that explicitly sets a
  non-nil `:priority` (including `0`) passes through unchanged, so individual
  steps can still override the wrapper's default. When composing a subsystem
  that already uses multiple internal priority tiers and you want to shift the
  entire subsystem while preserving its internal order, use `shift-priority`
  instead."
  [default-priority bthread]
  (priority/validate-priority! default-priority)
  (wrap-bid-priority bthread apply-default-priority default-priority))

(defn shift-priority
  "Shift every bid emitted by `bthread` by `delta`.

  Each emitted bid's effective priority—its explicit `:priority` or `0` when
  omitted—is adjusted to `(+ base delta)`. `delta` must be a finite, non-NaN
  number (rejecting `##Inf`, `##-Inf`, `##NaN`, and non-numbers). Infinite bid
  priorities (`##Inf` and `##-Inf`) remain infinite under any finite shift, and
  invalid runtime bid priorities pass through unchanged so the bprogram emits
  `:pavlov/invalid-bid-priority`.

  Contrast with `with-priority`, which only fills in omitted (`nil`) priorities:
  if an imported subsystem uses internal priority tiers (for example `+10`
  validation, `0` normal work, `-10` fallback) and you wrap it with
  `(b/with-priority bp/external-priority bt)`, its `0` bids drop to `-1000000`
  while its `-10` fallback stays at `-10`, inverting its internal order.
  `shift-priority` shifts all tiers together (`-999990 > -1000000 > -1000010`),
  preserving the subsystem's internal hierarchy:

  ```clojure
  (into {}
        (map (fn [[k bt]] [k (b/shift-priority bp/external-priority bt)]))
        imported-subsystem-bthreads)
  ```"
  [delta bthread]
  (priority/validate-priority-delta! delta)
  (wrap-bid-priority bthread apply-priority-shift delta))

#?(:clj
   (defn- thread*
     [forms]
     (let [binding-vector (first forms)
           _ (assert (= 2 (count binding-vector))
                     "Only two arguments, for previous state and the event")
           event (second binding-vector)
           init-key (second forms)
           init-case (nth forms 2)
           _ (assert (= init-key :pavlov/init)
                     "Must provide :pavlov/init case")
           cases (->> (rest forms)
                      (drop 2)
                      (partition 2)
                      (mapcat (fn [[fst snd]]
                                [(into '() (if (keyword? fst)
                                             [fst] fst))
                                 snd])))
           default-case (when (odd? (count (rest forms)))
                          (last (rest forms)))]
       `(step (fn ~binding-vector
                (let [event-type# (event/type ~event)]
                  (case event-type#
                    nil ~init-case
                    ~@cases
                    ~default-case)))))))

#?(:clj
   (defmacro thread
     "Create a bthread.

     When the bthread is notified with an event you specified,
     the corresponding form will be evaludated.

     Each form most return a tuple of `next-state`, `bid`.

     You must first handle initialization with `:pavlov/init`.

     Simple example
     --------------
     ```clojure
     (b/thread [prev-state event]
       ;; First, you *must* handle the initialization of the bthread
       :pavlov/init
       [{:event-a-count 0}       ;; tuple of next state
        {:wait-on #{:event-a}}]  ;; and bid

       ;; bthread will park until it is notified of `:event-a`
       :event-a  ;; when notified of `:event-a`, return the next
       [(update prev-state :event-a-count inc)
        {:request #{{:type :event-a-handled}}}])
     ```


     You may also pass a next-state, bid tuple in the last position.
     Analogous with `case`, this will be the default when the bthread
     is notified of an event and that event is not explicitly handled.


     Example with defaults
     --------
     ```clojure
     (b/thread [prev-state event]
       :pavlov/init         ;; <- always required in this position to initialize bthread
       [{:initialized true} ;; <- initialized bthread state
       {:wait-on #{:fire-missiles}}] ;; <- bid, wait until someone
                                     ;; wants to fire missiles

       :fire-missiles ;; when this event in this set occurs, execute form
       (let [result (missiles-api/fire!)] ;; do something
         [prev-state                      ;; return previous state and bid
         {:request #{{:type :missiles-fired
                       :result result}}}])

       ;; if bthread notified of any other event, then return the previous
       ;; state and this bid.
       [prev-state {:wait-on #{:fire-missiles}}])
     ```"
     {:clj-kondo/lint-as 'clojure.core/fn
      :style/indent [:block 1]}
     [& forms]
     (thread* forms)))

(comment
  (macroexpand-1
   '(thread [prev-state event]

      :pavlov/init
      [{:initialized true}
       {:wait-on #{:fire-missiles}}]

      #{:fire-missiles}
      (let [result (missiles-api/fire!)]
        [prev-state {:request #{{:type :missiles-fired
                                 :result result}}}])

      [prev-state {:wait-on #{:fire-missiles}}])))
