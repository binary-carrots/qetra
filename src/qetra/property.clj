(ns qetra.property
  "prop/get and prop/set! on any GObject, as in Tapi on Jolt: names are
  keywords, enums keywords (their GLib nicks), flags sets of keywords.

  java-gi's own GObject.getProperty knows an enum only once its Java class
  has loaded (an unloaded one throws \"Unsupported enum type\"), so enums
  and flags go through a GValue and GLib's own enum and flags classes here."
  (:refer-clojure :exclude [get set!])
  (:require [qetra.convert :as cv])
  (:import [org.gnome.gobject GObject GObjects Value EnumClass FlagsClass EnumValue
            FlagsValue TypeClass]
           [org.gnome.glib Type]
           [org.javagi.gobject ValueUtil]))

(def ^:private g-type-enum  (* 12 4))
(def ^:private g-type-flags (* 13 4))

(defn- fundamental ^long [^Type t]
  (.getValue (GObjects/typeFundamental t)))

(defn- class-segment [^Type t]
  ;; Kept for the life of the program, as GLib keeps enum classes.
  (.handle (TypeClass/ref t)))

(def ^:private nicks
  "GType value -> {:by-nick {kw int} :by-value {int kw}}."
  (memoize
   (fn [^long _ ^Type t]
     (let [pairs (if (= g-type-enum (fundamental t))
                   (map (fn [^EnumValue v] [(keyword (.readValueNick v)) (.readValue v)])
                        (.readValues (EnumClass. (class-segment t))))
                   (map (fn [^FlagsValue v] [(keyword (.readValueNick v)) (.readValue v)])
                        (.readValues (FlagsClass. (class-segment t)))))]
       {:by-nick (into {} pairs) :by-value (into {} (map (fn [[k v]] [v k])) pairs)}))))

(defn- nick-table [^Type t] (nicks (.getValue t) t))

(defn- nick->int [^Type t k]
  (or (get-in (nick-table t) [:by-nick k])
      (throw (ex-info (str "No value " k " in " (GObjects/typeName t)
                           "; one of " (sort (keys (:by-nick (nick-table t)))))
                      {:type (GObjects/typeName t) :value k}))))

(defn- property-value
  "A fresh GValue holding property `n` of `obj`: GLib (2.60 and later)
  sets its type from the property's."
  ^Value [^GObject obj ^String n]
  (let [v (Value.)]
    (.getProperty obj n v)
    v))

(defn get
  "The value of property `k` (a keyword) of `obj`."
  [^GObject obj k]
  (let [v (property-value obj (cv/kw-or-name k))
        t (.readGType v)]
    (try
      (condp = (fundamental t)
        g-type-enum  (get-in (nick-table t) [:by-value (.getEnum v)])
        g-type-flags (let [bits (.getFlags v)]
                       (into #{} (keep (fn [[k b]] (when (and (pos? b) (= b (bit-and bits b))) k)))
                             (:by-nick (nick-table t))))
        (cv/->clj (ValueUtil/valueToObject v)))
      (finally (.unset v)))))

(defn- set-one! [^GObject obj k x]
  (let [n (cv/kw-or-name k)
        v (property-value obj n)
        t (.readGType v)]
    (try
      (condp = (fundamental t)
        g-type-enum  (.setEnum v (int (if (keyword? x) (nick->int t x) x)))
        g-type-flags (.setFlags v (int (reduce bit-or 0 (map #(nick->int t %) x))))
        ;; java-gi converts by the Java class of the value: a Clojure long
        ;; for an int property must be an Integer first.
        (let [x (if (instance? Long x)
                  (case (GObjects/typeName t)
                    ("gint" "guint") (int x)
                    ("gfloat") (float x)
                    ("gdouble") (double x)
                    x)
                  x)]
          (when-not (ValueUtil/objectToValue x v)
            (throw (ex-info (str "Can't put " (pr-str x) " in property " k) {:property k})))))
      (.setProperty obj n v)
      (finally (.unset v)))))

(defn set!
  "Sets properties of `obj` from keyword/value pairs; returns `obj`, so it
  fits in a doto.

      (prop/set! button :halign :center :tooltip-text \"Counts\")"
  [obj & kvs]
  (doseq [[k x] (partition 2 kvs)] (set-one! obj k x))
  obj)
