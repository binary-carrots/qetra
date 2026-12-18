(ns qetra.native
  "C calls java-gi does not hand us in a usable shape, and Clojure
  functions as C function pointers (FFM upcalls). For qetra's own
  namespaces; an app should not need it."
  (:import [java.lang.foreign Arena FunctionDescriptor Linker Linker$Option MemoryLayout
            MemoryLayout$PathElement MemorySegment SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle MethodHandles MethodType]
           [org.javagi.base Proxy]
           [org.javagi.gobject InstanceCache]
           [org.javagi.gobject.types TypeCache]))

(set! *warn-on-reflection* true)

(def ^Linker linker (Linker/nativeLinker))

(def A "a pointer" ValueLayout/ADDRESS)
(def I "a C int (or guint)" ValueLayout/JAVA_INT)
(def J "a 64-bit integer: a GType, a gsize" ValueLayout/JAVA_LONG)

(def ^:private libs
  {:gobject "libgobject-2.0.so.0"
   :glib    "libglib-2.0.so.0"
   :gio     "libgio-2.0.so.0"
   :gtk     "libgtk-4.so.1"})

(def ^:private lookups (memoize (fn [lib] (SymbolLookup/libraryLookup ^String (libs lib) (Arena/global)))))

(defn- descriptor ^FunctionDescriptor [ret args]
  (let [args (into-array MemoryLayout args)]
    (if ret
      (FunctionDescriptor/of ret args)
      (FunctionDescriptor/ofVoid args))))

(defn downcall
  "A MethodHandle calling C function `sym` of `lib` (:gobject :glib :gio
  :gtk), returning layout `ret` (nil for void) from `args` layouts."
  ^MethodHandle [lib ^String sym ret args]
  (.downcallHandle linker (.get (.find ^SymbolLookup (lookups lib) sym))
                   (descriptor ret args) (make-array Linker$Option 0)))

(defn call
  "Calls a downcall handle."
  [^MethodHandle mh & args]
  (.invokeWithArguments mh ^objects (object-array args)))

(defn report!
  "Prints what a callback from C threw: an exception must not reach C."
  [what ^Throwable e]
  (binding [*out* *err*]
    (println (str "qetra: " what " threw: " e))
    (.printStackTrace e)))

(defn upcall
  "A C function pointer, valid for the life of the program, that calls
  Clojure fn `f` with the C arguments (layouts `args`) and returns layout
  `ret` (nil for void). An exception is printed (see `report!`) and the
  call returns `on-error`, which must suit `ret`."
  (^MemorySegment [what f ret args] (upcall what f ret args nil))
  (^MemorySegment [what f ret args on-error]
   (let [fd     (descriptor ret args)
         n      (count args)
         safe   (fn [& xs] (try (apply f xs) (catch Throwable e (report! what e) on-error)))
         lookup (MethodHandles/publicLookup)
         objs   (Class/forName "[Ljava.lang.Object;")
         ;; C's arguments -> Object[] -> ISeq -> (.applyTo safe seq)
         apply  (.bindTo (.findVirtual lookup clojure.lang.IFn "applyTo"
                                       (MethodType/methodType Object clojure.lang.ISeq))
                         safe)
         to-seq (-> (.findStatic lookup clojure.lang.ArraySeq "create"
                                 (MethodType/methodType clojure.lang.ArraySeq ^Class objs))
                    (.asType (MethodType/methodType clojure.lang.ISeq ^Class objs))
                    (.asCollector ^Class objs n))
         mh     (.asType (MethodHandles/filterReturnValue to-seq apply) (.toMethodType fd))]
     (.upcallStub linker mh fd (Arena/global) (make-array Linker$Option 0)))))

(defn field-offset
  "The byte offset of `field` in struct `layout`."
  ^long [^MemoryLayout layout ^String field]
  (.byteOffset layout (into-array MemoryLayout$PathElement [(MemoryLayout$PathElement/groupElement field)])))

(defn write-pointer!
  "Writes pointer `p` at byte `offset` of the struct at `seg`."
  [^MemorySegment seg ^long offset ^MemorySegment p]
  (.set (.reinterpret seg (+ offset 8)) ValueLayout/ADDRESS offset p))

(defn read-pointer
  ^MemorySegment [^MemorySegment seg ^long offset]
  (.get (.reinterpret seg (+ offset 8)) ValueLayout/ADDRESS offset))

(defn segment
  "The C pointer of a java-gi object, or `x` if it is one already."
  ^MemorySegment [x]
  (if (instance? MemorySegment x) x (.handle ^Proxy x)))

(defn wrap
  "The java-gi object for GObject pointer `seg` (nil for NULL), of the Java
  class java-gi has for its type."
  [^MemorySegment seg]
  (when-not (or (nil? seg) (= 0 (.address seg)))
    (InstanceCache/get seg (TypeCache/getConstructor seg nil))))

(defn c-string
  "The Java String of a NUL-terminated UTF-8 C string."
  ^String [^MemorySegment p]
  (when-not (= 0 (.address p))
    (.getString (.reinterpret p Long/MAX_VALUE) 0)))
