(ns qetra.template
  "The template of a widget class: a UI file that describes the widgets
  inside each instance. qetra.class/defclass takes it as :template,
  :children and :callbacks; this stands behind them.

  In C: gtk_widget_class_set_template_from_resource,
  gtk_widget_class_bind_template_child and a template scope in class_init,
  gtk_widget_init_template in instance_init.

  java-gi has templates for Java classes (@GtkTemplate, BuilderJavaScope),
  found by reflection on the class; a Clojure class has no such Java class.
  So a handler named in the UI file is found through a GtkBuilderScope of
  our own: GTK's GtkBuilderCScope (it finds types by name), with
  create_closure looking in the class's :callbacks. One marshaller serves
  every signal: the GValues say what they hold.

  A handler gets the signal's arguments, the emitter first, then the
  template's instance; with swapped=\"yes\", the instance first and the
  emitter last. What it returns is the signal's return value."
  (:require [qetra.native :as n])
  (:import [java.lang.foreign Arena MemorySegment ValueLayout]
           [java.util.concurrent ConcurrentHashMap]
           [org.gnome.glib Type]
           [org.gnome.gobject Closure GObjects TypeClass TypeFlags TypeQuery Value]
           [org.gnome.gtk BuilderCScope BuilderScope BuilderScope$BuilderScope$Impl
            BuilderScope$BuilderScopeInterface Widget Widget$WidgetClass]
           [org.javagi.gobject ValueUtil]))

(set! *warn-on-reflection* true)

(def ^:private init-template (n/downcall :gtk "gtk_widget_init_template" nil [n/A]))
(def ^:private current-object (n/downcall :gtk "gtk_builder_get_current_object" n/A [n/A]))
(def ^:private builder-error-quark (n/downcall :gtk "gtk_builder_error_quark" n/I []))
(def ^:private set-error (n/downcall :glib "g_set_error_literal" nil [n/A n/I n/I n/A]))
(def ^:private closure-new (n/downcall :gobject "g_closure_new_simple" n/A [n/I n/A]))
(def ^:private closure-set-marshal (n/downcall :gobject "g_closure_set_marshal" nil [n/A n/A]))
(def ^:private closure-add-finalize
  (n/downcall :gobject "g_closure_add_finalize_notifier" nil [n/A n/A n/A]))
(def ^:private watch-closure (n/downcall :gobject "g_object_watch_closure" nil [n/A n/A]))
(def ^:private object-new (n/downcall :gobject "g_object_new_with_properties" n/A [n/J n/I n/A n/A]))

(def ^:private closure-size (.byteSize (Closure/getMemoryLayout)))
(def ^:private value-size (long (.byteSize (Value/getMemoryLayout))))
(def ^:private closure-data-offset (n/field-offset (Closure/getMemoryLayout) "data"))
;; GTK_BUILDER_CLOSURE_SWAPPED
(def ^:private swapped-flag 1)

;; ---------------------------------------------------------------------------
;; Handlers: one GClosure per <signal> of each instance

(def ^:private ^ConcurrentHashMap closures (ConcurrentHashMap.))   ; closure address -> {:t :name :swapped? :callbacks}

(defn closure-count "Template closures alive, for checks." [] (.size closures))

(defn- read-value [^MemorySegment params ^long i]
  (ValueUtil/valueToObject (Value. ^MemorySegment (.asSlice params (* i (long value-size)) (long value-size)))))

(defonce ^:private marshal
  ;; GClosureMarshal (closure, return_value, n_param_values, param_values, hint, data)
  (n/upcall "template handler"
            (fn [^MemorySegment closure ^MemorySegment ret n ^MemorySegment params _ _]
              (let [{:keys [type-name name swapped? callbacks]} (.get closures (.address closure))
                    f      (or (get callbacks name)
                               (throw (ex-info (str type-name ": no " name " in :callbacks") {})))
                    self   (n/wrap (n/read-pointer closure closure-data-offset))
                    params (.reinterpret params (* (long n) value-size))
                    args   (mapv #(read-value params %) (range n))
                    r      (apply f (if swapped?
                                      (-> [self] (into (rest args)) (conj (first args)))
                                      (conj args self)))]
                ;; a void signal's return value is NULL, or holds no type
                (when-not (or (= 0 (.address ret))
                              (= 0 (.get (.reinterpret ret 8) ValueLayout/JAVA_LONG 0)))
                  (ValueUtil/objectToValue r (Value. (.reinterpret ret value-size))))))
            nil [n/A n/A n/I n/A n/A n/A]))

(defonce ^:private closure-finalized
  (n/upcall "template closure finalize"
            (fn [_ ^MemorySegment closure] (.remove closures (.address closure)))
            nil [n/A n/A]))

;; ---------------------------------------------------------------------------
;; The scope: one per class, so that a name means that class's handler

(def ^:private ^ConcurrentHashMap scopes (ConcurrentHashMap.))     ; scope address -> {:type-name :callbacks}

(defn- error! [^MemorySegment err ^String msg]
  (with-open [a (Arena/ofConfined)]
    (n/call set-error err (n/call builder-error-quark) (int 0) (.allocateFrom a msg))))

(defonce ^:private create-closure
  ;; (scope, builder, function_name, flags, object, error) -> GClosure*
  (n/upcall "template create_closure"
            (fn [^MemorySegment scope builder nm flags ^MemorySegment object err]
              (let [{:keys [type-name callbacks]} (.get scopes (.address scope))
                    k (keyword (n/c-string nm))]
                (if-not (contains? callbacks k)
                  (do (error! err (str type-name ": no handler " k " in :callbacks; it has "
                                       (vec (keys callbacks))))
                      MemorySegment/NULL)
                  (let [^MemorySegment o (if (= 0 (.address object)) (n/call current-object builder) object)
                        ^MemorySegment c (n/call closure-new (int closure-size) o)]
                    (.put closures (.address c) {:type-name type-name :name k :callbacks callbacks
                                                 :swapped? (= swapped-flag (bit-and (int flags) swapped-flag))})
                    (n/call closure-set-marshal c marshal)
                    (n/call closure-add-finalize c MemorySegment/NULL closure-finalized)
                    ;; not called once o is disposed
                    (when-not (= 0 (.address o)) (n/call watch-closure o c))
                    c))))
            n/A [n/A n/A n/A n/I n/A n/A] MemorySegment/NULL))

(defonce ^:private scope-type
  ;; QetraBuilderScope: a GtkBuilderCScope whose create_closure is ours.
  ;; The interface vtable starts as a copy of the parent's.
  (delay
    (let [parent (BuilderCScope/getType)
          q      (doto (TypeQuery.) (->> (GObjects/typeQuery parent)))
          t      (GObjects/typeRegisterStaticSimple parent "QetraBuilderScope"
                                                    (.readClassSize q) nil (.readInstanceSize q) nil
                                                    (java.util.EnumSet/noneOf TypeFlags))
          off    (n/field-offset (BuilderScope$BuilderScopeInterface/getMemoryLayout) "create_closure")
          init   (n/upcall "QetraBuilderScope interface_init"
                           (fn [iface _] (n/write-pointer! iface off create-closure))
                           nil [n/A n/A])
          info   (.allocate (Arena/global) 24 8)]
      (n/write-pointer! info 0 init)
      (n/call (n/downcall :gobject "g_type_add_interface_static" nil [n/J n/J n/A])
              (.getValue t) (.getValue (BuilderScope/getType)) info)
      t)))

(defn- new-scope
  "A scope finding `callbacks`' handlers; kept for the life of the program,
  as the class that uses it is."
  ^MemorySegment [type-name callbacks]
  (let [^MemorySegment s (n/call object-new (.getValue ^Type @scope-type) (int 0)
                                 MemorySegment/NULL MemorySegment/NULL)]
    (.put scopes (.address s) {:type-name type-name :callbacks callbacks})
    s))

;; ---------------------------------------------------------------------------

(defn class-init!
  "In class_init: the template, from a GResource path, or UI XML (a string
  starting with <); its children by name; the scope for its handlers."
  [type-name ^TypeClass klass template children callbacks]
  (let [wc (Widget$WidgetClass. (.handle klass))]
    (if (.startsWith ^String template "<")
      (.setTemplate wc (.getBytes ^String template "UTF-8"))
      (.setTemplateFromResource wc template))
    (doseq [k children]
      ;; offset 0: nothing is stored; class/child asks for it by name
      (.bindTemplateChildFull wc (name k) false 0))
    (.setTemplateScope wc (BuilderScope$BuilderScope$Impl. (new-scope type-name callbacks)))))

(defn instance-init!
  "In instance_init: builds the template's widgets."
  [^MemorySegment instance]
  (n/call init-template instance))

(defn child
  "Child `k` of the template of class GType `t`, in `widget`."
  [^Widget widget ^Type t k]
  (.getTemplateChild widget t (name k)))
