(ns bench
  "Tapi's dev/bench.clj operations in plain java-gi interop. Best of 3.
  clojure -M:dev -m bench"
  (:import [org.gnome.gtk Box Button Gtk Orientation]))

(set! *warn-on-reflection* true)

(defmacro T [label n & body]
  `(do (dotimes [_# 1000] ~@body)
       (let [best# (apply min (for [_# (range 3)]
                                (let [t0# (System/nanoTime)]
                                  (dotimes [_# ~n] ~@body)
                                  (/ (double (- (System/nanoTime) t0#)) ~n))))]
         (println (format "%-28s %10.1f ns" ~label best#)))))

(defn -main [& _]
  (Gtk/init)
  (let [b       (Button/withLabel "x")
        bx      (Box. Orientation/VERTICAL 0)
        counter (atom 0)]
    (T "setter (set_margin_top)" 2000000 (.setMarginTop b 3))
    (T "getter (get_margin_top)" 2000000 (.getMarginTop b))
    (T "new button + free" 200000 (Button/withLabel "y"))
    (.onClicked b (fn [] (swap! counter inc)))
    (T "emit clicked -> handler" 1000000 (.emitClicked b))
    (T "append + remove child" 200000 (do (.append bx b) (.remove bx b)))
    (let [x (Button/withLabel "z")]
      (T "connect clicked" 20000 (.onClicked x (fn [] nil)))))
  (shutdown-agents))
