(ns qetra.class
  "GObject classes defined in Clojure, whose state is an atom: Tapi's
  tapi.class (on Jolt), on the JVM: :type-name, :parent, :properties,
  :actions, :implements, :template with :children and :callbacks,
  :class-init, :init, and a class made here as the parent of another.

      (class/defclass Counter
        {:parent     (box/gtype)
         :properties {:count {:type :int :min 0}}})

      (def c (class/new Counter {:count 3}))
      (swap! (class/state c) update :count inc)   ; GTK sees notify::count

  java-gi makes subclasses from Java classes: annotations, and virtual
  functions overridden as Java methods it finds by reflection. Clojure
  makes no Java class at run time that java-gi would take (gen-class needs
  AOT), so this registers the type with GLib itself, and puts Clojure
  functions in the class structure as FFM upcalls, as Tapi on Jolt does.
  java-gi sees an instance as its nearest Java class (a Counter is a Box),
  so the generated functions of every parent take it."
  (:refer-clojure :exclude [new instance?])
  (:require [qetra.action :as action]
            [qetra.convert :as cv]
            [qetra.iface :as iface]
            [qetra.native :as n]
            [qetra.property :as prop]
            [qetra.template :as template])
  (:import [java.lang.foreign Arena FunctionDescriptor Linker MemoryLayout
            MemoryLayout$PathElement MemorySegment SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle MethodHandles MethodType]
           [java.util.concurrent ConcurrentHashMap]
           [org.gnome.glib Type]
           [org.gnome.gobject GObject GObject$ObjectClass GObjects ParamFlags ParamSpec
            TypeClass TypeQuery Value TypeInstance TypeFlags]
           [org.javagi.gobject ValueUtil]
           [org.javagi.gobject.types TypeCache]))

;; ---------------------------------------------------------------------------
;; C functions java-gi does not hand us in a usable shape

(def ^:private A n/A)
(def ^:private I n/I)

(def ^:private notify-by-pspec (n/downcall :gobject "g_object_notify_by_pspec" nil [A A]))
(def ^:private register-static-simple
  (n/downcall :gobject "g_type_register_static_simple" n/J [n/J A I A I A I]))

(def ^:private report! n/report!)

(defn- upcall [what f ^FunctionDescriptor fd]
  (n/upcall what f (.orElse (.returnLayout fd) nil) (vec (.argumentLayouts fd))))

(defn- set-vfunc! [^TypeClass klass field ^MemorySegment fnptr]
  (n/write-pointer! (.handle klass) (n/field-offset (GObject$ObjectClass/getMemoryLayout) field) fnptr))

(defn- vfunc-of ^MemorySegment [^MemorySegment klass field]
  (n/read-pointer klass (n/field-offset (GObject$ObjectClass/getMemoryLayout) field)))

;; ---------------------------------------------------------------------------
;; State: one atom per instance, by address, from instance_init to finalize

(def ^:private states (ConcurrentHashMap.))

(defn- address ^long [x]
  (cond
    (clojure.core/instance? MemorySegment x) (.address ^MemorySegment x)
    :else (.address (.handle ^org.javagi.base.Proxy x))))

(defn state
  "The atom holding `obj`'s state."
  [obj]
  (or (.get states (address obj))
      (throw (ex-info "Not an instance of a class made by qetra.class" {:object obj}))))

;; ---------------------------------------------------------------------------
;; Properties

(def ^:private flags
  (cv/flags ParamFlags [:readable :writable :explicit-notify]))

(def ^:private kinds
  {:string  {:zero nil}
   :boolean {:zero false}
   :int     {:zero 0 :min Integer/MIN_VALUE :max Integer/MAX_VALUE}
   :double  {:zero 0.0 :min (- Double/MAX_VALUE) :max Double/MAX_VALUE}
   :object  {:zero nil}})

(defn- normalize [k p]
  (let [p (if (keyword? p) {:type p} p)
        z (get-in kinds [(:type p) :zero])]
    (when-not (kinds (:type p))
      (throw (ex-info (str "Property " k ": type is one of " (keys kinds)) {:property k})))
    (merge (select-keys (kinds (:type p)) [:min :max]) {:default z} p {:key k})))

(defn- param-spec ^ParamSpec [{:keys [key type default min max]}]
  (let [n (name key)]
    (case type
      :string  (GObjects/paramSpecString n n n ^String default flags)
      :boolean (GObjects/paramSpecBoolean n n n (boolean default) flags)
      :int     (GObjects/paramSpecInt n n n (int min) (int max) (int default) flags)
      :double  (GObjects/paramSpecDouble n n n (double min) (double max) (double default) flags)
      :object  (GObjects/paramSpecObject n n n (GObject/getType) flags))))

(defn- from-value [{:keys [type]} x]
  (case type
    :int (some-> x long)
    x))

(defn- to-value-object [{:keys [type]} x]
  (case type
    :int (int (or x 0))
    :double (double (or x 0.0))
    :boolean (boolean x)
    x))

;; ---------------------------------------------------------------------------
;; Classes

(defrecord Klass [type-name ^Type gtype props])

(def ^:private klasses (ConcurrentHashMap.))   ; GType value -> Klass

(defn gtype
  "The GType of a class made here, or of anything java-gi wraps."
  ^Type [x]
  (if (clojure.core/instance? Klass x) (:gtype x) x))

(defn- type-sizes [^Type parent]
  (let [q (TypeQuery.)]
    (GObjects/typeQuery parent q)
    [(.readClassSize q) (.readInstanceSize q)]))

(defn- class-init! [^TypeClass klass props pspecs class-init]
  (let [parent-finalize (vfunc-of (.handle (.peekParent klass)) "finalize")
        call-finalize   (.downcallHandle n/linker parent-finalize
                                         (FunctionDescriptor/ofVoid (into-array MemoryLayout [A]))
                                         (make-array java.lang.foreign.Linker$Option 0))]
    (set-vfunc! klass "set_property"
                (upcall "set_property"
                        (fn [^MemorySegment obj id ^MemorySegment v _pspec]
                          (let [p (nth props (dec id))]
                            (swap! (.get states (.address obj)) assoc (:key p)
                                   (from-value p (ValueUtil/valueToObject (Value. v))))))
                        (FunctionDescriptor/ofVoid (into-array MemoryLayout [A I A A]))))
    (set-vfunc! klass "get_property"
                (upcall "get_property"
                        (fn [^MemorySegment obj id ^MemorySegment v _pspec]
                          (let [p (nth props (dec id))
                                x (get @(.get states (.address obj)) (:key p))]
                            (ValueUtil/objectToValue (to-value-object p x) (Value. v))))
                        (FunctionDescriptor/ofVoid (into-array MemoryLayout [A I A A]))))
    (set-vfunc! klass "finalize"
                (upcall "finalize"
                        (fn [^MemorySegment obj]
                          (.remove states (.address obj))
                          (.invokeWithArguments call-finalize (object-array [obj])))
                        (FunctionDescriptor/ofVoid (into-array MemoryLayout [A]))))
    (let [oc (GObject$ObjectClass. (.handle klass))]
      (doseq [[i ps] (map-indexed vector pspecs)]
        (.installProperty oc (int (inc i)) ps)))
    (when class-init (class-init klass))))

(defn- watch-notify! [^MemorySegment obj props pspecs a]
  (let [addr (.address obj)]
    (add-watch a ::notify
               (fn [_ _ old new]
                 (doseq [[p ^ParamSpec ps] (map vector props pspecs)
                         :when (not= (get old (:key p)) (get new (:key p)))]
                   (.invokeWithArguments notify-by-pspec
                                         (object-array [(MemorySegment/ofAddress addr) (.handle ps)])))))))

(defn- gtype-of-class
  "The GType of `t`, a GType or a java-gi Java class (its static getType)."
  ^Type [t]
  (if (clojure.core/instance? Class t)
    (.invoke (.getMethod ^Class t "getType" (make-array Class 0)) nil (object-array 0))
    t))

(defn- java-constructor
  "How java-gi makes the Java object of an instance: as its parent's, or,
  for a plain GObject implementing an interface java-gi has a Java class
  for (ListModel), as that, so it can be passed where one is wanted."
  [^Type parent implements]
  (let [impl (when (= (.getValue parent) (.getValue (GObject/getType)))
               (some iface/java-impl (keys implements)))]
    (if impl
      (let [c (.getConstructor ^Class impl (into-array Class [MemorySegment]))]
        (reify java.util.function.Function
          (apply [_ seg] (.newInstance c (object-array [seg])))))
      (TypeCache/getConstructor parent nil))))

(defn register!
  "Registers a class with GLib; `defclass` calls this."
  [type-name {:keys [parent properties class-init init actions implements
                     template children callbacks]}]
  (let [parent-k (when (clojure.core/instance? Klass parent) parent)
        parent   (gtype (or parent (GObject/getType)))
        props    (vec (concat (:props parent-k)
                              (map (fn [[k p]] (normalize k p)) properties)))
        own      (subvec props (count (:props parent-k)))
        pspecs   (mapv param-spec own)
        all-ps   (atom nil)
        ;; :children is a seq of names, or {name type}: naming a type (a
        ;; GType, or java-gi's Java class) makes sure it is registered
        ;; before GtkBuilder meets it in the UI file
        children (if (map? children) (do (run! gtype-of-class (vals children)) (keys children)) children)
        _        (when (and (or children callbacks) (not template))
                   (throw (ex-info (str type-name ": :children and :callbacks need a :template")
                                   {:type :qetra/bad-class})))
        [cs is]  (type-sizes parent)
        ;; class_init and instance_init are C function pointers of our
        ;; own, for the life of the program: GLib calls them for every
        ;; instance. Handed to java-gi's typeRegisterStaticSimple as Java
        ;; objects, their stubs went with them when the GC took them.
        class-init* (n/upcall (str type-name " class_init")
                              (fn [^MemorySegment klass _]
                                ;; a subclass of a class made here gets its
                                ;; own properties' ids after its parent's
                                (class-init! (TypeClass. klass) own pspecs
                                             (fn [klass]
                                               (when template
                                                 (template/class-init! type-name klass template children callbacks))
                                               ;; :actions {prefix {name spec}}: install-class! for each
                                               (doseq [[prefix as] actions]
                                                 (action/install-class! klass prefix as))
                                               (when class-init (class-init klass)))))
                              nil [A A])
        instance-init* (n/upcall (str type-name " instance_init")
                                 (fn [^MemorySegment seg _]
                                   (let [a (atom (into {} (map (juxt :key :default)) props))]
                                     (.put states (.address seg) a)
                                     (watch-notify! seg props @all-ps a)
                                     (when template (template/instance-init! seg))
                                     (when init (init seg))))
                                 nil [A A])
        t        (Type. (with-open [arena (Arena/ofConfined)]
                          (n/call register-static-simple (.getValue parent) (.allocateFrom arena ^String type-name)
                                  (int cs) class-init* (int is) instance-init* (int 0))))]
    (when (zero? (.getValue t))
      (throw (ex-info (str "GLib did not register " type-name " (a type of that name exists?)")
                      {:type :qetra/bad-class :type-name type-name})))
    (doseq [[java-iface fns] implements]
      (iface/add! type-name t java-iface fns))
    (reset! all-ps (into (vec (:pspecs parent-k)) pspecs))
    ;; java-gi wraps an instance in the Java class it has for its type, or
    ;; else guesses (an interface it implements). Ours get the parent's.
    ;; TypeCache wants a Java class for the type too: the constructor's own.
    (let [ctor (java-constructor parent implements)]
      (TypeCache/register (class ctor) t ctor (TypeCache/getTypeClassConstructor parent)))
    (let [k (assoc (->Klass type-name t props) :pspecs @all-ps :children (set children))]
      (.put klasses (.getValue t) k)
      k)))

(defmacro defclass
  "Defines `name` as a GObject class made from Clojure. Options:
  :type-name (the GType's name, by default `name`; UI files use it),
  :parent (a GType or a class from here), :properties {key type-or-map},
  :actions {prefix {name spec}} (qetra.action/install-class!),
  :implements {JavaInterface {vfunc fn}} (qetra.iface),
  :template (a GResource path, or UI XML), :children (names, or {name
  type}, a GType or java-gi class; see `child`), :callbacks {handler-name fn} (qetra.template),
  :class-init (fn [klass]), :init (fn [instance-segment])."
  [name & [doc-or-opts opts]]
  (let [[doc opts] (if (string? doc-or-opts) [doc-or-opts opts] [nil doc-or-opts])]
    `(defonce ~(vary-meta name assoc :doc doc)
       (let [opts# ~opts]
         (register! (or (:type-name opts#) ~(str name)) opts#)))))

(defn new
  "A new instance of class `k`, with properties from `props`."
  ([k] (qetra.class/new k {}))
  ([k props]
   (let [o (GObject/newInstance ^Type (gtype k) (object-array 0))]
     (when (seq props) (apply prop/set! o (mapcat identity props)))
     o)))

(defn instance?
  "Is `obj` an instance of class `k` (or of a subclass)?"
  [k obj]
  (GObjects/typeCheckInstanceIsA (TypeInstance. (.handle ^org.javagi.base.Proxy obj)) (gtype k)))

(defn- type-of ^Type [obj]
  ;; G_TYPE_FROM_INSTANCE: the class pointer first, the GType first in it
  (let [seg (n/segment obj)]
    (Type. (.get (.reinterpret (n/read-pointer seg 0) 8) ValueLayout/JAVA_LONG 0))))

(defn child*
  "Child `k` of the template of `widget`'s class (or of a parent's made
  here), as :children names it: the widget with that id in the UI file.
  See `child`."
  [widget k]
  (loop [^Type t (type-of widget)]
    (if (or (nil? t) (= 0 (.getValue t)))
      (throw (ex-info (str "No template child " k) {:type :qetra/bad-child :child k}))
      (let [klass (.get klasses (.getValue t))]
        (if (and klass (contains? (:children klass) k))
          (template/child widget t k)
          (recur (GObjects/typeParent t)))))))

;; ---------------------------------------------------------------------------
;; Typed children: their Java classes, known when the code using them is
;; compiled, so that a call on one needs no type hint

(defonce ^:private child-classes (atom {}))   ; ns name -> {key Class}

(defmacro defchildren
  "Defines `name` as the map of a template's children, {key java-gi-class},
  for defclass's :children; and makes (child x key) in this namespace (or
  any other, for a key named once) give a widget of that class, with no
  type hint needed:

      (class/defchildren window-children
        {:toasts ToastOverlay
         :split  NavigationSplitView})

      (.addToast (class/child self :toasts) toast)

  It must come before the code that calls `child`: in a file, above the
  handlers, which come above the defclass that names them."
  [name m]
  (let [classes (into {} (for [[k sym] m
                               :let [c (resolve sym)]]
                           (if (clojure.core/instance? Class c)
                             [k c]
                             (throw (ex-info (str "defchildren " name ": " k " is " sym
                                                  ", not a Java class (a java-gi class, imported)")
                                             {:type :qetra/bad-child :child k})))))]
    (swap! child-classes assoc (ns-name *ns*) classes)
    `(def ~name ~m)))

(defn- child-class
  "The class `k` was given by defchildren: in this namespace, or else in
  any, when all that name it agree."
  ^Class [k]
  (or (get-in @child-classes [(ns-name *ns*) k])
      (let [cs (distinct (keep #(get % k) (vals @child-classes)))]
        (when (= 1 (count cs)) (first cs)))))

(defmacro child
  "Child `k` of the template of `widget` (see child*). With a literal key
  defchildren named, the result is hinted with its class."
  [widget k]
  (let [form `(child* ~widget ~k)]
    (if-let [c (and (keyword? k) (child-class k))]
      (with-meta form {:tag (symbol (.getName ^Class c))})
      form)))
