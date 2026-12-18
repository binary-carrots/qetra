(ns qetra.convert
  "Clojure values to and from what java-gi's methods take and return.
  qetra.class, qetra.action and qetra.property call these; Tapi's rules carry over from the
  Jolt version: enums are keywords (GTK_ALIGN_CENTER -> :center), flags
  sets of keywords, string arrays vectors."
  (:require [clojure.string :as str])
  (:import [java.util Set EnumSet]))

(defn- constant->kw [^Enum e]
  (keyword (str/replace (str/lower-case (.name e)) "_" "-")))

(defn- kw->constant-name [k]
  (str/replace (str/upper-case (name k)) "-" "_"))

(def ^:private by-keyword
  "enum class -> {keyword constant}, built on first use."
  (memoize
   (fn [^Class cls]
     (into {} (map (juxt constant->kw identity)) (.getEnumConstants cls)))))

(defn enum
  "A keyword (or the Java constant itself) as a constant of enum `cls`."
  [^Class cls x]
  (cond
    (keyword? x) (or (get (by-keyword cls) x)
                     (throw (ex-info (str "No " (.getSimpleName cls) " named " x
                                          "; one of " (sort (keys (by-keyword cls))))
                                     {:enum cls :value x})))
    (instance? cls x) x
    (nil? x) nil
    :else (throw (ex-info (str "Expected a keyword for " (.getSimpleName cls) ", got " (pr-str x))
                          {:enum cls :value x}))))

(defn flags
  "A set of keywords as java-gi's Set of flags constants."
  ^Set [^Class cls xs]
  (let [s (EnumSet/noneOf cls)]
    (doseq [x xs] (.add s (enum cls x)))
    s))

(defn ->clj
  "What a java-gi method returned, as Tapi hands it back: enums as
  keywords, flags as sets of keywords, arrays as vectors."
  [x]
  (cond
    (instance? Enum x) (constant->kw x)
    (and (instance? Set x) (every? #(instance? Enum %) x)) (into #{} (map constant->kw) x)
    (and (some? x) (.isArray (class x))) (mapv ->clj x)
    :else x))

(defn array
  "A Clojure collection as a Java array of `cls`, for methods that take one."
  [^Class cls xs]
  (when (some? xs)
    (if (.isArray (class xs)) xs (into-array cls xs))))

(defn kw-or-name
  "Property and signal names are keywords in Tapi; GLib wants strings."
  ^String [x]
  (if (keyword? x) (name x) x))

(defn report!
  "Prints an exception a callback threw: java-gi would drop it silently,
  and it must not reach C."
  [what ^Throwable e]
  (binding [*out* *err*]
    (println (str "qetra: " what " threw: " e))
    (.printStackTrace e)))
