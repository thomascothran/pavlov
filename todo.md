# Pavlov Exploration & Visualization Roadmap (Chronological Order)

Goal: make behavioral programs intuitive, exploratory, and legible for product owners and developers who do not read Clojure or use a REPL.

---

## Completed — Phase 1 (`pavlov-explorer` Core 80/20)

- **[x] 1. Held-Back Requests (`explorer.position`, `explorer.page`):** Always-visible **What is being held back** panel showing active requests that are blocked (with each blocker's `:wait-on` / `:request`, or *"waiting for nothing"* on permanent holds) or priority-deferred (via the representation-independent 3-way partition `active requests = choices ⊔ blocked ⊔ deferred`).
- **[x] 2. Open Promises / Hot-State Liveness (`explorer.program`, `explorer.position`, `explorer.page`):** Always-visible **Open promises** panel for `{:hot true}` bids, a `hot` badge in the Bthreads drawer, and red liveness banners for premature finishes, stopping/getting stuck while hot, and uninterrupted hot revisit loops.
- **[x] 3. "Jump to" Wayfinding & Opt-In Outcome Radar (`explorer.wayfinding`):** Precomputed reverse-reachability and shortest-path index powering the **`Jump to`** modal (one-click shortest trace to findings, clean endings, or any event type from the current position or start) and opt-in **`Radar`** (`?radar=1`) outcome lookahead badges on choices.
- **[x] 4. Interactive "What-If" Rule Muting (`explorer.whatif`):** URL-driven `?mute=...` switches in the Bthreads drawer with a bounded variant cache and a **What-If mode** banner comparing the muted run against baseline (new findings with jump links, gained/lost endings and events, genuinely resolved findings, and **not checked** findings when a reporting bthread is muted).

---

## Phase 2 — Code-Generated Live Sequence Chart (`mermaid-lsc`) Gallery

Rather than embedding a single-trace chart inside Explorer, Phase 2 generates a **standalone gallery of Live Sequence Charts directly from a group of business-logic bthreads** (in `modules/pavlov-devtools`, e.g. `tech.thomascothran.pavlov.viz.lsc`, sibling to `viz.cytoscape-html`).

Why separate from Explorer and model checking:
- **Explorer** is an interactive simulator for stepping through one run at a time; **model checking** exhaustively verifies every interleaving across environment and safety harnesses.
- **The LSC Gallery** is a *product-readable specification & review artifact* generated from code (such as `demo.bank.domain/make-bthreads-v1`) that can be written to a static HTML or Markdown file, attached to a PR, or shared in Slack/docs without a running JVM.

### 5. [ ] Business Bthreads → LSC Scenario Gallery (`viz.lsc`)
- **What:** Take a group of business-logic bthreads (without requiring `:environment-bthreads` or `:safety-bthreads`) and generate a gallery of `lsc-alpha existential` scenario cards showing how the rules interact across distinct business stories:
  1. **Super-step quiescence:** Whenever internal business bthreads have unblocked requests, run those internal reactions to completion before `env` supplies the next external event—eliminating noisy mid-reaction interleavings.
  2. **Zero-config `env` synthesis (+ optional `:inputs` & `:exclusive` hints):** At quiescent states, drive active `:wait-on` event types from `env` (at most once per path by default so persistent listeners terminate), with optional `:inputs` (sample payloads when rules branch on event data) and `:exclusive` sets (such as `[#{:cip-verified :cip-failed} #{:ofac-clear :ofac-hit}]`) so mutually exclusive external outcomes never mix in one story.
  3. **Partial-order story folding:** Group explored runs by their per-lifeline causal footprint (`{bthread -> local-events}`), collapsing `N!` concurrent orderings (e.g., `CIP` before `OFAC` vs. `OFAC` before `CIP`) into **one Existential LSC card** per distinct business story, annotated with how many orderings it folds.
  4. **LSC translation & outputs:**
     - Active participating bthreads become `participant` lifelines; external triggers and sinks use `env`; multi-listener broadcasts use `simultaneous`; hot bids and end-of-story blocked requests appear as LSC temperatures/conditions/notes.
     - Expose pure data (`bthreads->charts`), a self-contained browser gallery (`bthreads->html` rendering SVGs via `mermaid-lsc` with **Copy LSC**, **Download SVG**, and `#z=` **Open in LSC Playground** links), and Markdown output (`bthreads->markdown`).
- **Why here:** Gives product owners an immediate, whole-feature visual overview from just the business bthreads—often surfacing emergent gaps (like unscreened account funding) visually even before formal safety bthreads are written.

### 6. [ ] Single Bthread → Universal LSC ("Rulebook Tab / Cards")
- **What:** Extend `viz.lsc` to optionally render individual business or safety bthreads as standalone `lsc-alpha universal` rule cards (`env` ↔ `rule`) alongside the scenario gallery—covering wait-then-request, `b/after-all` (`coregion` prechart), guards/blockers (`visible` watched events), and safety bthreads (forbidden precharts)—via constructor metadata or isolated bthread probing, with honest fallbacks for opaque stateful `b/step` functions.
- **Why here:** Pairs naturally with Item 5's gallery so a reader can view both *"each rule on its own"* (Universal LSCs) and *"the stories the rules produce together"* (Existential LSCs).

### 7. [ ] Pin / Export a Trace or Gallery Card as an Executable `.lsc`
- **What:** Export any generated scenario or Explorer trace as either an **Existential `.lsc`** (*"this scenario must remain possible"*) or a **Forbidden Universal `.lsc`** (*"this sequence must never happen"*), formatted so message names match Pavlov event types directly.
- **Why here:** Closes the loop with `lsc-pavlov`, turning a reviewed chart into both living documentation and an executable `model.check` regression bthread.

---

## Phase 3 — Product Views & Team / CI Workflows

### 8. [ ] Behavioral PR Diffs (`Gallery / LTS_base` vs. `Gallery / LTS_head`)
- **What:** CLI / CI helper comparing two versions of a bthread group and emitting a Markdown/HTML summary of newly possible scenarios, newly blocked scenarios (naming the blocking rule), and new/resolved violations—illustrated directly with Item 5's LSC gallery cards.
- **Why here:** Reuses `viz.lsc` directly so non-Clojure reviewers can see behavioral changes in pull requests.

### 9. [ ] Side-by-Side Domain Projection ("Live Entity Card" in Explorer)
- **What:** Let a catalogue entry in `pavlov-explorer` supply an optional pure projection `(fn [trace-events] view-data)` so Explorer renders a live business entity summary updating alongside the event trail.
- **Why here:** Bridges raw domain events to domain state during interactive walkthroughs without coupling domain bthreads to UI code.

### 10. [ ] Causal Provenance Slice ("Why Did This Event Happen?")
- **What:** Clicking a step in an Explorer trace (or LSC card) highlights its backward causal chain—who requested it, what earlier event woke that requester, and which earlier step lifted a block that had been holding it back—dimming unrelated concurrent events.

---

## Phase 4 — Whole-Program Graph Compression

### 11. [ ] Diamond-Collapsed "Watershed Map"
- **What:** Detect commuting concurrency diamonds in `graph/->lts` and collapse `N!` concurrency grids into parallel pills (`CIP ∥ OFAC`), branching only at true semantic "watershed" forks that change reachable outcomes (paired with an Outcome Funnel overview).
- **Why last:** Highest graph-layout complexity, while Explorer wayfinding (Phase 1) and the partial-order folded LSC Gallery (Phase 2) already cover both interactive navigation and high-level visual review.
