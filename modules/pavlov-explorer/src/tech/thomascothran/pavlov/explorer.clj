(ns ^:alpha tech.thomascothran.pavlov.explorer
  "A browser tool for walking a behavioral program one event at a time.

  Run it in the same JVM as the programs it offers:

  ```clojure
  (require '[tech.thomascothran.pavlov.explorer :as explorer])

  (def catalogue
    [{:id :account-opening
      :name \"Account opening\"
      :description \"Identity and sanctions checks, then the first deposit.\"
      :make-config #'make-check-config
      :sources {:open-on-funding #'make-open-on-funding-bthread}}])

  (explorer/start! {:catalogue #'catalogue :port 4990})
  ```

  `:make-config` returns the config map you would give to
  `tech.thomascothran.pavlov.model.check/check`. See
  `tech.thomascothran.pavlov.explorer.program` for the catalogue entry keys.

  A program is explored the first time someone opens it and kept until it is
  reloaded, with the page's Reload button or with `reload!`. The programs must
  not do anything to the outside world, as for model checking."
  (:require [clojure.string :as str]
            [reitit.ring :as ring]
            [ring.adapter.jetty9 :as jetty]
            [ring.middleware.params :as params]
            [tech.thomascothran.pavlov.explorer.page :as page]
            [tech.thomascothran.pavlov.explorer.position :as position]
            [tech.thomascothran.pavlov.explorer.program :as program]))

(defn- entries
  "The catalogue as it is now. It may be a collection of entries, a var
  holding one, or a function returning one."
  [catalogue]
  (cond
    (var? catalogue) (entries @catalogue)
    (fn? catalogue) (catalogue)
    :else catalogue))

(defn- find-entry
  [catalogue id]
  (first (filter #(= id (program/program-id %)) (entries catalogue))))

(def ^:private max-variants-per-program
  "Maximum number of muted What-If variants cached per program."
  32)

(defn- built-baseline
  "The explored baseline program for `entry`, building it if not cached."
  [!programs entry]
  (let [id (program/program-id entry)]
    (or (get-in @!programs [id :baseline])
        (let [built (program/build entry)]
          (swap! !programs assoc id {:baseline built :variants {} :order []})
          built))))

(defn- built-variant
  "The explored muted variant for `entry` and non-empty `muted-set`, cached
  with a bounded FIFO eviction policy."
  [!programs entry muted-set]
  (let [id (program/program-id entry)]
    (or (get-in @!programs [id :variants muted-set])
        (let [built (program/build entry muted-set)]
          (swap! !programs update id
                 (fn [{:keys [variants order] :as slot}]
                   (if (contains? variants muted-set)
                     slot
                     (let [order' (conj (or order []) muted-set)
                           variants' (assoc variants muted-set built)]
                       (if (> (count order') max-variants-per-program)
                         (let [evicted (first order')]
                           (assoc slot
                                  :variants (dissoc variants' evicted)
                                  :order (subvec order' 1)))
                         (assoc slot
                                :variants variants'
                                :order order'))))))
          built))))

(defn- html
  [status body]
  {:status status
   :headers {"content-type" "text/html; charset=utf-8"}
   :body body})

(defn- split-trace
  [s]
  (if (str/blank? s) [] (str/split s #"\.")))

(defn- mute-params
  [params]
  (let [v (get params "mute")]
    (cond
      (string? v) (when-not (str/blank? v) [v])
      (sequential? v) (vec (remove str/blank? v))
      :else nil)))

(defn- opts-of
  [request]
  (let [params (:params request)
        mutes (mute-params params)]
    (not-empty
     (cond-> {}
       (get params "bthreads") (assoc :bthreads? true)
       (get params "radar") (assoc :radar? true)
       (seq mutes) (assoc :muted mutes)))))

(defn- unknown-program
  [catalogue id]
  (html 404 (page/catalogue
             (entries catalogue)
             (str "The program \"" id "\" is not available. Choose one of the programs below."))))

(defn- program-page
  [{:keys [catalogue !programs]} request]
  (let [{:keys [id trace]} (:path-params request)
        opts (opts-of request)]
    (if-let [entry (find-entry catalogue id)]
      (let [result (try
                     (let [baseline (built-baseline !programs entry)
                           muted (program/resolve-muted (:roles baseline) (:muted opts))
                           active (if (seq muted)
                                    (built-variant !programs entry muted)
                                    baseline)]
                       {:baseline baseline :active active :muted muted})
                     (catch Exception e e))]
        (if (instance? Exception result)
          (html 500 (page/failed entry (or (ex-message result) (str (class result)))))
          (let [{:keys [baseline active muted]} result
                page-opts (cond-> (dissoc (or opts {}) :muted)
                            (seq muted) (assoc :muted muted :baseline baseline))]
            (html 200 (page/program active
                                    (position/locate active (split-trace trace))
                                    page-opts)))))
      (unknown-program catalogue id))))

(defn- reload-program
  [{:keys [catalogue !programs]} request]
  (let [id (get-in request [:path-params :id])]
    (if (find-entry catalogue id)
      (do (swap! !programs dissoc id)
          {:status 303
           :headers {"location" (page/href id
                                           (split-trace (get-in request [:params "trace"]))
                                           (opts-of request))}})
      (unknown-program catalogue id))))

(defn make-handler
  "Ring handler for the explorer.

  `catalogue` is a collection of catalogue entries, a var holding one, or a
  function returning one. `!programs` is an atom caching explored programs by
  id."
  [{:keys [catalogue] :as system}]
  (-> (ring/ring-handler
       (ring/router
        [["/" {:get (fn [_] (html 200 (page/catalogue (entries catalogue) nil)))}]
         ["/p/:id" {:get #(program-page system %)}]
         ["/p/:id/reload" {:post #(reload-program system %)}]
         ["/p/:id/:trace" {:get #(program-page system %)}]
         ["/assets/*" (ring/create-resource-handler
                       {:root "tech/thomascothran/pavlov/explorer/public"})]]
        {:conflicts nil})
       (ring/create-default-handler))
      params/wrap-params))

(defonce ^:private !running (atom nil))

(defn stop!
  "Stop the explorer started by `start!`."
  []
  (when-let [{:keys [server]} @!running]
    (.stop server)
    (reset! !running nil))
  :stopped)

(defn start!
  "Start the explorer and return its address.

  Options:
    :catalogue - collection of catalogue entries, a var holding one, or a
                 function returning one. A var or function is read on every
                 request, so entries can be added without restarting.
    :port      - default 4990"
  [{:keys [catalogue port] :or {port 4990}}]
  (stop!)
  (let [!programs (atom {})]
    (reset! !running
            {:!programs !programs
             :server (jetty/run-jetty (make-handler {:catalogue catalogue
                                                     :!programs !programs})
                                      {:port port :join? false})})
    (str "http://localhost:" port "/")))

(defn reload!
  "Forget explored programs so they are rebuilt from their current code the
  next time they are opened. With no id, forgets all of them."
  ([] (some-> @!running :!programs (reset! {})) :reloaded)
  ([id]
   (some-> @!running :!programs (swap! dissoc (program/program-id {:id id})))
   :reloaded))
