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
            [qetra.class :as class])
  (:import [java.util EnumSet]
           [org.gnome.adw Application ApplicationWindow HeaderBar ToolbarView]
           [org.gnome.gio ApplicationFlags]
           [org.gnome.gtk Box Button Label Orientation ScrolledWindow ToggleButton Widget]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Classes

(defn- bump! [c n] (swap! (class/state c) update :count + n))

(defn- remove-self! [^Widget c] (.remove ^Box (.getParent c) c))

(class/defclass Counter
  "A tally counter: a GtkBox whose actions every instance has."
  {:parent     (Box/getType)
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
                          :remove    remove-self!}}})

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
  ^Button [c ^String icon ^String tooltip & action-args]
  (let [b (if (str/ends-with? icon "-symbolic")
            (Button/fromIconName icon)
            (Button/withLabel icon))]
    (.addCssClass b "flat")
    (.setTooltipText b tooltip)
    (apply action/set-action! b c action-args)
    b))

(defn- css! [^Widget w ^String cls on?]
  (if on? (.addCssClass w cls) (.removeCssClass w cls)))

(defn- show!
  "Brings the counter's labels and actions in line with its state `s`."
  [c ^Label title-label ^Label count-label {:keys [title count starred goal]}]
  (.setLabel title-label ^String title)
  (css! title-label "accent" starred)
  (.setLabel count-label (if goal (str count " / " goal) (str count)))
  ;; this counter's actions only; the others keep theirs
  (action/set-enabled! c :counter :decrement (pos? count))
  (when goal
    (let [reached? (>= count goal)]
      (action/set-enabled! c :counter :increment (not reached?))
      (action/set-enabled! c :counter :add (not reached?))
      (css! count-label "success" reached?))))

(defn- counter
  "A new counter of class `cls` (Counter or GoalCounter), its state `init`."
  ^Box [cls init]
  (let [;; class/new answers java-gi's wrapper of the parent: a Box
        c     ^Box (class/new cls (assoc init :spacing 6))
        goal? (class/instance? GoalCounter c)
        star  (doto (ToggleButton.)
                (.setIconName "starred-symbolic")
                (.addCssClass "flat")
                (.setTooltipText "Star"))
        title (doto (Label. "") (.setXalign 0) (.setHexpand true))
        count (doto (Label. "") (.addCssClass "title-3"))]
    ;; a boolean property action has a state: the toggle shows it
    (action/set-action! star c :counter :star)
    (doto c
      (.addCssClass "card")
      (.addCssClass "toolbar")
      (.append star)
      (.append title)
      (.append count)
      (.append (action-button c "list-remove-symbolic" "Decrement" :counter :decrement))
      (.append (action-button c "list-add-symbolic" "Increment" :counter :increment))
      (.append (action-button c "+5" "Add 5" :counter :add 5)))
    (when goal?
      (.append c (action-button c "go-up-symbolic" "Raise the goal by 5" :goal :raise)))
    (doto c
      (.append (action-button c "edit-undo-symbolic" "Reset" :counter :reset))
      (.append (action-button c "user-trash-symbolic" "Remove" :counter :remove)))
    ;; every change to the state, from a button or GTK (the star), redraws
    (add-watch (class/state c) ::show (fn [_ _ _ s] (show! c title count s)))
    (show! c title count @(class/state c))
    c))

;; ---------------------------------------------------------------------------
;; Window

(defn- activate [^Application app]
  (let [list   (doto (Box. Orientation/VERTICAL 6)
                 (.setMarginStart 12)
                 (.setMarginEnd 12)
                 (.setMarginTop 6)
                 (.setMarginBottom 12))
        n      (atom 0)
        add!   (fn [cls init] (.append list (counter cls init)))
        new!   (fn [cls init] (add! cls (update init :title str " " (swap! n inc))))
        header (HeaderBar.)]
    (action/install! app
      {:new-counter {:accels ["<Control>n"] :on-activate #(new! Counter {:title "Counter"})}
       :new-goal    {:accels ["<Control>g"] :on-activate #(new! GoalCounter {:title "Goal"})}})
    (.packStart header (doto (Button/fromIconName "list-add-symbolic")
                         (.setTooltipText "New counter (Ctrl+N)")
                         (action/set-action! app :new-counter)))
    (.packStart header (doto (Button/withLabel "New goal")
                         (.setTooltipText "New goal counter (Ctrl+G)")
                         (action/set-action! app :new-goal)))
    (add! Counter {:title "Coffees" :count 2})
    (add! Counter {:title "Push-ups" :starred true})
    (add! GoalCounter {:title "Pages" :count 8 :goal 10})
    (doto (ApplicationWindow. app)
      (.setContent (doto (ToolbarView.)
                     (.addTopBar header)
                     (.setContent (doto (ScrolledWindow.)
                                    (.setVexpand true)
                                    (.setChild list)))))
      (.setTitle "Counters")
      (.setDefaultSize 560 420)
      (.present))))

(defn -main [& args]
  (let [app (Application. "org.cljgi.Counters" (EnumSet/noneOf ApplicationFlags))]
    (.onActivate app (fn [] (activate app)))
    (System/exit (.run app ^String/1 (into-array String (cons "counters" args))))))
