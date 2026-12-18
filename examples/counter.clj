(ns counter
  "A counter with a goal: a GtkBox subclass whose properties live in an
  atom. Only the classes come from Qetra (qetra.class): a Clojure fn cannot be a Java method, so
  java-gi's own subclassing does not apply. Everything else is java-gi.
  It runs as an Adw.Application in an Adw.ApplicationWindow, to exercise
  libadwaita's classes too.

      clojure -M:run -m counter"
  (:require [qetra.class :as class])
  (:import [java.util EnumSet]
           [org.gnome.adw Application ApplicationWindow HeaderBar ToolbarView]
           [org.gnome.gio ApplicationFlags]
           [org.gnome.gobject BindingFlags]
           [org.gnome.gtk Align Box Button Label Orientation]))

(set! *warn-on-reflection* true)

(class/defclass Counter
  "A box that counts."
  {:parent     (Box/getType)
   :properties {:count {:type :int :min 0}
                :title :string}})

(class/defclass GoalCounter
  "A counter with a goal."
  {:parent     Counter
   :properties {:goal {:type :int :min 1 :default 10}}})

(defn- counter [title]
  (let [;; class/new hands back java-gi's wrapper of the parent: a Box
        c     ^Box (class/new GoalCounter {:title title :goal 3})
        count (Label. "")
        plus  (Button/fromIconName "list-add-symbolic")]
    (.bindProperty c "count" count "label" (EnumSet/of BindingFlags/SYNC_CREATE))
    (.onClicked plus (fn [] (swap! (class/state c) update :count inc)))
    (.onNotify c "count"
               (fn [_pspec]
                 (let [{:keys [count goal]} @(class/state c)]
                   (.setSensitive plus (< count goal)))))
    (doto c
      (.setOrientation Orientation/HORIZONTAL)
      (.setSpacing 6)
      (.append (Label. ^String title))
      (.append count)
      (.append plus))
    [c plus]))

(defn- activate [^Application app]
  (let [[^Box c ^Button plus] (counter "Cups of tea")
        content (doto (ToolbarView.)
                  (.addTopBar (HeaderBar.))
                  (.setContent (doto c (.setHalign Align/CENTER) (.setValign Align/CENTER))))
        w       (doto (ApplicationWindow. app)
                  (.setTitle "Counter")
                  (.setContent content)
                  (.setDefaultSize 300 120))]
    (.present w)
    (when (System/getenv "COUNTER_SELF_TEST")
      (dotimes [_ 4] (.emitClicked plus))
      ;; GObject.setProperty/getProperty take a property of a Clojure class
      (.setProperty c "title" "Mugs")
      (println "state" @(class/state c) "count via GObject" (.getProperty c "count")
               "goal" (.getProperty c "goal") "plus sensitive?" (.getSensitive plus)
               "instance?" (class/instance? Counter c)
               (class/instance? GoalCounter (Box. Orientation/VERTICAL 0)))
      (.close w))))

(defn -main [& args]
  (let [app (Application. "org.cljgi.JvmCounter" (EnumSet/noneOf ApplicationFlags))]
    (.onActivate app (fn [] (activate app)))
    (System/exit (.run app ^String/1 (into-array String (cons "counter" args))))))
