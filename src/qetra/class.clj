(ns qetra.class
  "GObject classes defined in Clojure, whose state is an atom: Tapi's
  tapi.class (on Jolt), on the JVM. A subset: :parent, :properties, :actions,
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
            [qetra.property :as prop])
  (:import [java.lang.foreign Arena FunctionDescriptor Linker MemoryLayout
            MemoryLayout$PathElement MemorySegment SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle MethodHandles MethodType]
           [java.util.concurrent ConcurrentHashMap]
           [org.gnome.glib Type]
           [org.gnome.gobject GObject GObject$ObjectClass GObjects ParamFlags ParamSpec
            TypeClass TypeQuery Value ClassInitFunc InstanceInitFunc TypeInstance TypeFlags]
           [org.javagi.gobject ValueUtil]
           [org.javagi.gobject.types TypeCache]))

;; ---------------------------------------------------------------------------
;; C functions java-gi does not hand us in a usable shape, and upcalls

(def ^:private linker (Linker/nativeLinker))
(def ^:private gobject-lib (SymbolLookup/libraryLookup "libgobject-2.0.so.0" (Arena/global)))

(defn- downcall ^MethodHandle [sym ^FunctionDescriptor fd]
  (.downcallHandle linker (.get (.find ^SymbolLookup gobject-lib sym)) fd
                   (make-array java.lang.foreign.Linker$Option 0)))

(def ^:private A ValueLayout/ADDRESS)
(def ^:private I ValueLayout/JAVA_INT)

(def ^:private notify-by-pspec
  (downcall "g_object_notify_by_pspec" (FunctionDescriptor/ofVoid (into-array MemoryLayout [A A]))))

(defn- report! [what ^Throwable e]
  (binding [*out* *err*]
    (println (str "qetra.class: " what " threw: " e))
    (.printStackTrace e)))

(defn- upcall
  "A C function pointer that calls Clojure fn `f`. An exception would end
  the JVM, so it is printed and the call returns nothing."
  ^MemorySegment [what f ^FunctionDescriptor fd]
  (let [n      (count (.argumentLayouts fd))
        safe   (fn [& args] (try (apply f args) (catch Throwable e (report! what e) nil)))
        lookup (MethodHandles/publicLookup)
        objs   (Class/forName "[Ljava.lang.Object;")
        ;; C's arguments -> Object[] -> ISeq -> (.applyTo safe seq)
        apply  (.bindTo (.findVirtual lookup clojure.lang.IFn "applyTo"
                                      (MethodType/methodType Object clojure.lang.ISeq))
                        safe)
        to-seq (-> (.findStatic lookup clojure.lang.ArraySeq "create"
                                (MethodType/methodType clojure.lang.ArraySeq objs))
                   (.asType (MethodType/methodType clojure.lang.ISeq objs))
                   (.asCollector objs n))
        mh     (.asType (MethodHandles/filterReturnValue to-seq apply) (.toMethodType fd))]
    (.upcallStub linker mh fd (Arena/global) (make-array java.lang.foreign.Linker$Option 0))))

(defn- field-offset ^long [^MemoryLayout layout field]
  (.byteOffset layout (into-array MemoryLayout$PathElement [(MemoryLayout$PathElement/groupElement ^String field)])))

(defn- set-vfunc! [^TypeClass klass field ^MemorySegment fnptr]
  (let [off (field-offset (GObject$ObjectClass/getMemoryLayout) field)]
    (.set (.reinterpret (.handle klass) 256) ValueLayout/ADDRESS off fnptr)))

(defn- vfunc-of ^MemorySegment [^MemorySegment klass field]
  (.get (.reinterpret klass 256) ValueLayout/ADDRESS
        (field-offset (GObject$ObjectClass/getMemoryLayout) field)))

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
        call-finalize   (.downcallHandle linker parent-finalize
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

(defn register!
  "Registers a class with GLib; `defclass` calls this."
  [type-name {:keys [parent properties class-init init actions]}]
  (let [parent-k (when (clojure.core/instance? Klass parent) parent)
        parent   (gtype (or parent (GObject/getType)))
        props    (vec (concat (:props parent-k)
                              (map (fn [[k p]] (normalize k p)) properties)))
        own      (subvec props (count (:props parent-k)))
        pspecs   (mapv param-spec own)
        all-ps   (atom nil)
        [cs is]  (type-sizes parent)
        t        (GObjects/typeRegisterStaticSimple
                  parent type-name (int cs)
                  (reify ClassInitFunc
                    (run [_ klass _]
                      (try
                        ;; a subclass of a class made here gets its own
                        ;; properties' ids after its parent's
                        (class-init! klass own pspecs
                                     (fn [klass]
                                       ;; :actions {prefix {name spec}}: install-class! for each
                                       (doseq [[prefix as] actions]
                                         (action/install-class! klass prefix as))
                                       (when class-init (class-init klass))))
                        (catch Throwable e (report! "class_init" e)))))
                  (int is)
                  (reify InstanceInitFunc
                    (run [_ inst _]
                      (try
                        (let [seg (.handle ^TypeInstance inst)
                              a   (atom (into {} (map (juxt :key :default)) props))]
                          (.put states (.address seg) a)
                          (watch-notify! seg props @all-ps a)
                          (when init (init seg)))
                        (catch Throwable e (report! "instance_init" e)))))
                  (java.util.EnumSet/noneOf TypeFlags))]
    (reset! all-ps (into (vec (:pspecs parent-k)) pspecs))
    ;; java-gi wraps an instance in the Java class it has for its type, or
    ;; else guesses (an interface it implements). Ours get the parent's.
    ;; TypeCache wants a Java class for the type too: the constructor's own.
    (let [ctor (TypeCache/getConstructor parent nil)]
      (TypeCache/register (class ctor) t ctor (TypeCache/getTypeClassConstructor parent)))
    (assoc (->Klass type-name t props) :pspecs @all-ps)))

(defmacro defclass
  "Defines `name` as a GObject class made from Clojure. Options:
  :parent (a GType or a class from here), :properties {key type-or-map},
  :actions {prefix {name spec}} (qetra.action/install-class!),
  :class-init (fn [klass]), :init (fn [instance-segment])."
  [name & [doc-or-opts opts]]
  (let [[doc opts] (if (string? doc-or-opts) [doc-or-opts opts] [nil doc-or-opts])]
    `(defonce ~(vary-meta name assoc :doc doc)
       (register! ~(str name) ~opts))))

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
