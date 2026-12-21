(ns tech.thomascothran.pavlov.bprogram.runtime
  "Internal runtime mechanics for `tech.thomascothran.pavlov.bprogram`.

  Owns the cross-platform non-blocking queue, unified single-runner drain
  driver (synchronous caller-thread start for `execute!`, asynchronous start
  for `make-program!`), external-events bthread, termination promises, and
  `:kill-after` timeout scheduling."
  (:require [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.proto :as bp-proto]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.publisher.defaults :as pub-default]
            [tech.thomascothran.pavlov.event.publisher.proto :as pub])
  #?(:clj (:import (java.util Queue)
                   (java.util.concurrent ConcurrentLinkedQueue Executors
                                         LinkedBlockingQueue ScheduledFuture
                                         TimeUnit))))

#?(:clj
   (extend-protocol bp-proto/BProgramQueue
     LinkedBlockingQueue
     (conj [this event]
       (.put this event))
     (pop [this]
       (.take this))))

#?(:clj
   (extend-protocol bp-proto/NonBlockingQueue
     Queue
     (enqueue! [this event]
       (.offer this event)
       nil)
     (drain! [this]
       (if-let [first-item (.poll this)]
         (loop [items [first-item]]
           (if-let [item (.poll this)]
             (recur (conj items item))
             items))
         []))))

(defn make-queue
  "Create the default cross-platform non-blocking queue implementing
  `tech.thomascothran.pavlov.bprogram.proto/NonBlockingQueue`."
  []
  #?(:clj
     (ConcurrentLinkedQueue.)
     :cljs
     (let [!items (atom [])]
       (reify bp-proto/NonBlockingQueue
         (enqueue! [_ event]
           (swap! !items conj event)
           nil)
         (drain! [_]
           (if (seq @!items)
             (first (swap-vals! !items (constantly [])))
             []))))))

(def external-priority
  "Default numeric priority for the internal external-events bthread.

  Placed well below normal domain priorities (including negative fallbacks like
  `-10` or `-100`) so internal super-steps run to quiescence before queued
  external events enter, while staying strictly above `execute!`'s `##-Inf`
  deadlock detector."
  -1000000)

(def external-events-submitted
  "Type of the internal event carrying externally submitted events, in order
  under `:events`, to the external-events bthread."
  :pavlov.internal/external-events-submitted)

(def ^:private external-events-bthread-name
  :pavlov.internal/external-events)

(def ^:private requested-event-bthread-name
  :pavlov.internal/requested-event)

(def ^:private deadlock-bthread-name
  :pavlov.internal/deadlock)

(def ^:private deadlock-event-type
  :pavlov/deadlock)

#?(:clj
   (def ^:private kill-signal
     ::kill-signal))

(defn- validate-bthreads!
  [named-bthreads caller]
  (when-not (map? named-bthreads)
    (throw (ex-info
            (str caller " requires a map of {bthread-name bthread}. "
                 "Use bid :priority or b/with-priority for ordering, "
                 "or deprecated tech.thomascothran.pavlov.bprogram.ephemeral "
                 "for legacy vector collections.")
            {:bthreads named-bthreads}))))

(defn- resolve-external-priority
  [opts]
  (let [p (get opts :external-event-priority external-priority)]
    (priority/validate-priority! p {:option :external-event-priority})))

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

  Pending events are kept in a vector so they are requested in submission
  order, a blocked event does not hold back unblocked events behind it, and
  duplicate submissions are selected once per submission."
  [external-event-priority]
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
         :request pending'
         :priority external-event-priority}]))))

(defn- with-external-events
  [named-bthreads external-event-priority]
  (assoc named-bthreads
         external-events-bthread-name
         (make-external-events-bthread external-event-priority)))

#?(:clj
   ;; Shared daemon scheduler for execute! :kill-after timeouts so repeated runs
   ;; do not create one executor thread per program.
   (def ^:private kill-after-scheduler
     (delay
       (Executors/newSingleThreadScheduledExecutor
        (reify java.util.concurrent.ThreadFactory
          (newThread [_ runnable]
            (doto (Thread. runnable "pavlov-kill-after-scheduler")
              (.setDaemon true))))))))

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

(defn- deliver-promise!
  [p v]
  #?(:clj (deliver p v)
     :cljs (when (compare-and-set! (get p :realized?) false true)
             ((get p :resolve) v))))

(defn- promise-realized?
  [p]
  #?(:clj (realized? p)
     :cljs @(get p :realized?)))

(defn- stopped-promise
  [program-opts]
  #?(:clj (get program-opts :stopped)
     :cljs (get-in program-opts [:stopped :promise])))

(defn- cancel-timeout-task!
  [task]
  (when task
    #?(:clj (.cancel ^ScheduledFuture task false)
       :cljs (js/clearTimeout task))))

(defn- register-timeout-task!
  [program-opts task]
  (let [!timeout-task (get program-opts :!timeout-task)]
    (when-not (compare-and-set! !timeout-task nil task)
      (cancel-timeout-task! task))))

(defn- clear-timeout-task!
  [program-opts]
  (let [!timeout-task (get program-opts :!timeout-task)
        [old _] (swap-vals! !timeout-task (constantly ::stopped))]
    (when (and (some? old) (not= ::stopped old))
      (cancel-timeout-task! old))))

(defn- set-stopped!
  [program-opts terminal-event]
  (clear-timeout-task! program-opts)
  (deliver-promise! (get program-opts :stopped) terminal-event))

(defn- stopped?
  [program-opts]
  (boolean (promise-realized? (get program-opts :stopped))))

#?(:clj
   (defn- kill-signal?
     [item]
     (= kill-signal item))
   :cljs
   (defn- kill-signal?
     [_]
     false))

#?(:clj
   (defn- blocking-queue?
     "Return true on CLJ when `q` is a legacy blocking `BProgramQueue` that does
     not implement `NonBlockingQueue`."
     [q]
     (and (some? q)
          (not (instance? Queue q))
          (not (satisfies? bp-proto/NonBlockingQueue q))))
   :cljs
   (defn- blocking-queue?
     [_]
     false))

(defn- drain-pending-items!
  [program-opts]
  (let [in-queue (get program-opts :in-queue)]
    (if (or (nil? in-queue) (get program-opts :blocking-queue?))
      []
      (bp-proto/drain! in-queue))))

(defn- partition-pending-items
  [items]
  (reduce (fn [acc item]
            (cond
              (kill-signal? item)
              (reduced (assoc acc :killed? true))

              (= external-events-submitted (event/type item))
              (update acc :external-events into (get item :events))

              :else
              (update acc :control-events conj item)))
          {:killed? false
           :external-events []
           :control-events []}
          items))

(defn- handle-event!
  ([bprogram program-opts event]
   (handle-event! bprogram program-opts event []))
  ([bprogram program-opts event initial-controls]
   (loop [event' event
          pending-controls initial-controls]
     (when-not (stopped? program-opts)
       (let [!state (get program-opts :!state)
             publisher (get program-opts :publisher)
             _ (swap! !state state/step event')
             terminate? (event/terminal? event')

             notification-result
             (when-not (= external-events-submitted (event/type event'))
               (pub/notify! publisher event' bprogram))

             replies
             (if (seq notification-result)
               (into []
                     (comp (map :event)
                           (filter some?))
                     notification-result)
               [])]

         (cond (stopped? program-opts)
               nil

               terminate?
               (set-stopped! program-opts event')

               :else
               ;; Drain queued external submissions and control events (such as
               ;; stop!) alongside subscriber replies before selecting the next
               ;; event so external submissions register ahead of execute!'s
               ;; deadlock detector (and can preempt cascades at high priority),
               ;; while graceful stop! controls run once work reaches quiescence
               ;; or would otherwise deadlock.
               (let [drained (drain-pending-items! program-opts)]
                 (if (and (empty? drained) (empty? replies))
                   (when-not (stopped? program-opts)
                     (let [next-event (get @!state :next-event)]
                       (cond
                         (and (seq pending-controls)
                              (or (nil? next-event)
                                  (= deadlock-event-type (event/type next-event))))
                         (recur (first pending-controls) (subvec pending-controls 1))

                         (some? next-event)
                         (recur next-event pending-controls))))
                   (let [{:keys [killed? external-events control-events]}
                         (partition-pending-items drained)]
                     (when-not (or killed? (stopped? program-opts))
                       (let [combined-external (into external-events replies)
                             next-state (if (seq combined-external)
                                          (swap! !state state/step
                                                 (external-events-submission combined-external))
                                          @!state)
                             next-event (get next-state :next-event)
                             controls (into pending-controls control-events)]
                         (cond
                           (and (seq controls)
                                (or (nil? next-event)
                                    (= deadlock-event-type (event/type next-event))))
                           (recur (first controls) (subvec controls 1))

                           (some? next-event)
                           (recur next-event controls)))))))))))))

(defn- process-pending-batch!
  [bprogram program-opts items check-state?]
  (when (or check-state? (seq items))
    (let [{:keys [killed? external-events control-events]}
          (partition-pending-items items)]
      (when-not (or killed? (stopped? program-opts))
        (let [!state (get program-opts :!state)]
          (when (seq external-events)
            (swap! !state state/step
                   (external-events-submission external-events)))
          (let [next-event (get @!state :next-event)]
            (cond
              (and (seq control-events)
                   (or (nil? next-event)
                       (= deadlock-event-type (event/type next-event))))
              (handle-event! bprogram
                             program-opts
                             (first control-events)
                             (subvec control-events 1))

              (some? next-event)
              (handle-event! bprogram program-opts next-event control-events))))))))

(defn- run-drain-loop!
  "Single-runner non-blocking drain loop shared by both `:sync` (`execute!`)
  and `:async` (`make-program!`) drivers.

  Coordinates via `!runner` (`:idle` / `:running` / `:dirty`) so at most one
  runner mutates `!state` at any time and concurrent enqueues cannot be lost."
  [bprogram program-opts initial-check-state?]
  (let [!runner (get program-opts :!runner)]
    (try
      (loop [check-state? initial-check-state?]
        (when-not (stopped? program-opts)
          (when !runner (reset! !runner :running))
          (let [items (drain-pending-items! program-opts)]
            (process-pending-batch! bprogram program-opts items check-state?))
          (when-not (stopped? program-opts)
            (when (and !runner
                       (not (compare-and-set! !runner :running :idle)))
              (recur false)))))
      (catch #?(:clj Throwable :cljs :default) e
        (when !runner (reset! !runner :idle))
        (throw e)))))

(defn- schedule-drain!
  [bprogram program-opts check-state?]
  #?(:clj (future (run-drain-loop! bprogram program-opts check-state?))
     :cljs (js/setTimeout #(run-drain-loop! bprogram program-opts check-state?) 0)))

#?(:clj
   (defn- run-blocking-event-loop!
     [bprogram program-opts run-initial?]
     (let [stopped (get program-opts :stopped)
           in-queue (get program-opts :in-queue)]
       (loop [next-event' (when run-initial?
                            (some-> program-opts
                                    (get :!state)
                                    deref
                                    (get :next-event)))]
         (when-not (realized? stopped)
           (when (some? next-event')
             (handle-event! bprogram program-opts next-event'))
           (when-not (or (realized? stopped)
                         (event/terminal? next-event'))
             (let [next-event (bp-proto/pop in-queue)]
               (when-not (= kill-signal next-event)
                 (recur next-event)))))))))

(defn- enqueue-event!
  [bprogram program-opts event]
  (when-not (stopped? program-opts)
    (let [in-queue (get program-opts :in-queue)]
      (if (get program-opts :blocking-queue?)
        #?(:clj (bp-proto/conj in-queue event)
           :cljs nil)
        (do
          (bp-proto/enqueue! in-queue event)
          (let [[prev _] (swap-vals! (get program-opts :!runner)
                                     (fn [s]
                                       (if (= :idle s)
                                         :running
                                         :dirty)))]
            (when (= :idle prev)
              (schedule-drain! bprogram program-opts false))))))))

(defn- start-sync!
  "Drive the initial super-step synchronously on the caller thread.

  For pure programs (and synchronous subscribers), runs to termination on the
  caller thread with no background thread or timer. If the program reaches
  quiescence without terminating, later submissions resume asynchronously."
  [bprogram program-opts]
  (if (get program-opts :blocking-queue?)
    #?(:clj (let [next-event (get @(get program-opts :!state) :next-event)]
              (when (and (some? next-event)
                         (not (stopped? program-opts)))
                (handle-event! bprogram program-opts next-event))
              (when-not (stopped? program-opts)
                (future (run-blocking-event-loop! bprogram program-opts false))))
       :cljs nil)
    (when (compare-and-set! (get program-opts :!runner) :idle :running)
      (run-drain-loop! bprogram program-opts true))))

(defn- start-async!
  "Schedule initial execution asynchronously (CLJ `future`, CLJS/Squint
  `js/setTimeout`) when an initial event is ready, or leave the runner idle
  until external input arrives."
  [bprogram program-opts]
  (if (get program-opts :blocking-queue?)
    #?(:clj (future (run-blocking-event-loop! bprogram program-opts true))
       :cljs nil)
    (when (and (some? (get @(get program-opts :!state) :next-event))
               (compare-and-set! (get program-opts :!runner) :idle :running))
      (schedule-drain! bprogram program-opts true))))

(defn- kill-program!
  "Force-terminate a running program and return its stopped promise.

  For legacy blocking queues on CLJ, realizing `:stopped` first and then
  enqueuing a private wakeup sentinel ensures an idle blocking loop exits
  promptly without treating the sentinel as a real event."
  [program-opts]
  (set-stopped! program-opts {:type :pavlov/kill
                              :terminal true})
  #?(:clj (when (get program-opts :blocking-queue?)
            (bp-proto/conj (get program-opts :in-queue) kill-signal)))
  (stopped-promise program-opts))

(defn- stop-program!
  [bprogram program-opts]
  (enqueue-event! bprogram
                  program-opts
                  {:type :pavlov/terminate
                   :terminal true})
  (stopped-promise program-opts))

(defn- make-program*
  [named-bthreads opts]
  (let [event-selector (get opts :event-selector)
        event-matcher (get opts :event-matcher)
        init-opts (when (or (some? event-selector) (some? event-matcher))
                    (cond-> {}
                      (some? event-selector) (assoc :event-selector event-selector)
                      (some? event-matcher) (assoc :event-matcher event-matcher)))
        initial-state (state/init named-bthreads init-opts)
        !state (atom initial-state)
        in-queue (or (get opts :in-queue) (make-queue))
        publisher (get opts :publisher
                       (pub-default/make-publisher!
                        (cond-> {:subscribers (get opts :subscribers {})}
                          (contains? opts :on-error)
                          (assoc :on-error (get opts :on-error)))))
        stopped #?(:clj (promise)
                   :cljs (deferred-promise))

        program-opts
        {:!state !state
         :in-queue in-queue
         :blocking-queue? (blocking-queue? in-queue)
         :stopped stopped
         :!runner (atom :idle)
         :!timeout-task (atom nil)
         :publisher publisher}

        bprogram
        (reify
          bp-proto/BProgram
          (stop! [this]
            (stop-program! this program-opts))
          (stopped [_]
            (stopped-promise program-opts))
          (kill! [_]
            (kill-program! program-opts))
          (subscribe! [_ k f]
            (pub/subscribe! publisher k f))
          (unsubscribe! [_ k]
            (pub/unsubscribe! publisher k))
          (submit-event! [this event]
            (enqueue-event! this program-opts
                            (external-events-submission [event])))

          bp-proto/BProgramIntrospectable
          (bthread->bids [_]
            (dissoc (get @!state :bthread->bid)
                    external-events-bthread-name
                    deadlock-bthread-name
                    requested-event-bthread-name)))]

    {:bprogram bprogram
     :program-opts program-opts}))

(defn make-program!
  "Internal implementation for `tech.thomascothran.pavlov.bprogram/make-program!`."
  [named-bthreads opts]
  (validate-bthreads! named-bthreads "bprogram/make-program!")
  (let [ext-priority (resolve-external-priority opts)
        bthreads' (with-external-events named-bthreads ext-priority)
        {:keys [bprogram program-opts]} (make-program* bthreads' opts)]
    (start-async! bprogram program-opts)
    bprogram))

(defn execute!
  "Internal implementation for `tech.thomascothran.pavlov.bprogram/execute!`."
  [named-bthreads opts]
  (validate-bthreads! named-bthreads "bprogram/execute!")
  (let [ext-priority (resolve-external-priority opts)
        requested-event (get opts :request-event)
        requested-event-bthread
        (when (some? requested-event)
          (b/bids [{:request #{requested-event}}]))
        kill-after (get opts :kill-after)
        bthreads'
        (cond-> named-bthreads
          requested-event-bthread
          (assoc requested-event-bthread-name requested-event-bthread)

          true
          (with-external-events ext-priority)

          (get opts :terminate-on-deadlock true)
          (assoc deadlock-bthread-name {:request #{{:type deadlock-event-type
                                                    :terminal true}}
                                        :priority ##-Inf}))
        {:keys [bprogram program-opts]} (make-program* bthreads' opts)
        stopped-p (bp-proto/stopped bprogram)]
    #?(:clj
       (do
         (when kill-after
           (let [killfn (fn [] (bp-proto/kill! bprogram))
                 timeout-task (.schedule @kill-after-scheduler
                                         ^Runnable killfn
                                         (long kill-after)
                                         TimeUnit/MILLISECONDS)]
             (register-timeout-task! program-opts timeout-task)))
         (start-sync! bprogram program-opts))
       :cljs
       (do
         (start-sync! bprogram program-opts)
         (when (and kill-after (not (stopped? program-opts)))
           (let [killfn (fn [] (bp-proto/kill! bprogram))
                 timeout-task (js/setTimeout killfn kill-after)]
             (register-timeout-task! program-opts timeout-task)))))
    stopped-p))
