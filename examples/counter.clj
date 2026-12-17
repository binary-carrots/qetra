(ns counter
  "A GtkBox subclass made in Clojure, on the JVM: its :count property is a
  key of an atom, and a label shows it through a property binding.

      clojure -M:run -m counter"
  (:require [qetra.class :as class]
            [qetra.property :as prop]
            [gio.application :as gio-app]
            [gobject.object :as gobject]
            [gtk.application :as gtk-app]
            [gtk.box :as box]
            [gtk.button :as button]
            [gtk.label :as label]
            [gtk.widget :as widget]
            [gtk.window :as window]))

(class/defclass Counter
  "A box that counts."
  {:parent     (box/gtype)
   :properties {:count {:type :int :min 0}
                :title :string}})

(class/defclass GoalCounter
  "A counter with a goal."
  {:parent     Counter
   :properties {:goal {:type :int :min 1 :default 10}}})

(defn- counter [title]
  (let [c     (class/new GoalCounter {:title title :goal 3})
        count (label/new "")
        plus  (button/new-from-icon-name "list-add-symbolic")]
    (gobject/bind-property c :count count :label #{:sync-create})
    (button/connect-clicked! plus (fn [_] (swap! (class/state c) update :count inc)))
    (gobject/connect-notify! c :count
                             (fn [self _]
                               (let [{:keys [count goal]} @(class/state self)]
                                 (widget/set-sensitive! plus (< count goal)))))
    (doto c
      (prop/set! :orientation :horizontal :spacing 6)
      (box/append! (label/new title))
      (box/append! count)
      (box/append! plus))
    [c plus]))

(defn- activate [app]
  (let [[c plus] (counter "Cups of tea")
        w        (doto (window/new)
                   (window/set-application! app)
                   (window/set-title! "Counter")
                   (window/set-child! (doto c (prop/set! :halign :center :valign :center)))
                   (window/set-default-size! 300 120))]
    (window/present! w)
    (when (System/getenv "COUNTER_SELF_TEST")
      (dotimes [_ 4] (button/emit-clicked! plus))
      (prop/set! c :title "Mugs")
      (println "state" @(class/state c) "count via GObject" (prop/get c :count)
               "goal" (prop/get c :goal) "plus sensitive?" (widget/sensitive? plus)
               "instance?" (class/instance? Counter c) (class/instance? GoalCounter (box/new :vertical 0)))
      (window/close! w))))

(defn -main [& args]
  (let [app (doto (gtk-app/new "org.cljgi.JvmCounter" #{})
              (gio-app/connect-activate! activate))]
    (System/exit (gio-app/run app (cons "counter" args)))))
