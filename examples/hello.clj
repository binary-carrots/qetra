(ns hello
  "Tapi's examples/hello.clj, on the JVM through Qetra. The calls are
  the same; only the requires changed.

      clojure -M:run -m hello"
  (:require [gio.application :as gio-app]
            [gobject.object :as gobject]
            [qetra.property :as prop]
            [gtk.application :as gtk-app]
            [gtk.box :as box]
            [gtk.button :as button]
            [gtk.widget :as widget]
            [gtk.window :as window]))

(defn- make-button []
  (let [clicks (atom 0)]
    (doto (button/new-with-label "Click me")
      (widget/add-css-class! "suggested-action")
      (widget/add-css-class! "flat")
      ;; enums are keywords: GTK_ALIGN_CENTER
      (prop/set! :halign :center :valign :center :tooltip-text "Counts your clicks")
      ;; `self` is this button's own handle
      (button/connect-clicked!
       (fn [self]
         (let [n (swap! clicks inc)]
           (prop/set! self :label (str "Clicked " n (if (= 1 n) " time" " times")))))))))

(defn- activate [app]
  (let [b         (make-button)
        rss       (doto (button/new-from-icon-name "application-rss+xml-symbolic")
                    (widget/add-css-class! "destructive-action")
                    (button/connect-clicked!
                     (fn [self] (println "I am destructive:" (prop/get self :icon-name)))))
        container (doto (box/new :horizontal 6)
                    (box/append! b)
                    (box/append! rss)
                    (prop/set! :valign :center :halign :center))
        w         (doto (window/new)
                    (window/set-application! app)
                    (window/set-default-size! 360 200)
                    (window/set-child! container))]
    (gobject/bind-property b :label w :title #{:sync-create})
    (gobject/connect-notify! w :title (fn [self _] (println "title:" (prop/get self :title))))
    (window/present! w)
    ;; HELLO_SELF_TEST=1: click both buttons, print what changed, quit.
    (when (System/getenv "HELLO_SELF_TEST")
      (button/emit-clicked! b)
      (button/emit-clicked! b)
      (button/emit-clicked! rss)
      (println "halign" (prop/get b :halign) "label" (button/label b)
               "visible?" (widget/visible? b) "css" (widget/css-classes b))
      (window/close! w))))

(defn -main [& args]
  (let [app    (doto (gtk-app/new "org.cljgi.JvmHello" #{})
                 (gio-app/connect-activate! activate))
        status (gio-app/run app (cons "hello" args))]
    (System/exit status)))
