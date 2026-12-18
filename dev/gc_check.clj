(ns gc-check
  "Instances of classes made by qetra.class, held by GLib only (a
  ListStore, a list model of ours) through garbage collections: none is
  freed early, and each keeps its state. With GC during the appends.
  clojure -M:dev -m gc-check"
  (:require [qetra.class :as class]
            [qetra.template])
  (:import [org.gnome.gio ListModel ListStore]
           [org.gnome.gobject GObject]))

(set! *warn-on-reflection* true)

(class/defclass Item {:type-name "GcCheckItem" :properties {:title :string}})

(class/defclass Items
  {:type-name  "GcCheckItems"
   :implements {ListModel {:get-item-type (fn [_] (class/gtype Item))
                           :get-n-items   (fn [self] (count (:items @(class/state self))))
                           :get-item      (fn [self i] (get (:items @(class/state self)) i))}}})

(def n 2000)

(defn- items []
  (vec (for [i (range n)]
         (do (when (zero? (mod i 100)) (System/gc))
             (class/new Item {:title (str i)})))))

(defn- titles [^ListModel m]
  (dotimes [_ 3] (System/gc) (Thread/sleep 50))
  (mapv #(.getProperty ^GObject (.getItem m (int %)) "title") (range (.getNItems m))))

(defn -main [& _]
  (let [expected (mapv str (range n))
        store    (ListStore. (class/gtype Item))
        _        (run! #(.append store %) (items))
        model    (class/new Items)
        _        (swap! (class/state model) assoc :items (items))
        checks   [["a ListStore keeps them" (= expected (titles store))]
                  ["a model of ours keeps them" (= expected (titles model))]
                  ["each keeps its state" (every? #(:title @(class/state (.getItem store (int %)))) (range n))]]]
    (doseq [[what ok] checks] (println (if ok "ok  " "FAIL") what))
    (System/exit (if (every? second checks) 0 1))))
