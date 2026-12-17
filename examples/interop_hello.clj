(ns interop-hello
  "Plain java-gi through Clojure interop, no Tapi layer: the baseline."
  (:import [org.gnome.gtk Application Button Box Orientation ApplicationWindow Align]
           [org.gnome.gio ApplicationFlags]))

(defn -main [& _]
  (let [app (Application. "org.cljgi.JvmHello" (into-array ApplicationFlags []))]
    (.onActivate app
      (fn []
        (let [clicks (atom 0)
              b (Button/withLabel "Click me")
              box (doto (Box. Orientation/HORIZONTAL 6)
                    (.setHalign Align/CENTER) (.setValign Align/CENTER)
                    (.append b))
              w (doto (ApplicationWindow. app)
                  (.setDefaultSize 360 200)
                  (.setChild box))]
          (.addCssClass b "suggested-action")
          (.onClicked b (fn [] (.setLabel b (str "Clicked " (swap! clicks inc)))))
          (.present w))))
    (System/exit (.run app (into-array String [])))))
