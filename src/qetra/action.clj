(ns qetra.action
  "Actions declared as data, on an application, a window or any widget:
  tapi.action of Tapi (on Jolt), on the JVM, without most of its checks.

      (action/install! app
        {:add-item {:accels [\"<Control>n\"] :on-activate #(add-todo!)}
         :zoom     {:parameter :int :on-activate (fn [pct] (zoom! pct))}
         :quit     #(gio-app/quit! app)})

      (action/set-action! btn app :add-item)
      (action/set-action! zoom-btn app :zoom 150)
      (action/set-enabled! app :add-item false)

  A widget class has actions of its own through `install-class!` from
  :class-init, or `:actions` in defclass; their handlers get the widget
  first. A widget's own group: (install! widget :prefix {...}).

  An entry is a function (:on-activate) or a map of :on-activate,
  :parameter (:boolean :string :int :uint :int64 :uint64 :double or a type
  string), :state, :on-change, :enabled and :accels. A class action's map
  has :on-activate and :parameter, or :property."
  (:require [qetra.convert :as cv]
            [qetra.variant :as variant])
  (:import [org.gnome.gio Action ActionMap SimpleAction SimpleActionGroup
            SimpleAction$ActivateCallback]
           [org.gnome.glib Type Variant]
           [org.gnome.gobject GObject GObjects TypeClass TypeInstance GObject$NotifyCallback]
           [org.gnome.gtk Actionable ApplicationWindow Widget Widget$WidgetClass
            WidgetActionActivateFunc Window]
           [java.util WeakHashMap]))

(defn- bad! [msg data]
  (throw (ex-info msg (merge {:type :qetra/bad-action} data))))

(defn- action-name ^String [k]
  (let [n (cv/kw-or-name k)]
    (when-not (and (string? n) (re-matches #"[A-Za-z0-9][A-Za-z0-9-]*" n))
      (bad! (str "Not an action name: " (pr-str k)) {:action k}))
    n))

(defn- report! [what ^Throwable e]
  (binding [*out* *err*]
    (println (str "qetra.action: " what " threw: " e))
    (.printStackTrace e)))

(defn- gtype-long ^long [^TypeInstance obj]
  (.getValue (.readGType (.readGClass obj))))

;; ---------------------------------------------------------------------------
;; Class actions: GType -> {"prefix.name" {:param "i" | nil}}, for set-action!
;; to know a class action's parameter type, and set-enabled! that it is one.

(defonce ^:private class-actions (atom {}))

(defn- class-action [^long g full]
  (loop [g g]
    (when-not (zero? g)
      (or (get-in @class-actions [g full])
          (recur (.getValue (GObjects/typeParent (Type. g))))))))

(defn install-class!
  "Installs actions on a widget class (gtk_widget_class_install_action);
  call it from :class-init with the klass it is given."
  [^TypeClass klass prefix actions]
  (let [wc  (Widget$WidgetClass. (.handle klass))
        g   (.getValue (.readGType klass))
        pre (action-name prefix)]
    (doseq [[nm spec] actions]
      (let [spec (if (fn? spec) {:on-activate spec} spec)
            full (str pre "." (action-name nm))
            pt   (variant/type-string (:parameter spec))]
        (if-let [p (:property spec)]
          (.installPropertyAction wc full (cv/kw-or-name p))
          (let [f (:on-activate spec)]
            (.installAction wc full pt
                            (reify WidgetActionActivateFunc
                              (run [_ w _ v]
                                (try (if v (f w (variant/->clj v)) (f w))
                                     (catch Throwable e (report! (str "class action " full) e))))))))
        (swap! class-actions assoc-in [g full] {:param pt :property (:property spec)})))
    nil))

;; ---------------------------------------------------------------------------
;; Simple actions

(defn- make-action ^SimpleAction [nm spec]
  (let [spec (if (fn? spec) {:on-activate spec} spec)
        {:keys [on-activate on-change state enabled]} spec
        n    (action-name nm)
        pt   (variant/variant-type (:parameter spec))
        st   (when (contains? spec :state)
               (or (variant/type-string (:state-type spec))
                   (variant/type-string (:parameter spec))
                   (cond (boolean? state) "b" (string? state) "s"
                         (integer? state) "i" (double? state) "d")))
        a    (if st
               (SimpleAction/stateful n pt (variant/new st state))
               (SimpleAction. n pt))]
    (when on-activate
      (.onActivate a (reify SimpleAction$ActivateCallback
                       (run [_ v]
                         (try (if pt (on-activate (variant/->clj v)) (on-activate))
                              (catch Throwable e (report! (str "action " n) e)))))))
    (when on-change
      (.onNotify a "state" (reify GObject$NotifyCallback
                             (run [_ _]
                               (try (on-change (variant/->clj (.getState a)))
                                    (catch Throwable e (report! (str "action " n) e)))))))
    (when (false? enabled) (.setEnabled a false))
    a))

(defn- prefix-of [target]
  (cond (instance? org.gnome.gio.Application target) "app"
        (instance? ApplicationWindow target) "win"))

(defn- application-of [target]
  (cond (instance? org.gnome.gtk.Application target) target
        (instance? Window target) (.getApplication ^Window target)))

;; A widget's groups, by widget: GTK keeps them but cannot hand them back.
(defonce ^:private groups (WeakHashMap.))

(defn- group-of! ^SimpleActionGroup [^Widget w prefix]
  (locking groups
    (or (get-in (.get groups w) [prefix])
        (let [g (SimpleActionGroup.)]
          (.insertActionGroup w prefix g)
          (.put groups w (assoc (.get groups w) prefix g))
          g))))

(defn install!
  "Adds actions to an application or an application window (two
  arguments), or to a widget's own group under `prefix` (three); answers
  the target."
  ([target actions]
   (when-not (instance? ActionMap target)
     (bad! (str "install! needs an application or an application window, got " (class target)
                "; for another widget, give a prefix")
           {:value target}))
   (let [prefix (prefix-of target)
         app    (application-of target)]
     (doseq [[nm spec] actions]
       (.addAction ^ActionMap target (make-action nm spec))
       (when-let [accels (and (map? spec) (:accels spec))]
         (when-not (and app prefix)
           (bad! (str "action " nm ": :accels need an application") {:action nm}))
         (.setAccelsForAction ^org.gnome.gtk.Application app (str prefix "." (action-name nm))
                              (into-array String accels)))))
   target)
  ([^Widget widget prefix actions]
   (let [g (group-of! widget (action-name prefix))]
     (doseq [[nm spec] actions] (.addAction g (make-action nm spec))))
   widget))

;; ---------------------------------------------------------------------------
;; Finding an action again

(defn- found
  "{:name \"prefix.name\"} and :action (a GAction) or :class (a class
  action of :widget)."
  ([target nm]
   (let [prefix (prefix-of target)
         n      (action-name nm)
         a      (when (instance? ActionMap target) (.lookupAction ^ActionMap target n))]
     (when-not prefix
       (bad! (str (class target) " has no prefix of its own: give the one it is inserted under")
             {:action nm}))
     (when-not a (bad! (str (class target) " has no action " (pr-str nm)) {:action nm}))
     {:name (str prefix "." n) :action a}))
  ([target prefix nm]
   (let [pre  (action-name prefix)
         n    (action-name nm)
         full (str pre "." n)]
     (if (instance? Widget target)
       (let [g  (locking groups (get (.get groups target) pre))
             a  (when g (.lookupAction ^SimpleActionGroup g n))
             ca (class-action (gtype-long target) full)]
         (cond a  {:name full :action a}
               ca {:name full :class ca :widget target}
               :else (bad! (str (class target) " has no action " full) {:action full})))
       (let [a (.lookupAction ^ActionMap target n)]
         (when-not a (bad! (str (class target) " has no action " (pr-str nm)) {:action nm}))
         {:name full :action a})))))

(defn- find-by [target args n-rest]
  (let [by-prefix? (or (and (instance? Widget target) (not (instance? ActionMap target)))
                       (and (instance? ActionMap target) (nil? (prefix-of target))))
        n-name     (if by-prefix? 2 1)
        [names more] (split-at n-name args)]
    (when (or (< (count names) n-name) (> (count more) n-rest))
      (bad! (if by-prefix?
              "a widget's or a group's action is named by it, its prefix and the name: (... row :todo :delete)"
              "an application's or a window's action is named by it and the name: (... app :quit)")
            {:value (vec args)}))
    [(apply found target names) more]))

(defn qualify
  "The full name of an action, as a button or a menu names it (\"app.quit\")."
  [target & args]
  (:name (first (find-by target args 0))))

(defn- param-type [{:keys [action class]}]
  (if class
    (:param class)
    (some-> (.getParameterType ^Action action) (.dupString))))

(defn set-action!
  "Connects `widget` (any GtkActionable) to an action, with the value it
  activates with when the action takes one; answers the widget."
  [^Actionable widget target & args]
  (if (nil? target)
    (doto widget (.setActionName nil) (.setActionTargetValue nil))
    (let [[f more] (find-by target args 1)
          pt       (param-type f)]
      (cond
        (and pt (empty? more))
        (bad! (str "action " (:name f) " takes a parameter of type " pt "; give a value") {:action (:name f)})
        (and (seq more) (nil? pt))
        (bad! (str "action " (:name f) " takes no parameter, got " (pr-str (first more))) {:action (:name f)}))
      (.setActionName widget nil)
      (.setActionTargetValue widget (when pt (variant/new pt (first more))))
      (.setActionName widget ^String (:name f))))
  widget)

(defn set-enabled!
  "Enables or disables an action; a class action for this widget alone.
  Answers `target`."
  [target & args]
  (let [[{:keys [name action class widget]} [on?]] (find-by target args 1)]
    (if class
      (.actionSetEnabled ^Widget widget ^String name (boolean on?))
      (.setEnabled ^SimpleAction action (boolean on?)))
    target))
