(ns tech.thomascothran.pavlov.explorer.page
  "HTML for the explorer. Every page is built from plain data: the catalogue
  entries, or a program (see `program/build`) and a position (see
  `position/locate`)."
  (:require [clojure.pprint :as pprint]
            [clojure.string :as str]
            [dev.onionpancakes.chassis.core :as c]
            [tech.thomascothran.pavlov.explorer.program :as program]
            [tech.thomascothran.pavlov.explorer.wayfinding :as wayfinding]
            [tech.thomascothran.pavlov.explorer.whatif :as whatif])
  (:import [java.net URLEncoder]))

;; ---------------------------------------------------------------------------
;; Addresses

(defn- mute-token
  [x]
  (if (string? x) x (program/bthread-token x)))

(defn- encode-param
  [s]
  (URLEncoder/encode (str s) "UTF-8"))

(defn href
  "Address of a position: a program id, the fingerprints of the trace, and
  optional view toggles (`:bthreads?`, `:radar?`, `:muted`)."
  ([program-id] (href program-id [] nil))
  ([program-id trace {:keys [bthreads? radar? muted]}]
   (let [mute-qs (map #(str "mute=" (encode-param %))
                      (sort (distinct (map mute-token muted))))
         qs (->> (concat [(when bthreads? "bthreads=1")
                          (when radar? "radar=1")]
                         mute-qs)
                 (remove nil?)
                 (str/join "&"))]
     (str "/p/" program-id
          (when (seq trace) (str "/" (str/join "." trace)))
          (when (seq qs) (str "?" qs))))))

;; ---------------------------------------------------------------------------
;; Events and names

(def ^:private flag-keys
  "Keys Pavlov reads from an event. They are reported in words where they
  matter, so they are left out of an event's data rows."
  [:type :terminal :invariant-violated])

(defn- pretty
  [x width]
  (binding [pprint/*print-right-margin* width]
    (str/trimr (with-out-str (pprint/pprint x)))))

(defn- fields
  [event]
  (when (map? event)
    (apply dissoc event flag-keys)))

(defn- name-html
  [bthread-name]
  (let [s (pr-str bthread-name)
        i (str/last-index-of s "/")]
    (if i
      (list [:span.ns (subs s 0 (inc i))] (subs s (inc i)))
      s)))

(def ^:private role-label
  {:rule "rule" :environment "environment" :safety "safety check" :spawned "spawned"})

(defn- pill
  [role]
  [:span {:class (str "pill " (name role))} (role-label role)])

(defn- role-of
  [program bthread-name]
  (get-in program [:roles bthread-name] :spawned))

(defn- event-line
  "An event on one line: its type, then its data, cut short if long."
  [{:keys [event type]}]
  (let [data (str/join " " (map (fn [[k v]] (str (pr-str k) " " (pr-str v)))
                                (fields event)))]
    (list [:span.ev-type (pr-str type)]
          (when (seq data) [:span.ev-data data]))))

(defn- fields-html
  "One row per key of a map event. Compact rows keep each value on one line;
  full rows pretty-print nested values."
  [{:keys [event]} full?]
  (when-let [fs (seq (fields event))]
    [:div {:class (str "fields" (when full? " full"))}
     (for [[k v] fs]
       (list [:span.k (pr-str k)]
             [:span {:class (str "v" (when (coll? v) " nested"))}
              (if full? (pretty v 44) (pr-str v))]))]))

(defn- requesters
  [program names]
  (interpose " "
             (for [n names]
               (list (pill (role-of program n)) " " [:span.mono (name-html n)]))))

;; ---------------------------------------------------------------------------
;; Page shell

(defn- shell
  [title & body]
  (str
   (c/html
    [c/doctype-html5
     [:html {:lang "en"}
      [:head
       [:meta {:charset "utf-8"}]
       [:meta {:name "viewport" :content "width=device-width, initial-scale=1.0"}]
       [:title title]
       [:link {:rel "stylesheet" :href "/assets/explorer.css"}]]
      [:body body [:script {:src "/assets/explorer.js"}]]]])))

(defn- topbar
  [crumb & tools]
  [:header.topbar
   [:a.brand {:href "/"} "PAVLOV_EXPLORER"]
   [:div.crumbs [:a {:href "/"} "Catalogue"] (when crumb (list " / " [:b crumb]))]
   (when (seq tools) [:div.tools tools])])

;; ---------------------------------------------------------------------------
;; Catalogue

(defn catalogue
  "The list of programs on offer. `notice` is shown above the list when set."
  [entries notice]
  (shell
   "Pavlov Explorer"
   (topbar nil)
   [:div.catalogue
    (when notice
      [:div.banner.notice [:h3 "Program not available"] [:p notice]])
    [:div.label.green "■ Programs on offer"]
    [:h1 "CHOOSE A " [:span "PROGRAM"]]
    [:p.muted "Pick a program to walk through it one event at a time."]
    [:div.cards
     (if (seq entries)
       (for [entry entries]
         [:div.card
          [:h3 (:name entry)]
          [:p (:description entry)]
          [:a.btn.primary {:href (href (program/program-id entry))} "Explore"]])
       [:p.muted "There are no programs to explore."])]]))

;; ---------------------------------------------------------------------------
;; Program page (the Trail)

(defn- reload-form
  [program-id trace opts]
  [:form {:method "post" :action (str "/p/" program-id "/reload")}
   [:input {:type "hidden" :name "trace" :value (str/join "." trace)}]
   (when (:bthreads? opts) [:input {:type "hidden" :name "bthreads" :value "1"}])
   (when (:radar? opts) [:input {:type "hidden" :name "radar" :value "1"}])
   (for [tok (sort (distinct (map mute-token (:muted opts))))]
     [:input {:type "hidden" :name "mute" :value tok}])
   [:button.btn {:type "submit" :title "Rebuild this program from its current code"}
    "Reload program"]])

(defn- trail
  [program-id {:keys [steps trace]} opts]
  (let [n (count steps)]
    [:section.panel.trail-panel
     [:h2 "How I got here"]
     [:ol.trail
      [:li {:class (when (zero? n) "here")}
       [:span.dot "▶"]
       [:a.step.start {:href (href program-id [] opts)} "START"]]
      (map-indexed
       (fn [k {:keys [edge options]}]
         (let [others (remove #(= edge %) options)
               before (subvec trace 0 k)]
           [:li {:class (when (= k (dec n)) "here")}
            [:span.dot (inc k)]
            [:a.step {:href (href program-id (subvec trace 0 (inc k)) opts)
                      :title "Go back to this point"}
             (event-line edge)]
            (if (seq others)
              [:details.alts {:open (= k (dec n))}
               [:summary (count others) (if (= 1 (count others)) " alternative" " alternatives")]
               (for [other others]
                 [:a.alt {:href (href program-id (conj before (:fingerprint other)) opts)
                          :title "Switch to this instead"}
                  [:span.dim "instead: "] (event-line other)])]
              [:div.alts.dim "no alternatives"])]))
       steps)]]))

(defn- here-card
  [program {:keys [steps]}]
  [:section.panel.bracket.herecard
   (if-let [{:keys [event type requested-by] :as edge} (:edge (peek steps))]
     (list [:div.label "Step " (count steps) " · what just happened"]
           [:div.big [:span.ev-type (pr-str type)]]
           (cond
             (not (map? event)) [:div.kw "This event carries no data."]
             (empty? (fields event)) [:div.kw "This event carries no other data."]
             :else (fields-html edge true))
           [:div.by.muted "requested by " (requesters program requested-by)])
     (list [:div.label "You are at"]
           [:div.big [:span.ev-type "THE START"]]
           [:div.muted (:description program)]))])

(defn- step-name
  [steps k]
  (if (zero? k)
    "the start"
    (str "step " k " (" (pr-str (:type (:edge (nth steps (dec k))))) ")")))

(defn- banner
  [program {:keys [steps trace]} opts {:keys [kind reason title text seen-at reported-by bthreads]}]
  (let [last-edge (:edge (peek steps))]
    [:div {:class (str "banner " (name kind))}
     [:h3 title]
     [:p (case kind
           :revisit (list "The program is in the same situation it was in at "
                          [:a {:href (href (:id program) (subvec trace 0 seen-at) opts)}
                           (step-name steps seen-at)]
                          ".")
           :violation (list "Reported by the safety check "
                            (requesters program reported-by) ".")
           :unfulfilled (case reason
                          :finished (list (pr-str (:type last-edge))
                                          " ended the program while "
                                          (requesters program bthreads)
                                          " still had an open promise.")
                          :stopped (list "Nothing can happen next, while "
                                         (requesters program bthreads)
                                         " still had an open promise.")
                          :cycle (list "The program returned to "
                                       [:a {:href (href (:id program) (subvec trace 0 seen-at) opts)}
                                        (step-name steps seen-at)]
                                       " without clearing open promises from "
                                       (requesters program bthreads) "."))
           text)]]))

(defn- radar-row
  [program edge]
  (when-let [badges (seq (wayfinding/radar-badges program edge))]
    [:div.radar-row
     (for [{:keys [kind label]} badges]
       [:span {:class (str "pill radar-" (name kind))} label])]))

(defn- choices
  [program-id program {:keys [choices trace]} opts]
  [:section.panel
   [:h2 "What can happen next"
    (when (seq choices) (str " · " (count choices)))
    (when (:radar? opts) [:span.pill.radar-on "radar on"])]
   (if (seq choices)
     (for [{:keys [event type fingerprint requested-by] :as edge} choices]
       [:div.choice-wrap
        [:a.choice {:href (href program-id (conj trace fingerprint) opts)}
         [:span.ev-type (pr-str type)]
         (fields-html edge false)
         [:div.by "requested by " (requesters program requested-by)]
         (when (:radar? opts) (radar-row program edge))]
        [:details.more
         [:summary "details"]
         [:div.edn (pretty event 56)]]])
     [:p.dim "No choices."])])

(defn- chips
  [xs kind]
  (if (seq xs)
    (for [x (sort (map pr-str xs))]
      [:span {:class (str "chip " kind)} x])
    [:span.dim "nothing"]))

(defn- show-priority?
  [role priority]
  (and (some? priority)
       (if (= :safety role)
         (not= ##Inf priority)
         (not (zero? priority)))))

(defn- where-chips
  [where-map kind]
  (for [[event-type matcher] (sort-by (comp pr-str key) where-map)]
    [:span {:class (str "chip " kind)}
     (str (pr-str event-type) " " (pr-str matcher))]))

(defn- blocker-release
  [wait-on wait-where request]
  (if (and (empty? wait-on) (empty? wait-where) (empty? request))
    [:span.dim "waiting for nothing"]
    (interpose
     [:span.dim " · "]
     (remove nil?
             [(when (seq wait-on)
                (list [:span.muted "waiting for "] (chips wait-on "wait")))
              (when (seq wait-where)
                (list [:span.muted "waiting where "] (where-chips wait-where "wait")))
              (when (seq request)
                (list [:span.muted "requesting "] (chips request "req")))]))))

(defn- blocked-card
  [program {:keys [event type requested-by blocked-by] :as item}]
  [:div.choice-wrap
   [:div.held-item
    [:div.held-head
     [:span.ev-type (pr-str type)]
     [:span.pill.blocked (str "blocked by " (count blocked-by))]]
    (fields-html item false)
    [:div.by "requested by " (requesters program requested-by)]
    [:ul.blockers
     (for [{:keys [bthread wait-on wait-where request]} blocked-by]
       [:li.blocker
        [:div.blocker-by (pill (role-of program bthread)) " " [:span.mono (name-html bthread)]]
        [:div.blocker-wait (blocker-release wait-on wait-where request)]])]]
   [:details.more
    [:summary "details"]
    [:div.edn (pretty event 56)]]])

(defn- deferred-card
  [program {:keys [event type requested-by deferred-by] :as item}]
  (let [{:keys [bthreads same-bthread-events]} deferred-by]
    [:div.choice-wrap
     [:div.held-item.deferred
      [:div.held-head
       [:span.ev-type (pr-str type)]
       [:span.pill.deferred "deferred by priority"]]
      (fields-html item false)
      [:div.by "requested by " (requesters program requested-by)]
      [:ul.blockers
       (when (seq same-bthread-events)
         [:li.blocker
          [:div.blocker-by [:span.muted "waiting behind higher-priority request"]]
          [:div.blocker-wait (chips same-bthread-events "req")]])
       (when (seq bthreads)
         [:li.blocker
          [:div.blocker-by [:span.muted "waiting behind"] (requesters program bthreads)]
          [:div.blocker-wait [:span.dim "unblocked, lower priority"]]])]]
     [:details.more
      [:summary "details"]
      [:div.edn (pretty event 56)]]]))

(defn- held-back
  [program {:keys [blocked deferred]}]
  (let [total (+ (count blocked) (count deferred))
        cls (str "panel held-back"
                 (when (seq blocked) " has-blocked")
                 (when (seq deferred) " has-deferred"))]
    [:section {:class cls}
     [:h2 "What is being held back" (when (pos? total) (str " · " total))]
     (if (pos? total)
       (list (for [item blocked] (blocked-card program item))
             (for [item deferred] (deferred-card program item)))
       [:p.dim "Nothing is being held back."])]))

(defn- open-promises
  [program {:keys [promises banners]}]
  (let [broken? (boolean (some #(= :unfulfilled (:kind %)) banners))
        cls (str "panel promises"
                 (when (seq promises) " has-promises")
                 (when broken? " broken"))]
    [:section {:class cls}
     [:h2 "Open promises" (when (seq promises) (str " · " (count promises)))]
     (if (seq promises)
       (for [{:keys [bthread wait-on wait-where request]} promises]
         [:div {:class (str "promise-item" (when broken? " broken"))}
          [:div.promise-head
           (pill (role-of program bthread))
           [:span.mono (name-html bthread)]
           [:span {:class (str "pill " (if broken? "blocked" "hot"))}
            (if broken? "unfulfilled" "hot")]]
          [:div.promise-wait (blocker-release wait-on wait-where request)]])
       [:p.dim "No open promises."])]))

(defn- toggle-mute-opts
  [opts bthread-name]
  (let [current (set (:muted opts))
        next-muted (if (contains? current bthread-name)
                     (disj current bthread-name)
                     (conj current bthread-name))]
    (if (seq next-muted)
      (assoc opts :muted next-muted)
      (dissoc opts :muted :baseline))))

(defn- bthread-item
  [program {:keys [changed trace]} opts bthread-name {:keys [state priority request wait-on block wait-where block-where hot?]} index]
  (let [muted? (contains? (:muted program) bthread-name)
        mutable? (contains? (:roles program) bthread-name)
        finished? (and (not muted?)
                       (empty? request)
                       (empty? wait-on)
                       (empty? block)
                       (empty? wait-where)
                       (empty? block-where)
                       (not hot?))
        changed? (and (not muted?) (contains? changed bthread-name))
        role (role-of program bthread-name)
        show-prio? (and (not muted?) (not finished?) (show-priority? role priority))
        source (get-in program [:sources bthread-name])
        dialog-id (str "code-" index)]
    [:div {:class (str "bt-row" (when muted? " is-muted"))}
     [:details {:class (str "bt" (when changed? " changed") (when muted? " muted"))
                :data-keep (str (:id program) "/" (pr-str bthread-name))}
      [:summary
       [:div.bt-name (name-html bthread-name)]
       [:div.bt-sum
        (when changed? [:span.pill.changed "changed by last event"])
        (when show-prio? [:span.pill.priority (str "priority " (pr-str priority))])
        (when hot? [:span.pill.hot "hot"])
        (cond
          muted? [:span.pill.muted-bt "muted"]
          finished? [:span.pill.done "finished"]
          :else
          (str/join " · "
                    (remove nil?
                            [(when (seq request) (str "requesting " (count request)))
                             (when (seq wait-on) (str "waiting for " (count wait-on)))
                             (when (seq wait-where) (str "waiting where " (count wait-where)))
                             (when (seq block) (str "blocking " (count block)))
                             (when (seq block-where) (str "blocking where " (count block-where)))])))]]
      [:dl.bt-body
       (if muted?
         [:dd.muted "Omitted in this What-If run. Unmute to restore it."]
         (list
          (when show-prio?
            (list [:dt.label "Priority"] [:dd [:span.chip.priority (pr-str priority)]]))
          [:dt.label "Requesting"] [:dd (chips request "req")]
          [:dt.label "Waiting for"] [:dd (chips wait-on "wait")]
          (when (seq wait-where)
            (list [:dt.label "Waiting where"] [:dd (where-chips wait-where "wait")]))
          [:dt.label "Blocking"] [:dd (chips block "block")]
          (when (seq block-where)
            (list [:dt.label "Blocking where"] [:dd (where-chips block-where "block")]))
          (when-not finished?
            (list [:dt.label "Internal state"] [:dd [:span.chip.state (pr-str state)]]))))
       (when source
         (list
          [:dd.code-link [:button.btn {:type "button" :data-dialog dialog-id} "View code"]]
          [:dialog.code {:id dialog-id}
           [:h2 [:span.mono (name-html bthread-name)] " " (pill (role-of program bthread-name))
            [:button.btn {:type "button" :data-close true} "Close"]]
           [:pre source]]))]]
     (when mutable?
       [:a {:class (str "btn bt-mute" (when muted? " on"))
            :href (href (:id program) trace (toggle-mute-opts opts bthread-name))
            :title (if muted? "Restore this bthread" "Omit this bthread to test What-If")}
        (if muted? "Unmute" "Mute")])]))

(defn- step-distance
  [{:keys [steps scope here?]}]
  (cond
    here? "you are here"
    (= :here scope) (str "+" steps (if (= 1 steps) " step" " steps") " from here")
    :else (str steps (if (= 1 steps) " step" " steps") " from start")))

(defn- jump-item
  [program opts {:keys [kind label detail bthreads trace scope here?] :as dest}]
  (let [search-text (str/lower-case
                     (str label " " detail " " (str/join " " (map pr-str bthreads))))
        inner (list
               [:div.jump-main
                [:div.jump-title
                 [:span {:class (str "pill jump-" (name kind))}
                  (case kind
                    :violation "violation"
                    :unfulfilled "promise"
                    :stuck "stuck"
                    :finish "ending"
                    :event "event")]
                 [:span {:class (when (#{:event :finish :violation} kind) "mono")} label]]
                (when (or detail (seq bthreads))
                  [:div.jump-meta
                   (when detail [:span.muted detail])
                   (when (seq bthreads) (list " · " (requesters program bthreads)))])]
               [:span {:class (str "jump-steps " (if here? "here" (name scope)))}
                (step-distance dest)])]
    (if here?
      [:div.jump-item.is-here {:data-jump-item search-text} inner]
      [:a.jump-item {:href (href (:id program) trace opts)
                     :data-jump-item search-text}
       inner])))

(defn- jump-dialog
  [program opts {:keys [findings endings events]}]
  [:dialog.jump {:id "jump-dialog"}
   [:div.jump-header
    [:div
     [:h2 "Jump to"]
     [:p.muted "Jump straight to the shortest trace for a finding, ending, or event."]]
    [:button.btn {:type "button" :data-close true} "Close"]]
   [:input.jump-filter {:type "search"
                        :data-filter "jump-dialog"
                        :placeholder "Filter findings, endings, or events..."
                        :autocomplete "off"}]
   [:div.jump-sections
    [:section.jump-group {:data-jump-group true}
     [:h3 "Findings" (when (seq findings) (str " · " (count findings)))]
     (if (seq findings)
       (for [dest findings] (jump-item program opts dest))
       [:p.dim (if (:truncated? program)
                 "No rule violations found within the explored limit."
                 "No problems found in explored states.")])]
    (when (seq endings)
      [:section.jump-group {:data-jump-group true}
       [:h3 "Clean endings" (str " · " (count endings))]
       (for [dest endings] (jump-item program opts dest))])
    [:section.jump-group {:data-jump-group true}
     [:h3 "Events" (when (seq events) (str " · " (count events)))]
     (if (seq events)
       (for [dest events] (jump-item program opts dest))
       [:p.dim "No events were explored."])]]])

(defn- whatif-jump-link
  [program opts {:keys [label trace here?] :as dest}]
  (if here?
    [:span.mono label " (you are here)"]
    [:a {:href (href (:id program) trace opts)}
     [:span.mono label] " (" (step-distance dest) ")"]))

(defn- whatif-banner
  [program {:keys [trace]} opts delta]
  (when delta
    (let [{:keys [muted new-findings resolved-findings unchecked-findings
                  gained-endings lost-endings gained-events lost-events]} delta
          has-diff? (some seq [new-findings resolved-findings unchecked-findings
                               gained-endings lost-endings gained-events lost-events])
          id (:id program)]
      [:div.banner.whatif
       [:div.whatif-head
        [:h3 "What-If mode · " (count muted) " muted"]
        [:a.btn {:href (href id trace (dissoc opts :muted :baseline))} "Restore all"]]
       [:div.whatif-chips
        (for [bt muted]
          [:span.whatif-chip
           (pill (role-of program bt)) " "
           [:span.mono (name-html bt)]
           [:a.unmute-x {:href (href id trace (toggle-mute-opts opts bt))
                         :title (str "Unmute " (pr-str bt))} "×"]])]
       (if has-diff?
         [:ul.whatif-deltas
          (for [f new-findings]
            [:li.delta-new
             [:span.pill.blocked "new finding"] " "
             (whatif-jump-link program opts f)
             (when (seq (:bthreads f))
               (list " · " (requesters program (:bthreads f))))])
          (for [f resolved-findings]
            [:li.delta-resolved
             [:span.pill.radar-finish "no longer occurs"] " "
             [:span.mono (:label f)]
             (when (seq (:bthreads f))
               (list " · " (requesters program (:bthreads f))))])
          (for [f unchecked-findings]
            [:li.delta-unchecked
             [:span.pill.deferred "not checked"]
             [:span.mono (:label f)]
             [:span "(reporter muted: "
              (requesters program (filter (set muted) (:bthreads f)))
              ")"]])
          (for [e gained-endings]
            [:li.delta-gained
             [:span.pill.radar-finish "new ending"]
             (whatif-jump-link program opts e)])
          (when (seq lost-endings)
            [:li.delta-lost
             [:span.pill.deferred "ending unreachable"]
             [:span (interpose ", " (map (fn [l] [:span.mono l]) lost-endings))]])
          (for [ev gained-events]
            [:li.delta-gained
             [:span.pill.jump-event "newly reachable"]
             (whatif-jump-link program opts ev)])
          (when (seq lost-events)
            [:li.delta-lost
             [:span.pill.done "no longer reachable"]
             [:span (interpose ", " (map (fn [l] [:span.mono l]) lost-events))]])]
         [:p.dim "No change to findings, endings, or reachable events compared to baseline."])])))

(defn- drawer
  [program {:keys [bthreads trace] :as position} opts]
  (let [;; bthreads that have finished or been muted are no longer at the node;
        ;; they are still listed under their role
        bthreads (merge (zipmap (keys (:roles program)) (repeat {})) bthreads)
        by-role (group-by #(role-of program (key %)) bthreads)
        index (zipmap (keys bthreads) (range))]
    [:aside.drawer
     [:h2 "Bthreads" [:a.btn {:href (href (:id program) trace (dissoc opts :bthreads?))} "Close"]]
     [:p.muted "What each part of the program is asking for, waiting for and preventing. Mute any bthread to test What-If."]
     (for [role program/role-order
           :let [items (sort-by (comp pr-str key) (get by-role role))]
           :when (seq items)]
       (list [:div.group (pill role)]
             (for [[bthread-name doing] items]
               (bthread-item program position opts bthread-name doing (index bthread-name)))))]))

(defn program
  "The page for one position in a program. `opts` may set `:bthreads?`,
  `:radar?`, `:muted`, and `:baseline`."
  [program {:keys [steps trace] :as position} opts]
  (let [id (:id program)
        back? (seq steps)
        dests (wayfinding/destinations program position)
        finding-count (count (:findings dests))
        muted-count (count (:muted program))
        delta (when-let [baseline (:baseline opts)]
                (whatif/compare-to-baseline baseline program dests))]
    (shell
     (str (:name program) " · Pavlov Explorer")
     (topbar
      (:name program)
      (if back?
        (list [:a.btn {:href (href id (pop trace) opts)} "◀ Step back"]
              [:a.btn {:href (href id [] opts)} "Start over"])
        (list [:span.btn.disabled "◀ Step back"]
              [:span.btn.disabled "Start over"]))
      [:button {:type "button"
                :class (str "btn" (when (pos? finding-count) " has-findings"))
                :data-dialog "jump-dialog"}
       "Jump to"
       (when (pos? finding-count)
         [:span.jump-badge finding-count])]
      [:a {:class (str "btn" (when (:radar? opts) " on"))
           :href (href id trace (update opts :radar? not))}
       "Radar"]
      [:button.btn {:type "button" :data-copy true} "Copy link"]
      (reload-form id trace opts)
      [:a {:class (str "btn" (when (:bthreads? opts) " on"))
           :href (href id trace (update opts :bthreads? not))}
       "Bthreads"
       (when (pos? muted-count)
         [:span.mute-badge muted-count])])
     [:div.frame
      [:main.stage
       [:div.a-grid
        (trail id position opts)
        [:div
         (whatif-banner program position opts delta)
         (here-card program position)
         (for [b (:banners position)]
           (banner program position opts b))
         (choices id program position opts)
         (held-back program position)
         (open-promises program position)]]]
      (when (:bthreads? opts) (drawer program position opts))]
     (jump-dialog program opts dests))))

(defn failed
  "Shown when a program could not be built from its current code."
  [entry message]
  (let [id (program/program-id entry)]
    (shell
     (str (:name entry) " · Pavlov Explorer")
     (topbar (:name entry) (reload-form id [] nil))
     [:div.catalogue
      [:div.banner.stuck
       [:h3 "This program could not be loaded"]
       [:p "Building it from its current code failed. Fix the code, then reload the program."]]
      [:div.edn message]])))
