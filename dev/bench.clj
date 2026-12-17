(ns bench
  "Tapi's dev/bench.clj operations through the generated Tapi-shaped namespaces
  over java-gi. Best of 3. clojure -M:dev -m bench"
  (:require [gtk.widget :as widget]
            [gtk.button :as button]
            [gtk.box :as box]
            [gobject.functions :as gfn]))

(defmacro T [label n & body]
  `(do (dotimes [_# 1000] ~@body)
       (let [best# (apply min (for [_# (range 3)]
                                (let [t0# (System/nanoTime)]
                                  (dotimes [_# ~n] ~@body)
                                  (/ (double (- (System/nanoTime) t0#)) ~n))))]
         (println (format "%-28s %10.1f ns" ~label best#)))))

(defn -main [& _]
  (org.gnome.gtk.Gtk/init)
  (let [b  (button/new-with-label "x")
        bx (box/new :vertical 0)
        counter (atom 0)]
    (T "setter (set_margin_top)" 2000000 (widget/set-margin-top! b 3))
    (T "getter (get_margin_top)" 2000000 (widget/margin-top b))
    (T "new button + free" 200000 (button/new-with-label "y"))
    (button/connect-clicked! b (fn [_] (swap! counter inc)))
    (T "emit clicked -> handler" 1000000 (button/emit-clicked! b))
    (T "append + remove child" 200000 (do (box/append! bx b) (box/remove! bx b)))
    (let [x (button/new-with-label "z")]
      (T "connect clicked" 20000 (button/connect-clicked! x (fn [_] nil)))))
  (shutdown-agents))
