(ns qetra.variant
  "GVariant values to and from Clojure, for the basic types only (what
  action parameters and states use): b s i u x t d."
  (:refer-clojure :exclude [new])
  (:import [org.gnome.glib Variant VariantType]))

(def type-keywords
  {:boolean "b" :string "s" :int "i" :uint "u" :int64 "x" :uint64 "t" :double "d"})

(defn type-string
  "A GVariant type string from a keyword of `type-keywords` or a string."
  [t]
  (cond (nil? t) nil
        (string? t) t
        :else (or (type-keywords t)
                  (throw (ex-info (str "Not a variant type: " (pr-str t)
                                       "; one of " (sort (keys type-keywords)))
                                  {:type t})))))

(defn variant-type ^VariantType [t]
  (some-> (type-string t) (VariantType.)))

(defn new
  "A GVariant of type `t` holding `x`."
  ^Variant [t x]
  (case (type-string t)
    "b" (Variant/boolean_ (boolean x))
    "s" (Variant/string ^String x)
    "i" (Variant/int32 (int x))
    "u" (Variant/uint32 (unchecked-int x))
    "x" (Variant/int64 (long x))
    "t" (Variant/uint64 (long x))
    "d" (Variant/double_ (double x))
    (throw (ex-info (str "qetra.variant on the JVM makes basic types only, not " t) {:type t}))))

(defn ->clj
  "The Clojure value of GVariant `v`."
  [^Variant v]
  (when v
    (case (.getTypeString v)
      "b" (.getBoolean v)
      "s" (.getString v nil)
      "i" (long (.getInt32 v))
      "u" (Integer/toUnsignedLong (.getUint32 v))
      "x" (.getInt64 v)
      "t" (.getUint64 v)
      "d" (.getDouble v)
      (throw (ex-info (str "qetra.variant on the JVM reads basic types only, not "
                           (.getTypeString v)) {:type (.getTypeString v)})))))
