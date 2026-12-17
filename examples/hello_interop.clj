(ns hello-interop
  "examples/hello.clj with plain java-gi interop: no generated namespaces,
  no qetra.* at all. Same behaviour, same HELLO_SELF_TEST.

      clojure -M:run -m hello-interop"
  (:import [java.util EnumSet]
           [org.gnome.gtk Application Align Box Button Orientation Window]
           [org.gnome.gio ApplicationFlags]
           [org.gnome.gobject BindingFlags]))

(set! *warn-on-reflection* true)

(defn- make-button ^Button []
  (let [clicks (atom 0)
        b      (Button/withLabel "Click me")]
    (doto b
      (.addCssClass "suggested-action")
      (.addCssClass "flat")
      (.setHalign Align/CENTER)
      (.setValign Align/CENTER)
      (.setTooltipText "Counts your clicks")
      ;; Clojure 1.12 turns the fn into Button$ClickedCallback. The C
      ;; signal hands the button over, java-gi's callback does not: close
      ;; over it instead.
      (.onClicked (fn []
                    (let [n (swap! clicks inc)]
                      (.setLabel b (str "Clicked " n (if (= 1 n) " time" " times")))))))))

(defn- activate [^Application app]
  (let [b         (make-button)
        rss       (Button/fromIconName "application-rss+xml-symbolic")
        _         (doto rss
                    (.addCssClass "destructive-action")
                    (.onClicked (fn [] (println "I am destructive:" (.getIconName rss)))))
        container (doto (Box. Orientation/HORIZONTAL 6)
                    (.append b)
                    (.append rss)
                    (.setValign Align/CENTER)
                    (.setHalign Align/CENTER))
        w         (doto (Window.)
                    (.setApplication app)
                    (.setDefaultSize 360 200)
                    (.setChild container))]
    ;; Flags are a java.util.Set. A literal #{...} is one at run time, but
    ;; the compiler types it IPersistentSet and reflects: use EnumSet.
    (.bindProperty b "label" w "title" (EnumSet/of BindingFlags/SYNC_CREATE))
    ;; NotifyCallback's one argument is the ParamSpec.
    (.onNotify w "title" (fn [_pspec] (println "title:" (.getTitle w))))
    (.present w)
    (when (System/getenv "HELLO_SELF_TEST")
      (.emitClicked b)
      (.emitClicked b)
      (.emitClicked rss)
      (println "halign" (str (.getHalign b)) "label" (.getLabel b)
               "visible?" (.getVisible b) "css" (vec (.getCssClasses b)))
      (.close w))))

(defn -main [& args]
  (let [app (Application. "org.cljgi.JvmHello" (EnumSet/noneOf ApplicationFlags))]
    (.onActivate app (fn [] (activate app)))
    (System/exit (.run app ^String/1 (into-array String (cons "hello" args))))))
