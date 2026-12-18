(ns counters-check
  "Drives examples/counters.clj by its actions and prints what changed.
  clojure -M:dev -m counters-check"
  (:require [counters]
            [qetra.class :as class]
            [qetra.variant :as variant])
  (:import [java.util EnumSet]
           [org.gnome.gio ApplicationFlags]
           [org.gnome.gtk Widget Application]))

(set! *warn-on-reflection* true)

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
    (.activateAction app "new-goal" nil)
    (println "after app.new-goal:" (count (filter #(class/instance? counters/Counter %) (all-widgets win))) "counters")
    (act pushups "counter.remove")
    (println "after remove:" (map st (filter #(class/instance? counters/Counter %) (all-widgets win))))
    (.close ^org.gnome.gtk.Window win)))

(defn -main [& _]
  (let [app (org.gnome.adw.Application. "org.cljgi.CountersCheck" (EnumSet/noneOf ApplicationFlags))]
    (.onActivate app (fn [] (try (check app) (catch Throwable e (.printStackTrace e) (System/exit 1)))))
    (System/exit (.run app ^String/1 (into-array String ["counters-check"])))))
