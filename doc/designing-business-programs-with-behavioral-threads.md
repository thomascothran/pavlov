# Designing Business Programs with Bthreads

This tutorial explains how to design business programs using the behavioral programming paradigm. It serves both as a tutorial for writing behavioral programs in Pavlov, and as a guide to writing real-world applications with complex business logic.

The core challenge we will be addressing is that business processes are rife with implicit branching, cross-cutting rules, and environment-driven alternatives (credit checks, fraud flags, supervisor overrides). We will see how behavioral programming is a simple approach that lets us:

- Write business rules as isolated, composable units
- Create branching scenarios automatically
- Visualize those branching scenarios with a point-and-click UI
  + You can use this for visualizing your application as you are developing it, for demoing to a domain expert, or for letting an LLM explore the behavior of your application (via `nav`)
- Run a model checker to verify your program.

You may even be convinced that model-checker-driven development is superior to REPL-driven development!

## What is Behavioral Programming?

Behavioral programming maximizes loose coupling. We use independent behavioral threads (bthreads) for each individual behavior. Bthreads communicate via events: they are notified of the events to which they subscribe, and they communicate by returning bids that request, wait for, and block events.

Behavioral programs (bprograms) compose bthreads and wire up the events so that each bthread is notified when an event to which it is subscribed occurs. Then the bprogram selects the next event, notifying all the bthreads subscribed to those events.

### Selection Algorithm

The next event is selected with the following algorithm:

- Find all active bids requesting unblocked events
- Pick the highest numeric bid `:priority` tier among them (omitted `:priority` defaults to `0`; higher numbers win)
- Select an unblocked requested event from a bid in that winning tier (if the bid's `:request` is an ordered vector, pick its first unblocked event; if it is a set, pick non-deterministically)

If multiple bids share the winning priority—or a bid requests a set of events—the selection is non-deterministic.

Bthreads are always passed as a map of `{bthread-name bthread}`. Express priority between bids with numeric `:priority` on a bid, or wrap a bthread with `b/with-priority` when you want a default priority other than `0`. Within a single bid, an ordered vector `:request` prioritizes earlier events over later ones, while a set `:request` gives them equal priority.

Let's take two bthreads:

```clojure
(require '[tech.thomascothran.pavlov.bthread :as b])

(defn make-bthread-a
  []
  ;; b/scenario creates a bthread that advances through the bids in order
  (b/scenario [{:request #{:event-1 :event-2}}])) ;; <- equal priority (non-deterministic)

(defn make-bthread-b
  []
  (b/scenario [{:request [:event-3 :event-4]}])) ;; <- ordered within this bid

(defn make-bthreads-with-priority
  []
  {:bthread-a (b/with-priority 1 (make-bthread-a)) ;; priority 1 beats default 0
   :bthread-b (make-bthread-b)})

(defn make-bthreads-without-priority
  []
  {:bthread-a (make-bthread-a)   ;; default priority 0
   :bthread-b (make-bthread-b)}) ;; default priority 0
```

Most of the time, you do not need explicit priorities. By leaving bids at the default priority `0`, competing requests create a *branch* in execution paths.

### Program Lifecycle

The behavioral program will continue to select the next event and then notify each subscribed bthread until:

1. there are no requested, unblocked events, or
2. an event is selected that has `:terminal` set to `true`

At that point, if you used `tech.thomascothran.pavlov.bprogram/execute!`, the promise will be delivered with the terminal event. When no remaining events can be selected, a terminal `:pavlov/deadlock` event is delivered. When a `:terminal` event is selected, that terminal event is delivered.

Generally, you want to use a `:terminal` event to close the bprogram. Bprograms may be executed as a function call.

Bprograms may be run in other ways, such as a long-running process that listens for events. Bthread state can also be saved with `b/state` and restored with `b/set-state`, which lets a program be persisted between events. Those options are outside the scope of this tutorial.

## Domain

Quality business applications need to express the domain. Imagine building a banking application, and using event storming to identify the following events that occur when a new customer wants to open an account.

- `:application-submitted` - the event that starts the process
- `:request-cip-verification` - verify the identity of the applicant (Customer Identification Program, or CIP). This can result in:
  + `:cip-verified`
  + `:cip-failed`, which should result in the `:application-declined` event
- `:ofac-screening-requested` - ensure the customer is not on the OFAC sanctions list
  + `:ofac-hit` should result in the `:application-declined` event
  + `:ofac-clear`
- `:initial-deposit-requested` - after CIP verification and clearance through OFAC

Of course, we know that the business rules are more complex, but this gives us a starting point.

Now we move on to our business rules. Some business rules pertain to order:

1. `:request-cip-verification` must occur (and either succeed or fail) before `:initial-deposit-requested`.
2. `:ofac-screening-requested` must be done before account creation.

Other business rules regard necessary relationships between events:

1. If `:cip-failed` happens, then `:application-declined` must follow
2. If `:ofac-hit` happens, then `:application-declined` must follow.


### Domain Rules Bthreads

Let's create our domain rules bthreads with `b/scenario`. Each scenario advances
through a sequence of bids as its requested or waited-on events occur, and
terminates when the sequence is exhausted.

```clojure
(ns demo.bank.domain
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.viz.portal :as pvp]
            [tech.thomascothran.pavlov.model.check :as check]))

(defn make-request-cip-verification-bthread
  []
  (b/scenario [{:wait-on #{:application-submitted}}
               {:request #{{:type :request-cip-verification}}}]))

(defn make-request-ofac-screening-bthread
  []
  (b/scenario [{:wait-on #{:application-submitted}}
               {:request #{{:type :ofac-screening-requested}}}]))
```

When an application is submitted, then we request CIP verification and OFAC screening. We need to decline the application if either returns a negative result:

```clojure
(defn make-cip-failure-rule-bthread
  []
  (b/scenario [{:wait-on #{:cip-failed}}
               {:request #{{:type :application-declined}}}]))

(defn make-ofac-hit-rule-bthread
  []
  (b/scenario [{:wait-on #{:ofac-hit}}
               {:request #{{:type :application-declined}}}]))
```

We can't forget to request our initial deposit:

```clojure
(defn make-request-initial-deposit-bthread
  []
  (b/scenario [{:request #{{:type :initial-deposit-requested}}}]))
```

But wait! Don't we have rules about when to request that deposit?

We do, but these rules should be decoupled. Some policies about when to request the initial deposit may be mandatory. Others may change. The rules about when the initial deposit should be requested should be able to change independently as policies and regulations change.

So we add separate rules:


```clojure
(defn make-block-deposit-until-cip-verified
  []
  (b/scenario [{:block #{:initial-deposit-requested}
                :wait-on #{:cip-verified}}]))

(defn make-block-deposit-until-ofac-cleared
  []
  (b/scenario [{:block #{:initial-deposit-requested}
                :wait-on #{:ofac-clear}}]))
```

We *block* the request for an initial deposit until the CIP verification and OFAC clearance events occur. The bank policy could change to permit requesting the initial deposit before the OFAC screen clears, so long as the account is not opened first.

Note that we can change this business rule in one place, without complecting rules in a `cond` expression.

We need a few more business rules:

```clojure
(defn make-open-on-funding-bthread
  []
  (b/scenario [{:wait-on #{:initial-deposit-paid}}
               {:request #{{:type :account-opened}}}]))
```

Now, we want to verify our system is correct. For that, we will need a few more bthreads.

### Environment Bthreads

Environment bthreads request events that come from the environment (i.e., from actions outside the system).

Crucially, this lets us introduce branches:

```clojure
(defn make-environment-bthreads-v1
  []
  {::application-submitted
   (b/scenario [{:request #{{:type :application-submitted}}}])

   ::pay-deposit
   (b/scenario [{:request #{{:type :initial-deposit-paid}}}])})
```

We request events that happen when the customer submits their application and when they pay the initial deposit.

Note that we are using these environment bthreads to *simulate* events; we would not use these bthreads outside of a test context.

Because both bthreads use the default bid priority (`0`), their requests compete equally: either event can happen first. Each such choice is a branch, which lets us use Pavlov's bthread explorer to click through the execution paths of our application.

#### Pavlov Bprogram Visualizer

Pavlov has a built-in visualizer for bprograms that lets us see the bthreads and their states as the program executes.

![bprogram visualizer](./assets/cytoscape-viz.png)

The visualizer exports an HTML file. This snippet and the next one use `make-bthreads-v1` and `safety-bthreads-v1`, which are defined in the [Model Checking](#model-checking) section below.

```clojure
(do (require '[tech.thomascothran.pavlov.viz.cytoscape-html :as ch])
    (require '[tech.thomascothran.pavlov.graph :as graph])

    (def btrds
      (reduce into
              (safety-bthreads-v1)
              [(make-bthreads-v1)
               (make-environment-bthreads-v1)]))

    (spit "bank-rules.html"
          (-> (graph/->lts btrds)
              (ch/lts->html))))
```

#### Pavlov Program Explorer

Using `nav`, we can open up our bthreads in Portal and click through all the diverging paths. Or you (or an LLM) can use nav at the REPL.

So we add a comment block:

```clojure

(comment
  (require '[portal.api :as portal])

  (do (def p (portal/open))
      (add-tap #'portal/submit))

  (-> (reduce into (safety-bthreads-v1)
              [(make-bthreads-v1)
               (make-environment-bthreads-v1)])

      (pvp/bthreads->navigable)
      (tap>)))
```

And we see the bthread explorer:

![portal bthread explorer step 1](./assets/explorer1.png)

By leveraging Portal's nav support, we can select an event and move the application down that execution path. Let's double-click `:application-submitted`.

![portal bthread explorer step 2](./assets/explorer2.png)

We can use the back button to go back, and then follow a different execution path.

If you are observant, you might notice that we have a bug. We can find bugs like this automatically, using Pavlov's model checking.

For that, we will need to introduce another way we can use bthreads: as expressing invariants.

### Safety Bthreads

Safety bthreads are used to detect things that should not happen.

For example, we might have a rule that says that an account should not be opened unless the OFAC screen has cleared.

```clojure
(defn make-account-opening-requires-ofac-screening-bthread
  []
  (b/scenario [{:wait-on #{:account-opened}}
               {:request #{{:type :account-opened
                            :invariant-violated true}}}]
              {:until #{:ofac-clear}}))
```

This bthread can be read as:

- When the account is opened
- Request an `:account-opened` event that marks an invariant violation
- Unless the OFAC screen has already cleared.

The `:invariant-violated` property tells our model checker that this specific event should not be selected.

The `:until` option shuts the bthread down as soon as `:ofac-clear` occurs, whether before or after the account is opened. Once it has shut down, it will no longer request the `:account-opened` event with an invariant violation. Another bthread may request the `:account-opened` event, but (so long as that event does not have `:invariant-violated` set to true) the model checker will accept it as valid.

### Model Checking

We're going to wrap our bthreads into function calls to construct the domain and safety bthreads. The environment bthreads come from `make-environment-bthreads-v1`, defined above:

```clojure
(defn make-bthreads-v1
  []
  {::request-cip-verification-bthread
   (make-request-cip-verification-bthread)

   ::request-ofac-screening-bthread
   (make-request-ofac-screening-bthread)

   ::cip-failure-rule-bthread
   (make-cip-failure-rule-bthread)

   ::ofac-hit-rule-bthread
   (make-ofac-hit-rule-bthread)

   ::request-initial-deposit-bthread
   (make-request-initial-deposit-bthread)

   ::block-deposit-until-cip-verified
   (make-block-deposit-until-cip-verified)

   ::block-deposit-until-ofac-cleared
   (make-block-deposit-until-ofac-cleared)

   ::open-on-funding
   (make-open-on-funding-bthread)})

(defn safety-bthreads-v1
  []
  {::account-opening-requires-ofac-screening
   (make-account-opening-requires-ofac-screening-bthread)})
```

Now, let's see what our model checker has to say. If it returns `nil`, then no violation was found.

```clojure
(comment
  (-> {:bthreads (make-bthreads-v1)
       :environment-bthreads (make-environment-bthreads-v1)
       :safety-bthreads (safety-bthreads-v1)
       :check-deadlock? false}
      (check/check)
      tap>))
```

Here, however, we see there was a violation, and we know the exact execution path:

![model checker results in portal](./assets/model-results.png)

The model checker provides not only the path, but the state of the bthreads, which is very useful for debugging. (LLMs work great with this as well.)

To get our model to pass the check, we add another bthread and re-run the model checker. This becomes our iterative cycle: add safety properties, run the model checker, and the model checker will indicate the next bthread to be written.

## Append-Only Programming

Because our business rules are naturally decoupled, we are free to compose them as we like. For example, some domain bthreads may be used both by consumer and business account openings. Again, some rules apply to both initial deposits and ordinary deposits.

Further, we would append other types of bthreads that do IO, such as read or write to a database or make API calls. Because bthreads are composed, during unit testing we can simply use environment bthreads to simulate the possible results from a database call, and only use the IO bthread in QA and production environments.
