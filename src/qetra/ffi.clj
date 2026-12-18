(ns qetra.ffi
  "C functions of a library java-gi does not cover (no GIR file: libxml2,
  say), declared by hand over the JDK's FFM API:

      (ffi/deflib xml2 [\"libxml2.so.16\" \"libxml2.so.2\"])   ; the first found
      (ffi/defc read-xml xml2 \"xmlReaderForMemory\" [:pointer :int :string :string :int] :pointer)
      (ffi/defc free-reader xml2 \"xmlFreeTextReader\" [:pointer] :void)

  Types: :pointer (a MemorySegment; nil passes NULL), :int, :uint, :long,
  :size, :double, :boolean (a C int), :string (a Java String, passed as a
  NUL-terminated UTF-8 copy that lives for the call; returned, it is read
  and not freed: use :pointer for a string the caller must free), :void
  (returned only).

  A pointer returned is a zero-length MemorySegment; `string`, `null?` and
  `with-arena` help with the rest. The call is invokeWithArguments: fine
  for most calls, not for millions of them."
  (:import [java.lang.foreign Arena FunctionDescriptor Linker Linker$Option MemoryLayout
            MemorySegment SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle]))

(set! *warn-on-reflection* true)

(def ^:private layouts
  {:pointer ValueLayout/ADDRESS
   :string  ValueLayout/ADDRESS
   :int     ValueLayout/JAVA_INT
   :uint    ValueLayout/JAVA_INT
   :boolean ValueLayout/JAVA_INT
   :long    ValueLayout/JAVA_LONG
   :size    ValueLayout/JAVA_LONG
   :double  ValueLayout/JAVA_DOUBLE})

(defn- layout [t]
  (or (layouts t)
      (throw (ex-info (str "Not a qetra.ffi type: " t "; one of " (vec (keys layouts)) " or :void")
                      {:type :qetra/bad-ffi-type :ffi-type t}))))

(defn library
  "A SymbolLookup of the first of `sonames` that loads (several, as a
  soname changes between versions: libxml2.so.2 became .so.16)."
  ^SymbolLookup [sonames]
  (or (some (fn [^String so]
              (try (SymbolLookup/libraryLookup so (Arena/global))
                   (catch IllegalArgumentException _ nil)))
            sonames)
      (throw (ex-info (str "None of " (vec sonames) " could be loaded")
                      {:type :qetra/no-library :sonames sonames}))))

(defmacro deflib
  "Defines `name` as the library loaded from the first of `sonames` that
  loads."
  [name sonames]
  `(def ~name (delay (library ~sonames))))

(defn null? [^MemorySegment p] (or (nil? p) (zero? (.address p))))

(defn string
  "The Java String of NUL-terminated UTF-8 string `p`, nil for NULL."
  ^String [^MemorySegment p]
  (when-not (null? p) (.getString (.reinterpret p Long/MAX_VALUE) 0)))

(defmacro with-arena
  "Runs `body` with `name` bound to a confined Arena, closed after: what
  is allocated from it is freed then."
  [[name] & body]
  `(with-open [~(vary-meta name assoc :tag `Arena) (Arena/ofConfined)] ~@body))

(defn- to-c [^Arena arena t x]
  (case t
    :string  (if (nil? x) MemorySegment/NULL (.allocateFrom arena ^String x))
    :pointer (or x MemorySegment/NULL)
    :int     (unchecked-int x)
    :uint    (unchecked-int x)
    :boolean (int (if x 1 0))
    :long    (long x)
    :size    (long x)
    :double  (double x)))

(defn- from-c [t x]
  (case t
    :string  (string x)
    :boolean (not (zero? (int x)))
    :uint    (Integer/toUnsignedLong (int x))
    x))

(defn function
  "A Clojure function calling C function `sym` of `lib` (a SymbolLookup,
  or a delay of one)."
  [lib ^String sym arg-types ret-type]
  (let [handle (delay
                 (let [^SymbolLookup l (force lib)
                       args (into-array MemoryLayout (map layout arg-types))
                       fd   (if (= :void ret-type)
                              (FunctionDescriptor/ofVoid args)
                              (FunctionDescriptor/of (layout ret-type) args))]
                   (.downcallHandle (Linker/nativeLinker)
                                    (.orElseThrow (.find l sym)
                                                  #(ex-info (str "No C function " sym) {:type :qetra/no-symbol :symbol sym}))
                                    fd (make-array Linker$Option 0))))
        strings? (some #{:string} arg-types)
        n        (count arg-types)]
    (fn [& xs]
      (when-not (= n (count xs))
        (throw (ex-info (str sym " takes " n " arguments, not " (count xs)) {:type :qetra/arity})))
      (let [call (fn [arena]
                   (.invokeWithArguments ^MethodHandle @handle
                                         ^objects (object-array (map #(to-c arena %1 %2) arg-types xs))))
            r    (if strings?
                   (with-open [a (Arena/ofConfined)] (call a))
                   (call nil))]
        (when-not (= :void ret-type) (from-c ret-type r))))))

(defmacro defc
  "Defines `name` as a function calling C function `sym` of library `lib`
  (see deflib), taking `arg-types` and returning `ret-type`."
  [name lib sym arg-types ret-type]
  `(def ~(vary-meta name assoc :arglists `'(~(mapv (comp symbol clojure.core/name) arg-types)))
     (function ~lib ~sym ~arg-types ~ret-type)))
