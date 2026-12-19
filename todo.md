# Pavlov Exploration & Visualization Roadmap (Chronological Order)

Goal: make behavioral programs intuitive, exploratory, and legible for product owners and developers who do not read Clojure or use a REPL.

Items are ordered chronologically so that:
1. Early items deliver the **80/20 high-impact payoff** using data `graph/->lts` already produces.
2. Shared foundations (reverse-reachability, trace-to-LSC, commuting-diamond folding) are built once and reused by later items.

---

## Phase 1 — Core 80/20 in `pavlov-explorer` (Immediate BP Intuition & Navigation)

### 1. See What Is Being Held Back (Blocked & Priority-Deferred Requests)
- **[x] 1a. Blocked requests (first pass):** Right below **What can happen next** in Explorer, always show a **What is being held back** panel (with an empty state when nothing is held back). List every active request whose event type is currently blocked, who requested it, every bthread blocking it, and what each blocker is waiting for (or requesting, or *"waiting for nothing"* on a permanent hold).
- **[x] 1b. Priority-deferred requests (second pass):** Derived via the representation-independent 3-way partition (`active requests = choices ⊔ blocked ⊔ deferred`), so it works without coupling Explorer to how Pavlov encodes priority (ordered vectors today, or numeric default-`0` priorities in the future). Surfaces unblocked requests that did not win selection alongside the higher-priority bthreads or same-bthread requests ahead of them.
- **Why first:** Zero new graph algorithms or external dependencies (`:requests`, `:blocks`, `:waits`, and `:bthreads-by-priority` already exist in `graph/->lts`). Immediately makes BP's defining mechanic—negative causality—visceral and explains deadlocks without opening Clojure code.

### 2. [x] Show Open Promises (Hot-State Liveness)
- **What:** Surface active `{:hot true}` bids on the current position in an always-visible **Open promises** panel (with a `hot` badge in the Bthreads drawer), and upgrade position banners to catch all three hot-state liveness failures (premature finish, stopping/getting stuck while hot, and uninterrupted hot revisit loops). Also added a post-payment `:hot true` shipping obligation to `Order fulfilment` in `demo.clj`.
- **Why here:** Tiny delta right alongside Item 1; `->lts` already tracks `:hot` and `:bthread->bid`. Completes the local picture of "what can happen, what is held back, and what is owed."

### 3. [x] "Take Me To..." Wayfinding & Opt-In Outcome Radar
- **What:** Added `explorer.wayfinding` with a precomputed reverse-reachability + root shortest-path index in `explorer.program`:
  - **Jump to (`Jump to` topbar button + modal with live filter):** jump straight to the shortest trace for any finding (rule violation, unfulfilled promise, hot loop, or stuck state), clean ending, or reachable event type — extending the current trace (`+K steps from here`) when reachable ahead and falling back to `from start` otherwise, without falsely flagging truncated frontiers.
  - **Outcome Radar (`Radar` topbar toggle, `?radar=1`, off by default):** badges each choice with reachable outcomes (`can finish`, `can violate rule`, `can break promise`, `can get stuck`, `no path to finish`, `reaches exploration limit`).
- **Why here:** Turns Explorer from blind manual clicking into goal-directed exploration before we add sequence diagrams and sandboxes.

### 4. [x] Interactive "What-If" Rule Muting (Counterfactual Sandbox)
- **What:** Added `?mute=...` URL-driven counterfactual muting for any configured bthread (`rule`, `environment`, or `safety check`) with Mute/Unmute switches in the Bthreads drawer, a bounded per-program variant cache (cleared on reload), and a **What-If mode** banner (`explorer.whatif`) summarizing new findings (with jump links), newly unlocked/lost endings and events, genuinely resolved findings, and findings marked **not checked** when their reporting bthread was muted.
- **Why here:** Reuses Item 1 (seeing unblocked requests move into choices) and Item 3 (jumping directly to new counterexamples when muting a rule breaks an invariant or promise).

---

## Phase 2 — Live Sequence Charts (`mermaid-lsc`) Integration

### 5. [ ] Trace / Witness → Existential LSC ("Scenario Storyboard")
- **What:** Deterministically translate any single trace (the user's current Explorer trail, or any witness from Item 3 / `model.check/check`) into an `lsc-alpha existential` chart rendered via `mermaid-lsc`:
  - **Sender:** requesting bthread(s) (or `env` for `:environment` bthreads).
  - **Receiver(s):** woken waiting bthreads (`simultaneous` when several wake, or `env` when none wake).
  - **Annotations:** `hot progress` / `cold progress` from Item 2, blocked-request notes from Item 1, and hot `condition <safety>: false` on violations.
  - **Lifeline grouping:** group by namespace/domain prefix by default, expandable to individual bthreads.
- **Why here:** Linear traces require no partial-order folding or static code analysis—100% deterministic from LTS transitions—and unlock shareable visual stories for PMs, Slack, and PRDs.

### 6. [ ] Full-Circle "Play-In": Pin an Explorer Trace → Export Executable `.lsc`
- **What:** From any trace in Explorer, export either:
  - an **Existential `.lsc`** (*"this scenario must remain possible"*), or
  - a **Forbidden Universal `.lsc`** (*"this sequence must never happen"*).
- **Why here:** Directly builds on Item 5's trace-to-LSC generator and closes the loop with `lsc-pavlov`, turning a PM's clicked walkthrough into living docs + an executable `model.check` regression bthread.

---

## Phase 3 — Product Views & Team / CI Workflows

### 7. [ ] Side-by-Side Domain Projection ("Live Entity Card")
- **What:** Let a catalogue entry provide an optional pure projection `(fn [trace-events] view-data)` so Explorer renders a live business entity summary (e.g., an Account Application status card) updating alongside the trace and LSC.
- **Why here:** Bridges raw domain events to business state for product owners without coupling domain bthreads to UI concerns.

### 8. [ ] Causal Provenance Slice ("Why Did This Event Happen?")
- **What:** Clicking a step in the trace or LSC highlights its backward causal chain—who requested it, what earlier event woke that requester, and which earlier step lifted a block that had been holding it back (from Item 1)—dimming unrelated concurrent events.
- **Why here:** Enhances both the Explorer trail and Item 5's LSC storyboard on longer traces (15+ steps).

### 9. [ ] Behavioral PR Diffs (`LTS_base` vs. `LTS_head`)
- **What:** CLI / CI tool comparing two versions of a program's LTS and emitting a Markdown/HTML summary of newly possible outcomes, newly blocked scenarios (naming the blocking rule), and new/resolved violations—illustrated with Item 5's Existential LSC SVGs.
- **Why here:** Reuses LTS reachability (Item 3) and witness-to-LSC rendering (Item 5) to bring non-Clojure reviewers into PRs.

---

## Phase 4 — Whole-Program Compression & Rule Synthesis (Higher Algorithmic Complexity)

### 10. [ ] Single Bthread → Universal LSC ("Visual Rulebook Cards")
- **What:** Render individual rule and safety bthreads as standalone `lsc-alpha universal` cards (`env` ↔ `rule`)—covering wait-then-request, `b/after-all` (`coregion` prechart), guards/blockers (`visible` watched events), and safety bthreads (forbidden precharts)—via constructor metadata or isolated bthread probing.
- **Why later:** Straightforward for declarative constructors (`b/scenario`, `b/after-all`), but requires careful fallback/probing boundaries for arbitrary stateful `b/step` functions so cards never misstate a rule.

### 11. [ ] Diamond-Collapsed "Watershed Map" & Partial-Order Folded LSCs
- **What:** Detect commuting concurrency diamonds in `->lts` (independent events on disjoint bthreads that reconverge to the exact same state and reachable outcomes) and fold them:
  - **Watershed Map:** whole-program overview graph that collapses `N!` concurrency grids into parallel pills (`CIP ∥ OFAC`) and branches only at true semantic forks ( plus an Outcome Funnel summary).
  - **Folded LSCs:** collapse commuting diamonds into concurrent lifelines / `coregion`s so a multi-bthread sub-program can be read as a handful of LSCs rather than dozens of interleaved traces.
- **Why last:** Highest algorithmic complexity (partial-order diamond equivalence + cycle layout), and Phases 1–2 already solve 80% of day-to-day exploration and communication needs.
