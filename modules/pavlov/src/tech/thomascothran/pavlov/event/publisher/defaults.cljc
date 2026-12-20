(ns tech.thomascothran.pavlov.event.publisher.defaults
  (:require [tech.thomascothran.pavlov.event.publisher.proto :as publisher]))

(defn- default-on-error
  [error {:keys [subscriber]}]
  #?(:clj (binding [*out* *err*]
            (println "Pavlov subscriber error:" subscriber (ex-message error)))
     :cljs (js/console.error "Pavlov subscriber error:" subscriber error)))

(defn- -notify!
  [!subscribers on-error event bprogram]
  (let [subscribers @!subscribers]
    (if (seq subscribers)
      (mapv (fn [args]
              (let [k (first args)
                    subscriber (second args)]
                (try (subscriber event bprogram)
                     (catch #?(:clj Throwable :cljs :default) e
                       (try (on-error e {:subscriber k
                                         :event event
                                         :bprogram bprogram})
                            (catch #?(:clj Throwable :cljs :default) _
                              nil))
                       {:error e
                        :subscriber k}))))
            subscribers)
      [])))

(defn- -subscribe!
  [!subscribers k f]
  (swap! !subscribers assoc k f))

(defn- -unsubscribe!
  [!subscribers k]
  (swap! !subscribers dissoc k))

(defn make-publisher!
  "Create an in-memory event publisher for a bprogram.

  Options:
  - `:subscribers` - map of subscriber key to `(fn [event bprogram] ...)`
  - `:on-error` - optional `(fn [error {:keys [subscriber event bprogram]}])`
    invoked when a subscriber throws. Throwing subscribers stay registered so
    a transient failure does not silently detach them."
  [opts]
  (let [!subscribers (-> (get opts :subscribers {}) atom)
        on-error (or (get opts :on-error) default-on-error)]
    (reify publisher/Publisher
      (start! [_])
      (stop! [_])
      (notify! [_ event bprogram]
        (-notify! !subscribers on-error event bprogram))
      (subscribe! [_ k f]
        (-subscribe! !subscribers k f))
      (unsubscribe! [_ k]
        (-unsubscribe! !subscribers k))
      (listeners [_]
        @!subscribers))))
