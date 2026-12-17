(ns counters
  "Example: tally counters, widgets subclassed in Clojure with class actions.

      clojure -M:run -m counters

  Counter is a GtkBox subclass (qetra.class/defclass with :parent). Its
  state, :title, :count and :starred, is an atom GTK sees as properties.
  Its actions are class actions (gtk_widget_class_install_action): every
  counter has them as counter.<name>, and nothing is made per counter. The
  buttons inside a counter name them, and activate them on that counter:

    counter.increment  counter.decrement  counter.reset  counter.remove
    counter.add        with an :int parameter: the +5 button passes 5
    counter.star       a property action: it toggles :starred, and the star
                       toggle button shows the property as its state

  GoalCounter derives from Counter: it inherits the properties and the
  actions, and adds a :goal property and goal.raise, installed by calling
  install-class! from :class-init (Counter uses the :actions shortcut).

  Enabling is per widget: a counter at 0 disables its own counter.decrement,
  and a goal counter that has reached its goal disables its own
  counter.increment and counter.add. Other counters keep theirs.

  Ctrl+N adds a counter, Ctrl+G a goal counter (application actions)."
  (:require [clojure.string :as str]
            [qetra.action :as action]
            [qetra.class :as class]
            [adw.application :as adw-app]
            [adw.application-window :as adw-app-window]
            [adw.header-bar :as header-bar]
            [adw.toolbar-view :as toolbar-view]
            [gio.application :as gio-app]
            [gtk.box :as box]
            [gtk.button :as button]
            [gtk.label :as label]
            [gtk.scrolled-window :as scrolled-window]
            [gtk.toggle-button :as toggle-button]
            [gtk.widget :as widget]
            [gtk.window :as window]))

;; ---------------------------------------------------------------------------
;; Classes

(defn- bump! [c n] (swap! (class/state c) update :count + n))

(class/defclass Counter
  "A tally counter: a GtkBox whose actions every instance has."
  {:parent     (box/gtype)
   :properties {:title   :string
                :count   {:type :int :min 0}
                :starred :boolean}
   ;; each handler gets the counter whose button was clicked
   :actions    {:counter {:increment #(bump! % 1)
                          :decrement #(bump! % -1)
                          :add       {:parameter   :int
                                      :on-activate (fn [c n] (bump! c n))}
                          :reset     #(swap! (class/state %) assoc :count 0)
                          :star      {:property :starred}
                          :remove    #(box/remove! (widget/parent %) %)}}})

(class/defclass GoalCounter
  "A counter with a goal: Counter's actions, and goal.raise of its own."
  {:parent     Counter
   :properties {:goal {:type :int :min 1 :default 10}}
   :class-init (fn [klass]
                 (action/install-class! klass :goal
                   {:raise #(swap! (class/state %) update :goal + 5)}))})

;; ---------------------------------------------------------------------------
;; Building a counter. The class has no instance_init of its own: a counter
;; is made, then filled in, as any GtkBox would be.

(defn- action-button
  "A button showing `icon` (a -symbolic name, else a label), tied to an
  action of counter `c`."
  [c icon tooltip & action-args]
  (doto (if (str/ends-with? icon "-symbolic")
          (button/new-from-icon-name icon)
          (button/new-with-label icon))
    (widget/add-css-class! "flat")
    (widget/set-tooltip-text! tooltip)
    (as-> b (apply action/set-action! b c action-args))))

(defn- show!
  "Brings the counter's labels and actions in line with its state `s`."
  [c title-label count-label {:keys [title count starred goal]}]
  (label/set-label! title-label title)
  (if starred
    (widget/add-css-class! title-label "accent")
    (widget/remove-css-class! title-label "accent"))
  (label/set-label! count-label (if goal (str count " / " goal) (str count)))
  ;; this counter's actions only; the others keep theirs
  (action/set-enabled! c :counter :decrement (pos? count))
  (when goal
    (let [reached? (>= count goal)]
      (action/set-enabled! c :counter :increment (not reached?))
      (action/set-enabled! c :counter :add (not reached?))
      (if reached?
        (widget/add-css-class! count-label "success")
        (widget/remove-css-class! count-label "success")))))

(defn- counter
  "A new counter of class `cls` (Counter or GoalCounter), its state `init`."
  [cls init]
  (let [c     (class/new cls (assoc init :spacing 6))
        goal? (class/instance? GoalCounter c)
        star  (doto (toggle-button/new)
                (button/set-icon-name! "starred-symbolic")
                (widget/add-css-class! "flat")
                (widget/set-tooltip-text! "Star")
                ;; a boolean property action has a state: the toggle shows it
                (action/set-action! c :counter :star))
        title (doto (label/new "") (label/set-xalign! 0) (widget/set-hexpand! true))
        count (doto (label/new "") (widget/add-css-class! "title-3"))]
    (doto c
      (widget/add-css-class! "card")
      (widget/add-css-class! "toolbar")
      (box/append! star)
      (box/append! title)
      (box/append! count)
      (box/append! (action-button c "list-remove-symbolic" "Decrement" :counter :decrement))
      (box/append! (action-button c "list-add-symbolic" "Increment" :counter :increment))
      (box/append! (action-button c "+5" "Add 5" :counter :add 5)))
    (when goal?
      (box/append! c (action-button c "go-up-symbolic" "Raise the goal by 5" :goal :raise)))
    (doto c
      (box/append! (action-button c "edit-undo-symbolic" "Reset" :counter :reset))
      (box/append! (action-button c "user-trash-symbolic" "Remove" :counter :remove)))
    ;; every change to the state, from a button or GTK (the star), redraws
    (add-watch (class/state c) ::show (fn [_ _ _ s] (show! c title count s)))
    (show! c title count @(class/state c))
    c))

;; ---------------------------------------------------------------------------
;; Window

(defn- activate [app]
  (let [list   (doto (box/new :vertical 6)
                 (widget/set-margin-start! 12)
                 (widget/set-margin-end! 12)
                 (widget/set-margin-top! 6)
                 (widget/set-margin-bottom! 12))
        n      (atom 0)
        add!   (fn [cls init] (box/append! list (counter cls init)))
        new!   (fn [cls init] (add! cls (update init :title str " " (swap! n inc))))
        header (header-bar/new)]
    (action/install! app
      {:new-counter {:accels ["<Control>n"] :on-activate #(new! Counter {:title "Counter"})}
       :new-goal    {:accels ["<Control>g"] :on-activate #(new! GoalCounter {:title "Goal"})}})
    (header-bar/pack-start! header (doto (button/new-from-icon-name "list-add-symbolic")
                                     (widget/set-tooltip-text! "New counter (Ctrl+N)")
                                     (action/set-action! app :new-counter)))
    (header-bar/pack-start! header (doto (button/new-with-label "New goal")
                                     (widget/set-tooltip-text! "New goal counter (Ctrl+G)")
                                     (action/set-action! app :new-goal)))
    (add! Counter {:title "Coffees" :count 2})
    (add! Counter {:title "Push-ups" :starred true})
    (add! GoalCounter {:title "Pages" :count 8 :goal 10})
    (doto (adw-app-window/new app)
      (adw-app-window/set-content!
       (doto (toolbar-view/new)
         (toolbar-view/add-top-bar! header)
         (toolbar-view/set-content!
          (doto (scrolled-window/new)
            (widget/set-vexpand! true)
            (scrolled-window/set-child! list)))))
      (window/set-title! "Counters")
      (window/set-default-size! 560 420)
      (window/present!))))

(defn -main [& args]
  (let [app    (doto (adw-app/new "org.cljgi.Counters" #{})
                 (gio-app/connect-activate! activate))
        status (gio-app/run app (cons "counters" args))]
    (System/exit status)))
