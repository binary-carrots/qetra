(ns qetra.iface
  "Interfaces a class made by qetra.class implements, as its :implements:

      (class/defclass Articles
        {:type-name  \"GovarArticles\"
         :implements {ListModel {:get-item-type (fn [self] (class/gtype Article))
                                 :get-n-items   (fn [self] (count ...))
                                 :get-item      (fn [self i] ...)}}})

  The key is java-gi's Java interface; each function fills one slot of the
  C interface structure, and gets the instance as a java-gi object. java-gi
  overrides virtual functions with Java methods found by reflection, so a
  Clojure function needs its C signature from here: the interfaces known
  are in `known`, and `register!` adds one."
  (:require [qetra.native :as n])
  (:import [java.lang.foreign Arena MemoryLayout MemorySegment]
           [org.gnome.glib Type]
           [org.gnome.gio ListModel ListModel$ListModel$Impl ListModel$ListModelInterface]))

(set! *warn-on-reflection* true)

(defn- gtype-value ^long [x]
  (let [^Type t (if (instance? Type x) x (:gtype x))] (.getValue t)))

(def ^:private object-ref (n/downcall :gobject "g_object_ref" n/A [n/A]))

(defn- owned-pointer
  "`o` as a pointer the caller owns a reference to (transfer full)."
  ^MemorySegment [o]
  (if (nil? o)
    MemorySegment/NULL
    (n/call object-ref (n/segment o))))

(defonce ^{:doc "Java interface -> {:gtype (fn []) :layout (fn []) :impl
  Java class wrapping a pointer, :vfuncs {key {:field :ret :args :adapt}}}.
  :adapt turns the user's function into one taking C's arguments."}
  known
  (atom
   {ListModel
    {:gtype  #(ListModel/getType)
     :layout #(ListModel$ListModelInterface/getMemoryLayout)
     :impl   ListModel$ListModel$Impl
     :vfuncs {:get-item-type {:field "get_item_type" :ret n/J :args [n/A]
                              :adapt (fn [f] (fn [self] (gtype-value (f (n/wrap self)))))}
              :get-n-items   {:field "get_n_items" :ret n/I :args [n/A]
                              :adapt (fn [f] (fn [self] (unchecked-int (f (n/wrap self)))))}
              :get-item      {:field "get_item" :ret n/A :args [n/A n/I]
                              :adapt (fn [f] (fn [self i]
                                               (owned-pointer (f (n/wrap self) (Integer/toUnsignedLong i)))))}}}}))

(defn register!
  "Makes interface `java-iface` known; see `known` for `spec`."
  [java-iface spec]
  (swap! known assoc java-iface spec))

(defn- spec-of [iface]
  (or (@known iface)
      (throw (ex-info (str "qetra.iface does not know " iface "; qetra.iface/register! it")
                      {:type :qetra/bad-interface :interface iface}))))

(def ^:private add-interface
  (n/downcall :gobject "g_type_add_interface_static" nil [n/J n/J n/A]))

(defn- error-value [ret]
  (condp = ret n/J 0 n/I (int 0) n/A MemorySegment/NULL nil))

(defn add!
  "Makes GType `t` implement `iface` with `fns`, {vfunc-key fn}."
  [type-name ^Type t iface fns]
  (let [{:keys [gtype layout vfuncs]} (spec-of iface)
        ^MemoryLayout layout (layout)
        unknown (remove (set (keys vfuncs)) (keys fns))
        _       (when (seq unknown)
                  (throw (ex-info (str type-name ": " (.getSimpleName ^Class iface) " has no " (vec unknown)
                                       "; it has " (vec (keys vfuncs)))
                                  {:type :qetra/bad-interface :interface iface :unknown unknown})))
        slots   (mapv (fn [[k f]]
                        (let [{:keys [field ret args adapt]} (vfuncs k)]
                          [(n/field-offset layout field)
                           (n/upcall (str type-name " " (name k)) (adapt f) ret args (error-value ret))]))
                      fns)
        init    (n/upcall (str type-name " interface_init")
                          (fn [^MemorySegment iface-struct _]
                            (doseq [[off stub] slots] (n/write-pointer! iface-struct off stub)))
                          nil [n/A n/A])
        ;; GInterfaceInfo: interface_init, interface_finalize, interface_data
        info    (.allocate (Arena/global) 24 8)]
    (n/write-pointer! info 0 init)
    (n/call add-interface (.getValue t) (.getValue ^Type (gtype)) info)))

(defn java-impl
  "The Java class java-gi wraps a pointer of `iface` in, if it has one."
  ^Class [iface]
  (:impl (@known iface)))
