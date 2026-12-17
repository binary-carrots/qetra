(ns counters-check
  "Drives examples/counters.clj by its actions and prints what changed.
  clojure -M:dev -m counters-check"
  (:require [counters]
            [qetra.class :as class]
            [qetra.variant :as variant]
            [adw.application :as adw-app]
            [gio.application :as gio-app]
            [gio.action-group :as action-group]
            [gtk.widget :as widget])
  (:import [org.gnome.gtk Widget Application Box]))

(defn- children [^Widget w]
  (take-while some? (iterate #(.getNextSibling ^Widget %) (.getFirstChild w))))

(defn- all-widgets [^Widget w] (tree-seq some? children w))

(defn- check [^Application app]
  (#'counters/activate app)
  (let [win      (.getActiveWindow app)
        cs       (filter #(class/instance? counters/Counter %) (all-widgets win))
        [coffee pushups pages] cs
        act      (fn [w n & [p]] (.activateActionVariant ^Widget w ^String n ^org.gnome.glib.Variant p))
        st       #(select-keys @(class/state %) [:title :count :starred :goal])]
    (println "counters:" (map st cs))
    (act coffee "counter.increment")
    (act coffee "counter.add" (variant/new :int 5))
    (act coffee "counter.star")
    (println "coffee after +1, +5, star:" (st coffee))
    (act coffee "counter.reset")
    (println "coffee after reset:" (st coffee)
             "decrement enabled?" (act coffee "counter.decrement")
             "count still" (:count (st coffee)))
    (act pages "counter.increment") (act pages "counter.increment")
    (println "pages at goal:" (st pages) "increment works?" (do (act pages "counter.increment") (:count (st pages))))
    (act pages "goal.raise")
    (println "pages after goal.raise:" (st pages)
             "goal.raise on a plain counter?" (act coffee "goal.raise"))
    (action-group/activate-action! app "new-goal" nil)
    (println "after app.new-goal:" (count (filter #(class/instance? counters/Counter %) (all-widgets win))) "counters")
    (act pushups "counter.remove")
    (println "after remove:" (map st (filter #(class/instance? counters/Counter %) (all-widgets win))))
    (.close ^org.gnome.gtk.Window win)))

(defn -main [& _]
  (let [app (doto (adw-app/new "org.cljgi.CountersCheck" #{})
              (gio-app/connect-activate! #(try (check %) (catch Throwable e (.printStackTrace e) (System/exit 1)))))]
    (System/exit (gio-app/run app ["counters-check"]))))
