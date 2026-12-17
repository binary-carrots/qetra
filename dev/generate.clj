(ns generate
  "Qetra's generated namespaces: java-gi's classes, found by reflection,
  named as Tapi names its bindings.

      clojure -M:dev -m generate

  java-gi already binds every GIR namespace in Java. This writes one
  Clojure namespace per java-gi class, named as Tapi names it
  (gtk_button_new_with_label -> gtk.button/new-with-label,
  gtk_widget_get_visible -> gtk.widget/visible?, signals connect-x!),
  each function a type-hinted call to the Java method. Enums are keywords,
  flags sets of keywords, as in Tapi on Jolt.

  Java drops parameter names, so the GIR files give them back, with the C
  name for each docstring."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.xml :as xml])
  (:import [java.lang.reflect Method Constructor Modifier ParameterizedType]
           [java.util.jar JarFile]))

;; ---------------------------------------------------------------------------
;; What to bind

(def packages
  "java-gi package -> Tapi namespace prefix, GIR file."
  [["org.gnome.glib"    "glib"    "GLib-2.0"    "GLib"]
   ["org.gnome.gobject" "gobject" "GObject-2.0" "GObjects"]
   ["org.gnome.gio"     "gio"     "Gio-2.0"     "Gio"]
   ["org.gnome.gdk"     "gdk"     "Gdk-4.0"     "Gdk"]
   ["org.gnome.gsk"     "gsk"     "Gsk-4.0"     "Gsk"]
   ["org.gnome.pango"   "pango"   "Pango-1.0"   "Pango"]
   ["org.gnome.gtk"     "gtk"     "Gtk-4.0"     "Gtk"]
   ["org.gnome.adw"     "adw"     "Adw-1"       "Adw"]])

(def out-dir "generated")

;; ---------------------------------------------------------------------------
;; Names: Tapi's rules (tapi.names in Tapi's generator), applied to Java names

(def ^:private one-word
  [["DBus" "Dbus"] ["IPv" "Ipv"] ["3D" "3d"] ["CScope" "Cscope"] ["CClosure" "Cclosure"]])

(defn camel->kebab [s]
  (let [s (reduce (fn [s [from to]] (str/replace s from to)) s one-word)]
    (-> s
        (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
        (str/replace #"([A-Z])([A-Z][a-z])" "$1-$2")
        str/lower-case)))

(defn snake->camel [s]
  (str/replace s #"_([a-z0-9])" (fn [[_ c]] (str/upper-case c))))

(def ^:private renamed
  "java-gi class names that differ from GIR's: GObject.Object, Gtk.Builder,
  and each namespace's own functions (Tapi puts those in x.functions)."
  {"GObject" "Object" "GtkBuilder" "Builder"
   "GLib" "functions" "GObjects" "functions" "Gio" "functions" "Gdk" "functions"
   "Gsk" "functions" "Pango" "functions" "Gtk" "functions" "Adw" "functions"})

(defn gir-type-name [^Class c]
  (get renamed (.getSimpleName c) (.getSimpleName c)))

(defn class-ns [prefix ^Class c]
  (str prefix "." (camel->kebab (gir-type-name c))))

;; ---------------------------------------------------------------------------
;; Classes in a jar

(defn- jar-of ^String [^Class c]
  (.getPath (.getLocation (.getCodeSource (.getProtectionDomain c)))))

(defn- package-classes [pkg probe-name]
  (let [probe (Class/forName (str pkg "." probe-name) false (clojure.lang.RT/baseLoader))
        dir   (str (str/replace pkg "." "/") "/")]
    (with-open [jar (JarFile. (jar-of probe))]
      (->> (enumeration-seq (.entries jar))
           (map #(.getName ^java.util.jar.JarEntry %))
           (filter #(and (str/starts-with? % dir)
                         (str/ends-with? % ".class")
                         (not (str/includes? % "$"))
                         (not (str/includes? (subs % (count dir)) "/"))))
           (map #(-> % (subs 0 (- (count %) 6)) (str/replace "/" ".")))
           (map #(Class/forName % false (clojure.lang.RT/baseLoader)))
           doall))))

(defn- public? [m] (Modifier/isPublic (.getModifiers ^java.lang.reflect.Member m)))
(defn- static? [m] (Modifier/isStatic (.getModifiers ^java.lang.reflect.Member m)))

(defn callback-method
  "The one abstract method of a java-gi callback interface, or nil."
  ^Method [^Class c]
  (when (and (.isInterface c)
             ;; java-gi's callbacks turn into a C function: GObject
             ;; interfaces with one abstract method (GActionGroup) do not
             (some #(= "toCallback" (.getName ^Method %)) (.getMethods c)))
    (let [abstract (filter #(Modifier/isAbstract (.getModifiers ^Method %)) (.getMethods c))]
      (when (= 1 (count abstract)) (first abstract)))))

(defn- bindable-class? [^Class c]
  (and (Modifier/isPublic (.getModifiers c))
       (not (.isEnum c))
       (not (.isAnnotation c))
       (not (callback-method c))
       (not (#{"Init" "Constants" "Functions"} (.getSimpleName c)))))

;; ---------------------------------------------------------------------------
;; GIR: parameter names and C names

(defn- gir-file [gir] (io/file "/usr/share/gir-1.0" (str gir ".gir")))

(defn- gir-index
  "{[TypeName javaName] {:c-name .. :params [names]}} for one GIR file."
  [gir]
  (let [f (gir-file gir)]
    (when (.exists f)
      (let [root (xml/parse f)
            ns-el (first (filter #(= :namespace (:tag %)) (:content root)))]
        (into {}
              (for [t (cons {:attrs {:name "functions"} :content (:content ns-el)}
                            (:content ns-el))
                    :when (or (nil? (:tag t)) (#{:class :interface :record} (:tag t)))
                    m (:content t)
                    :when (#{:method :constructor :function} (:tag m))
                    :let [n     (get-in m [:attrs :name])
                          jname (cond
                                  (and (= :constructor (:tag m)) (= n "new")) "<init>"
                                  (and (= :constructor (:tag m)) (str/starts-with? n "new_"))
                                  (snake->camel (subs n 4))
                                  :else (snake->camel n))
                          ps    (->> (:content m)
                                     (filter #(= :parameters (:tag %)))
                                     (mapcat :content)
                                     (filter #(= :parameter (:tag %)))
                                     (map #(get-in % [:attrs :name])))]]
                [[(get-in t [:attrs :name]) jname]
                 {:c-name (get-in m [:attrs :c:identifier]) :params (vec ps)}]))))))

;; ---------------------------------------------------------------------------
;; Methods

(def ^:private skipped
  #{"getMemoryLayout" "getType" "builder" "toCallback" "upcall" "equals" "hashCode"
    "toString" "cast" "readGClass" "writeGClass" "getPrivate" "callParent"})

(defn- memory? [^Class c]
  (or (= c java.lang.foreign.MemorySegment) (= c java.lang.foreign.Arena)
      (= c java.lang.foreign.MemoryLayout)))

(defn- usable? [m]
  (and (public? m)
       (not (and (instance? Method m) (or (.isSynthetic ^Method m) (.isBridge ^Method m))))
       (not (some memory? (.getParameterTypes ^java.lang.reflect.Executable m)))
       (not (and (instance? Method m) (memory? (.getReturnType ^Method m))))))

(defn- out-param? [^Class c] (= "org.javagi.base.Out" (.getName c)))

(defn- signal? [^Method m]
  (and (re-matches #"on[A-Z].*" (.getName m))
       (= "org.javagi.gobject.SignalConnection" (.getName (.getReturnType m)))
       (some-> (last (.getParameterTypes m)) callback-method)))

(defn- factory? [^Class c ^Method m]
  (and (static? m)
       (.isAssignableFrom c (.getReturnType m))
       (re-matches #"(with|from|for)[A-Z].*" (.getName m))))

(defn clj-name
  "Tapi's naming rule for one Java method."
  [^Class c ^Method m]
  (let [n     (.getName m)
        ret   (.getReturnType m)
        nargs (- (.getParameterCount m) (if (static? m) 0 0))
        out?  (some out-param? (.getParameterTypes m))
        k     (camel->kebab n)]
    (cond
      (factory? c m) (str "new-" k)
      (and (= ret Boolean/TYPE) (not out?)
           (or (re-matches #"(is|has|can)[A-Z].*" n)
               (and (str/starts-with? k "get-") (zero? nargs))))
      (str (if (str/starts-with? k "get-") (subs k 4) k) "?")
      (and (str/starts-with? k "get-") (zero? nargs) (not= ret Void/TYPE))
      (subs k 4)
      (and (= ret Void/TYPE) (not out?)) (str k "!")
      :else k)))

(defn plain-name [^Method m]
  (str (camel->kebab (.getName m))
       (when (and (= Void/TYPE (.getReturnType m))
                  (not (some out-param? (.getParameterTypes m)))) "!")))

;; ---------------------------------------------------------------------------
;; Code for one argument and one return value

(defn- cls-sym [^Class c] (.getName c))

(defn- tag [^Class c]
  (if (.isArray c) (pr-str (.getName c)) (.getName c)))

(defn- set-element [^java.lang.reflect.Type t]
  (when (and (instance? ParameterizedType t)
             (= java.util.Set (.getRawType ^ParameterizedType t)))
    (let [a (first (.getActualTypeArguments ^ParameterizedType t))]
      (when (and (class? a) (.isEnum ^Class a)) a))))

(declare callback-form distinct-names)

(defn- arg-form
  "The expression passing local `sym` as a parameter of type `c`."
  [sym ^Class c gtype]
  (cond
    (= c Integer/TYPE)   (format "(int %s)" sym)
    (= c Long/TYPE)      (format "(long %s)" sym)
    (= c Short/TYPE)     (format "(short %s)" sym)
    (= c Byte/TYPE)      (format "(byte %s)" sym)
    (= c Double/TYPE)    (format "(double %s)" sym)
    (= c Float/TYPE)     (format "(float %s)" sym)
    (= c Character/TYPE) (format "(char %s)" sym)
    (= c Boolean/TYPE)   (format "(boolean %s)" sym)
    (.isEnum c)          (format "^%s (cv/enum %s %s)" (tag c) (cls-sym c) sym)
    (set-element gtype)  (format "(cv/flags %s %s)" (cls-sym (set-element gtype)) sym)
    (and (.isArray c) (not (.isPrimitive (.getComponentType c))))
    (format "^%s (cv/array %s %s)" (tag c) (cls-sym (.getComponentType c)) sym)
    (= c String)         (format "(cv/kw-or-name %s)" sym)
    (callback-method c)  (callback-form sym c nil)
    :else                (format "^%s %s" (tag c) sym)))

(defn- converts? [^Class c]
  (or (.isEnum c) (= c java.util.Set) (.isArray c)))

(defn- ret-form [^Class c call]
  (if (converts? c) (format "(cv/->clj %s)" call) call))

(defn- handler-ret
  "The Clojure handler's result as the callback's Java return type."
  [^Class c call]
  (cond
    (= c Void/TYPE)    call
    (= c Boolean/TYPE) (format "(boolean %s)" call)
    (= c Integer/TYPE) (format "(int %s)" call)
    (= c Long/TYPE)    (format "(long %s)" call)
    (= c Double/TYPE)  (format "(double %s)" call)
    (.isEnum c)        (format "(cv/enum %s %s)" (cls-sym c) call)
    :else              call))

(defn callback-form
  "A Clojure fn in local `sym` as java-gi callback interface `c`. With
  `self`, the fn gets the emitting object first, as Tapi's handlers do."
  [sym ^Class c self]
  (let [m    (callback-method c)
        ps   (map #(symbol (str "p" %)) (range (.getParameterCount m)))
        args (map (fn [p ^Class t] (if (converts? t) (format "(cv/->clj %s)" p) (str p)))
                  ps (.getParameterTypes m))
        rt   (.getReturnType m)
        ;; java-gi drops a callback's exception without a word: report it,
        ;; and give C a harmless value, as Tapi on Jolt does
        dflt (cond (= rt Boolean/TYPE) "false"
                   (#{Integer/TYPE Long/TYPE Short/TYPE Byte/TYPE} rt) "0"
                   (#{Double/TYPE Float/TYPE} rt) "0.0"
                   :else "nil")
        call (format "(try (%s %s) (catch Throwable e (cv/report! %s e) %s))"
                     sym (str/join " " (cond->> args self (cons self)))
                     (pr-str (.getName c)) dflt)]
    (format "(when %s (reify %s (%s [_ %s] %s)))"
            sym (cls-sym c) (.getName m) (str/join " " ps)
            (handler-ret rt call))))

;; ---------------------------------------------------------------------------
;; One function

(defn- munge-param [s]
  (let [s (if (= s "...") "more" (str/replace s "_" "-"))]
    (if (#{"fn" "def" "let" "do" "if" "new" "ns" "str" "name" "type" "class" "val" "key"
           "count" "list" "map" "set" "vector" "keyword" "symbol" "format" "char"
           "int" "long" "double" "float" "boolean" "byte" "short" "object"} s)
      (str s "*") s)))

(defn- param-names [gir n]
  (let [named (map munge-param (:params gir))]
    (if (= n (count named))
      (vec (distinct-names named))
      (mapv #(str "arg" %) (range n)))))

(defn- distinct-names [xs]
  (map-indexed (fn [i x] (if (some #{x} (take i xs)) (str x i) x)) xs))

(defn- arity-form
  "[params] body for one Java overload."
  [^Class c m gir]
  (let [ctor?  (instance? Constructor m)
        st?    (or ctor? (static? m))
        types  (.getParameterTypes ^java.lang.reflect.Executable m)
        gtypes (.getGenericParameterTypes ^java.lang.reflect.Executable m)
        names  (param-names gir (count types))
        args   (map arg-form names types gtypes)
        params (cond->> names (not st?) (cons "self"))
        call   (cond
                 ctor? (format "(%s. %s)" (cls-sym c) (str/join " " args))
                 st?   (format "(%s/%s %s)" (cls-sym c) (.getName ^Method m) (str/join " " args))
                 :else (format "(.%s ^%s self %s)" (.getName ^Method m) (cls-sym c)
                               (str/join " " args)))]
    (format "([%s]\n   %s)" (str/join " " params)
            (if ctor? call (ret-form (.getReturnType ^Method m) call)))))

(defn- prefer
  "Of the overloads with one arity, the one Tapi binds: Set over varargs
  arrays of flags, anything over varargs."
  [ms]
  (first (sort-by (fn [m] [(if (.isVarArgs ^java.lang.reflect.Executable m) 1 0)
                           (count (filter #(.isArray ^Class %)
                                          (.getParameterTypes ^java.lang.reflect.Executable m)))])
                  ms)))

(defn- arity [m]
  (+ (.getParameterCount ^java.lang.reflect.Executable m)
     (if (or (instance? Constructor m) (static? m)) 0 1)))

(defn- defn-form [^Class c clj-name ms gir-of]
  (let [chosen (map prefer (vals (group-by arity ms)))
        sorted (sort-by arity chosen)
        g      (gir-of (first sorted))
        doc    (str (or (:c-name g) "") "\n\n  "
                    (str/join "\n  " (map #(str/replace (str %) #"org\.gnome\.|java\.lang\." "")
                                          sorted)))]
    (format "(defn %s\n  %s\n  %s)" clj-name (pr-str doc)
            (str/join "\n  " (map #(arity-form c % (gir-of %)) sorted)))))

(defn- signal-form [^Class c ^Method m]
  (let [cb     (last (.getParameterTypes m))
        extra  (map #(str "detail" %) (range (dec (.getParameterCount m))))
        sname  (camel->kebab (subs (.getName m) 2))]
    (format "(defn connect-%s!\n  %s\n  [self %s]\n  (.%s ^%s self %s %s))"
            sname
            (pr-str (str "The \"" sname "\" signal. `f` gets the emitting object first, then the signal's arguments."))
            (str/join " " (concat extra ["f"]))
            (.getName m) (cls-sym c)
            (str/join " " (map #(format "(cv/kw-or-name %s)" %) extra))
            (callback-form "f" cb "self"))))

;; ---------------------------------------------------------------------------
;; One namespace

(def ^:private core-names
  (into #{} (map name) (keys (ns-publics 'clojure.core))))

(defn class-source [prefix ^Class c gir]
  (let [ns-name  (class-ns prefix c)
        gir-name (gir-type-name c)
        gir-of   (fn [m] (get gir [gir-name (if (instance? Constructor m) "<init>" (.getName ^Method m))]))
        methods  (filter usable? (.getDeclaredMethods c))
        signals  (filter signal? methods)
        plain    (remove #(or (signal? %) (skipped (.getName ^Method %))) methods)
        ctors    (when-not (.isInterface c)
                   (filter #(and (usable? %)
                                 (not (and (.isVarArgs ^Constructor %)
                                           (= Object (.getComponentType
                                                      ^Class (last (.getParameterTypes ^Constructor %)))))))
                           (.getDeclaredConstructors c)))
        ;; Tapi's clash rule: two Java names wanting one Clojure name both
        ;; fall back to the plain kebab name.
        wanted   (group-by #(.getName ^Method %) plain)
        by-clj   (group-by (fn [[jn ms]] (clj-name c (first ms))) wanted)
        named    (into {}
                       (for [[clj entries] by-clj
                             [jn ms] entries]
                         [(if (> (count entries) 1) (plain-name (first ms)) clj) ms]))
        named    (cond-> named (seq ctors) (assoc "new" ctors))
        sig-names (map #(str "connect-" (camel->kebab (subs (.getName ^Method %) 2)) "!") signals)
        gtype?   (some #(and (= "getType" (.getName ^Method %)) (static? %)
                             (zero? (.getParameterCount ^Method %)))
                       methods)
        all      (concat (keys named) sig-names (when gtype? ["gtype"]))
        exclude  (sort (filter core-names all))]
    (str ";; GENERATED by Qetra's dev/generate.clj from java-gi " (.getName c) ". Do not edit.\n\n"
         "(ns " ns-name "\n  " (pr-str (str (.getName c) " through java-gi."))
         "\n  (:refer-clojure :exclude [" (str/join " " exclude) "])"
         "\n  (:require [qetra.convert :as cv]))\n\n"
         "(set! *warn-on-reflection* true)\n\n"
         (when gtype?
           (format "(defn gtype \"The GType of %s.\" [] (%s/getType))\n\n" (.getSimpleName c) (cls-sym c)))
         (str/join "\n\n" (for [[n ms] (sort-by key named)]
                            (defn-form c n ms gir-of)))
         "\n\n"
         (str/join "\n\n" (map #(signal-form c %) (sort-by #(.getName ^Method %) signals)))
         "\n")))

(defn- ns->path [ns-name]
  (str out-dir "/" (-> ns-name (str/replace "-" "_") (str/replace "." "/")) ".clj"))

(defn -main [& _]
  (let [t0 (System/nanoTime)
        n  (atom 0)]
    (doseq [[pkg prefix gir-name probe] packages
            :let [gir (gir-index gir-name)]
            ^Class c (package-classes pkg probe)
            :when (bindable-class? c)]
      (let [path (ns->path (class-ns prefix c))]
        (io/make-parents path)
        (spit path (class-source prefix c gir))
        (swap! n inc)))
    (println "wrote" @n "namespaces in" (quot (- (System/nanoTime) t0) 1000000) "ms")))
