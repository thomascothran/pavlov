(ns ^:deprecated tech.thomascothran.pavlov.bprogram.ephemeral
  "Deprecated. Will be superseded by `tech.thomascothran.pavlov.bprogram`
   with map-only bthread collections and bid-level `:priority`.

   Run behavioral programs (bprograms) that coordinate bthreads.

   This namespace provides two main entry points:

   - `execute!` - Run a bprogram and get a promise of the terminal event.
     Use this when you want to treat a bprogram like a function call.

   - `make-program!` - Create a bprogram you can interact with via
     `submit-event!`, `subscribe!`, and `stop!`. Use this for long-running
     or interactive programs.

   ## Event Selection Algorithm

   At each step of the bprogram, the bpgrogram:

   1. Notifies all bthreads that are subscribed to the previous event:
      those that requested that exact event (by `=`), or waited on its
      event type.
   2. Those bthreads submit new bids
   3. Those bids are added into the previous bids from all the other
      bthreads that are active and were not subscribed to the previous event
   4. The next event is chosen based on the following selection algorithm:
      i. The highest priority bid (based on the bthread priority)
         with an *unblocked* request is selected
      ii. From that bid, the highest priority *unblocked* requested event
          is selected

   ## Bthread Lifecycle

   - On startup, all provided bthreads are initialized by notifying them with `nil`.
   - If a bid returns `:bthreads`, those bthreads are initialized with `nil` before
     the next event is selected. When this happens during startup, spawned bthreads
     can observe the first event.
   - If a bid returns `:bthreads` in response to an event, spawned bthreads are
     initialized after that event is processed and only receive subsequent events
     they request or wait on.

   If no event is selected, `execute!` will terminate the program. `make-program!`,
   on the other hand, returns a bprogram that continues to wait for external events

   ## Bthread Priority

   Bthreads can be provided as either:

   - **Map** (non-deterministic priority): `{:bt1 bthread1, :bt2 bthread2}`
   - **Vector of tuples** (deterministic priority): `[[:bt1 bthread1] [:bt2 bthread2]]`

   When using a vector, earlier bthreads have higher priority. This matters
   when multiple bthreads request events—the highest priority bthread's
   request is selected first.

   ## Example

   ```clojure
   (require '[tech.thomascothran.pavlov.bthread :as b])
   (require '[tech.thomascothran.pavlov.bprogram.ephemeral :as bpe])

   ;; Simple execution - returns promise of terminal event
   @(bpe/execute!
     [[:step-1 (b/scenario [{:request #{:a}}])]
      [:step-2 (b/scenario [{:wait-on #{:a}}
                        {:request #{{:type :done :terminal true}}}])]]
     {:kill-after 1000})
   ;; => {:type :done, :terminal true}
   ```

   ## External events

   An event submitted with `submit-event!`, or returned by a subscriber as
   `{:event ...}` (including IO results), is requested by a bthread at the
   lowest priority (just above `execute!`'s deadlock detector). It is
   selected like any other request

   ## Requested event priority

   Within a bid, the request set can either be an ordered sequence or
   an unordered set. If the sequence is ordered, the requested, unblocked
   events are ordered from high to low priority. If the requests are a
   set then priority is non-deterministic.

   Note that unordered requested events are useful for creating a branching
   choice when working with the model checker or the visualizing possible
   paths through the program.

   ## Related

   See `tech.thomascothran.pavlov.bthread` for creating bthreads."
  (:refer-clojure :exclude [run!])
  (:require [tech.thomascothran.pavlov.bprogram.proto :as bprogram]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.publisher.defaults :as pub-default]
            [tech.thomascothran.pavlov.event.publisher.proto :as pub]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bprogram.deprecated.state
             :as state])
  #?(:clj (:import (java.util.concurrent LinkedBlockingQueue)
                   (java.util.concurrent Executors TimeUnit))))

;; move this elsewhere
#?(:clj (extend-protocol bprogram/BProgramQueue
          LinkedBlockingQueue
          (conj [this event]
            (.put this event))
          (pop [this] (.take this))))

(def ^:private kill-signal
  ::kill-signal)

;; =================|
;; external events  |
;; =================|

(def ^:deprecated external-events-submitted
  "Deprecated. Type of the event that carries externally submitted events, in order under
  `:events`, to the external events bthread."
  :pavlov/external-events-submitted)

(defn- external-events-submission
  [events]
  {:type external-events-submitted
   :events events})

(defn- remove-first
  [v x]
  (let [n (count v)]
    (loop [i 0]
      (cond
        (== i n) v
        (= x (nth v i)) (into (subvec v 0 i) (subvec v (inc i)))
        :else (recur (inc i))))))

(defn- make-external-events-bthread
  "Requests every externally submitted event until it is selected.

  Pending events are kept in a vector, so they are requested in submission
  order, a blocked event does not hold back the ones behind it, and a
  duplicate submission is selected once per submission."
  []
  (b/step
   (fn [pending event]
     (let [pending' (cond (nil? event)
                          []

                          (= external-events-submitted (event/type event))
                          (into pending (get event :events))

                          :else
                          (remove-first pending event))]
       [pending'
        {:wait-on #{external-events-submitted}
         :request pending'}]))))

(defn- with-external-events
  "Add the external events bthread at the lowest priority."
  [named-bthreads]
  (conj (into [] named-bthreads)
        [::external-events (make-external-events-bthread)]))

#?(:clj
   ;; Shared daemon scheduler for execute! :kill-after timeouts so repeated runs
   ;; do not create one executor thread per program.
   (def ^:private kill-after-scheduler
     (delay
       (Executors/newSingleThreadScheduledExecutor
        (reify java.util.concurrent.ThreadFactory
          (newThread [_ runnable]
            (doto (Thread. runnable "pavlov-kill-after-scheduler")
              (.setDaemon true)))))))

   :cljs nil)

#?(:cljs
   (defn deliver
     [m v]
     (reset! (get m :realized?) true)
     ((get m :resolve) v)))

(defn- set-stopped!
  [program-opts terminal-event]
  (deliver (get program-opts :stopped)
           terminal-event))

(defn- set-killed!
  [program-opts]
  (deliver (get program-opts :killed) true))

#?(:cljs
   (defn- deferred-promise
     []
     (let [resolve (volatile! nil)
           reject (volatile! nil)]
       {:promise
        (js/Promise. (fn [resolve' reject']
                       (vreset! resolve resolve')
                       (vreset! reject reject')))
        :resolve @resolve
        :reject @reject
        :realized? (atom false)})))

(defn- stopped?
  [program-opts]
  (boolean
   (some (fn [k]
           #?(:clj (realized? (get program-opts k))
              :cljs @(get-in program-opts [k :realized?])))
         [:killed :stopped])))

(defn- handle-event!
  [bprogram program-opts event]
  (loop [event' event]
    (when-not (stopped? program-opts)
      (let [!state (get program-opts :!state)
            publisher (get program-opts :publisher)
            _ (swap! !state state/step event')
            terminate? (event/terminal? event')

            notification-result
            (when-not (= external-events-submitted (event/type event'))
              (pub/notify! publisher event' bprogram))

            replies
            (into []
                  (comp (map :event)
                        (filter identity))
                  notification-result)]

        (cond (stopped? program-opts)
              nil

              terminate?
              (set-stopped! program-opts event')

              :else
              ;; Hand the replies over before the next event is selected,
              ;; so they are requested ahead of the deadlock detector.
              (let [next-state (if (seq replies)
                                 (swap! !state state/step
                                        (external-events-submission replies))
                                 @!state)]
                (when-let [next-event (get next-state :next-event)]
                  (recur next-event))))))))

#?(:clj
   (defn- submit-event!
     [_ opts event]
     (let [in-queue (get opts :in-queue)]
       (bprogram/conj in-queue event)))

   :cljs
   (defn- submit-event!
     [bprogram opts event]
     (js/setTimeout #(handle-event! bprogram opts event) 0)))

#?(:clj (defn- run-event-loop!
          [bprogram program-opts]
          (let [killed (get program-opts :killed)
                stopped (get program-opts :stopped)
                in-queue (get program-opts :in-queue)]
            (loop [next-event' (some-> program-opts
                                       (get :!state)
                                       deref
                                       (get :next-event))]
              (when-not (or (realized? killed)
                            (realized? stopped))
                (when next-event'
                  (handle-event! bprogram program-opts next-event'))
                (when-not (or (realized? killed)
                              (realized? stopped)
                              (event/terminal? next-event'))
                  (let [next-event (bprogram/pop in-queue)]
                    (when-not (= kill-signal next-event)
                      (recur next-event)))))))))

(defn ^:deprecated kill!
  "Deprecated. Force-terminate a running program.

   CLJ programs may have an event-loop future blocked waiting for external
   input. Force-kill realizes the killed promise first, then enqueues a private
   wakeup sentinel so that an idle loop can observe shutdown and exit without
   treating the wakeup as a real event. The stopped promise still resolves to
   the same terminal kill event callers already expect."
  [program-opts]
  (set-killed! program-opts)
  #?(:clj (bprogram/conj (get program-opts :in-queue) kill-signal))
  (set-stopped! program-opts {:type :pavlov/kill
                              :terminal true})
  #?(:clj (get program-opts :killed)
     :cljs (get-in program-opts [:killed :promise])))

(defn- subscribe!
  [program k subscriber]
  (let [publisher (get program :publisher)]
    (pub/subscribe! publisher k subscriber)))

(defn- stop!
  [bprogram program-opts]
  (submit-event! bprogram
                 program-opts
                 {:type :pavlov/terminate
                  :terminal true})
  #?(:clj (get program-opts :stopped)
     :cljs (get-in program-opts [:stopped :promise])))

(defn- make-program*
  [named-bthreads opts]
  (let [initial-state (state/init named-bthreads)
        !state (atom initial-state)
        in-queue (get opts :in-queue #?(:clj (LinkedBlockingQueue.)))
        subscribers (get opts :subscribers {})
        publisher (get opts :publisher
                       (pub-default/make-publisher! {:subscribers subscribers}))

        stopped #?(:clj (promise)
                   :cljs (deferred-promise))

        program-opts
        {:!state !state
         :in-queue in-queue
         :stopped stopped
         :killed #?(:clj (promise)
                    :cljs (deferred-promise))
         :publisher publisher}

        bprogram (reify
                   bprogram/BProgram
                   (stop! [this] (stop! this program-opts))
                   (kill! [_] (kill! program-opts))
                   (stopped [_] stopped)
                   (subscribe! [_ k f]
                     (pub/subscribe! publisher k f))
                   (unsubscribe! [_ k]
                     (pub/unsubscribe! publisher k))
                   (submit-event! [this event]
                     (submit-event! this program-opts
                                    (external-events-submission [event])))

                   bprogram/BProgramIntrospectable
                   (bthread->bids [_]
                     (get @!state :bthread->bid)))]

    #?(:clj (future (run-event-loop! bprogram program-opts))
       :cljs (when-let [next-event (get initial-state :next-event)]
               (submit-event! bprogram program-opts next-event)))
    bprogram))

(defn ^:deprecated make-program!
  "Deprecated. Create a long-running behavioral program from bthreads.

  Use this when you need to interact with the program over time via
  `submit-event!`, `subscribe!`, or `stop!`. For simpler fire-and-forget
  execution, see `execute!`.

  Parameters
  ----------
  - `named-bthreads` - bthreads with names, as either:
    + Map (non-deterministic priority): `{:name1 bthread1, :name2 bthread2}`
    + Vector of tuples (deterministic priority): `[[:name1 bthread1] [:name2 bthread2]]`

  - `opts` - optional map:
    + `:subscribers` - map of subscriber-name to `(fn [event bprogram] ...)`.
      Subscribers can return `{:event some-event}` to inject events.
    + `:publisher` - custom event publisher (advanced)
    + `:in-queue` - custom input queue (advanced, CLJ only)

  Returns the bprogram, which implements:
  - `(bprogram/submit-event! program event)` - send an external event (see
    \"External events\" in the namespace docstring)
  - `(bprogram/subscribe! program key f)` - add a subscriber
  - `(bprogram/stop! program)` - gracefully terminate, returns promise
  - `(bprogram/kill! program)` - force terminate, returns promise
  - `(bprogram/bthread->bids program)` - introspect current bids

  Example
  -------
  ```clojure
  (require '[tech.thomascothran.pavlov.bthread :as b])
  (require '[tech.thomascothran.pavlov.bprogram.ephemeral :as bpe])
  (require '[tech.thomascothran.pavlov.bprogram.proto :as bp])
  (require '[tech.thomascothran.pavlov.event :as e])

  (def program
    (bpe/make-program!
      [[:greeter
        (b/scenario
         [(fn [{:keys [event]}]
            {:bid (cond-> {:wait-on #{:greet}}
                    (= :greet (e/type event))
                    (assoc :request #{{:type :greeted}}))
             :next-step :current})])]]
      {:subscribers {:logger (fn [e _] (println \"Event:\" e))}}))

  (bp/submit-event! program {:type :greet})
  @(bp/stop! program)
  ;; => {:type :pavlov/terminate, :terminal true}
  ```"
  ([named-bthreads] (make-program! named-bthreads nil))
  ([named-bthreads opts]
   (make-program* (with-external-events named-bthreads) opts)))

(defn ^:deprecated execute!
  "Deprecated. Execute a behavioral program and return a promise of the terminal event.

  This is the simplest way to run a bprogram. It handles the full lifecycle:
  starts the program, runs until termination, and returns the final event.
  By default, adds a deadlock detector that terminates if no events can
  be selected. Set `:terminate-on-deadlock false` to wait for external events
  instead, including asynchronous IO outcomes.

  Parameters
  ----------
  - `bthreads` - bthreads with names, as either:
    + Map (non-deterministic priority): `{:name1 bthread1, :name2 bthread2}`
    + Vector of tuples (deterministic priority): `[[:name1 bthread1] [:name2 bthread2]]`

  - `opts` - optional map:
    + `:kill-after` - milliseconds after which to force-terminate the program
    + `:terminate-on-deadlock` - defaults to true; false disables the deadlock
      detector. Use explicit terminal events and optionally `:kill-after` when
      waiting for external input or IO completion.
    + `:request-event` - an event to request at startup (kicks off the program)
    + `:subscribers` - map of subscriber-name to `(fn [event bprogram] ...)`

  Returns a promise/future that delivers the terminal event when the program
  ends. Dereference with `@` or `deref` to block until completion.

  Termination occurs when:
  - A bthread requests an event with `:terminal true`
  - No unblocked events can be selected (unless `:terminate-on-deadlock false`)
  - `:kill-after` timeout expires

  Example with deterministic priority
  -----------------------------------
  ```clojure
  (require '[tech.thomascothran.pavlov.bthread :as b])
  (require '[tech.thomascothran.pavlov.bprogram.ephemeral :as bpe])

  ;; Vector of tuples gives :producer priority over :consumer
  @(bpe/execute!
    [[:producer (b/scenario [{:request #{:data-ready}}])]
     [:consumer (b/scenario [{:wait-on #{:data-ready}}
                         {:request #{{:type :done :terminal true}}}])]]
    {:kill-after 1000})
  ;; => {:type :done, :terminal true}
  ```

  Example with non-deterministic priority
  ---------------------------------------
  ```clojure
  ;; Map has non-deterministic priority - either bthread could go first
  @(bpe/execute!
    {:bt-a (b/scenario [{:request #{:event-a}}])
     :bt-b (b/scenario [{:request #{:event-b}}])}
    {:kill-after 1000})
  ;; => {:type :tech.thomascothran.pavlov.bprogram.ephemeral/deadlock, :terminal true}
  ```"
  ([bthreads]
   (execute! bthreads nil))
  ([bthreads opts]
   (let [requested-event (get opts :request-event)

         requested-event-bthread
         (when requested-event
           (b/bids [{:request #{requested-event}}]))

         kill-after (get opts :kill-after)

         bthreads'
         (cond-> (into [] bthreads)
           requested-event-bthread
           (conj [::requested-event requested-event-bthread])

           true
           with-external-events

           (get opts :terminate-on-deadlock true)
           (conj [::deadlock {:request #{{:type ::deadlock
                                          :terminal true}}}]))

         bprogram (make-program* bthreads' opts)
         stopped #?(:clj (bprogram/stopped bprogram)
                    :cljs (:promise (bprogram/stopped bprogram)))]
     (when kill-after
       (let [killfn (fn [] (bprogram/kill! bprogram))]
         #?(:clj (let [timeout-task (.schedule @kill-after-scheduler
                                               ^Runnable killfn
                                               kill-after
                                               TimeUnit/MILLISECONDS)]
                   (future
                     @stopped
                     (.cancel timeout-task false)))
            :cljs (let [timeout-task (js/setTimeout killfn kill-after)]
                    (.then stopped
                           (fn [_]
                             (js/clearTimeout timeout-task)))))))
     stopped)))
