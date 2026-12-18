(ns template-check
  "Checks :type-name, :implements and templates (:template, :children,
  :callbacks) of qetra.class, in a window that closes itself.
  clojure -M:dev -m template-check"
  (:require [qetra.callback :as cb]
            [qetra.class :as class])
  (:import [java.util EnumSet]
           [org.gnome.adw Application ApplicationWindow]
           [org.gnome.gio ApplicationFlags ListModel]
           [org.gnome.glib GLib]
           [org.gnome.gobject GObject GObjects]
           [org.gnome.gtk BuilderListItemFactory Button Label ListView NoSelection
            Widget]))

(set! *warn-on-reflection* true)

(class/defclass Item
  {:type-name  "QetraCheckItem"
   :properties {:title :string}})

(class/defclass Items
  "A list model of our own."
  {:type-name  "QetraCheckItems"
   :implements {ListModel {:get-item-type (fn [_] (class/gtype Item))
                           :get-n-items   (fn [self] (count (:items @(class/state self))))
                           :get-item      (fn [self i] (get (:items @(class/state self)) i))}}})

(def results (atom []))
(defn- check! [what ok] (swap! results conj [what (boolean ok)]))

(defn- on-clicked [^Button button self]
  (check! "a handler gets the emitter and the instance"
          (and (instance? Button button) (instance? ApplicationWindow self)))
  (swap! (class/state self) update :clicks inc))

(defn- on-swapped [self ^Button button]
  (check! "swapped: the instance first" (and (instance? ApplicationWindow self) (instance? Button button)))
  (swap! (class/state self) update :swapped inc))

(def ui
  "<interface>
    <template class=\"QetraCheckWindow\" parent=\"AdwApplicationWindow\">
      <property name=\"content\">
        <object class=\"GtkBox\">
          <property name=\"orientation\">vertical</property>
          <child><object class=\"GtkLabel\" id=\"label\"><property name=\"label\">hi</property></object></child>
          <child><object class=\"GtkButton\" id=\"button\"><signal name=\"clicked\" handler=\"on-clicked\"/></object></child>
          <child><object class=\"GtkButton\" id=\"other\"><signal name=\"clicked\" handler=\"on-swapped\" swapped=\"yes\"/></object></child>
          <child><object class=\"GtkListView\" id=\"list\"/></child>
        </object>
      </property>
    </template>
  </interface>")

(def row-ui
  "<interface>
    <template class=\"GtkListItem\">
      <property name=\"child\">
        <object class=\"GtkLabel\">
          <binding name=\"label\">
            <lookup name=\"title\" type=\"QetraCheckItem\"><lookup name=\"item\">GtkListItem</lookup></lookup>
          </binding>
        </object>
      </property>
    </template>
  </interface>")

(class/defchildren check-children
  {:label Label :button Button :other Button :list ListView})

(class/defclass CheckWindow
  {:type-name  "QetraCheckWindow"
   :parent     (ApplicationWindow/getType)
   :properties {:clicks :int :swapped :int}
   :template   ui
   :children   check-children
   :callbacks  {:on-clicked on-clicked :on-swapped on-swapped}})

(defn- run-checks [^Application app]
  (let [^ApplicationWindow w (doto ^ApplicationWindow (class/new CheckWindow) (.setApplication app))
        items  (class/new Items)
        titles ["one" "two" "three"]]
    (check! "type name" (= "QetraCheckWindow" (GObjects/typeName (class/gtype CheckWindow))))
    (check! "a list model of ours is a ListModel" (instance? ListModel items))
    (swap! (class/state items) assoc :items (mapv #(class/new Item {:title %}) titles))
    (.itemsChanged ^ListModel items 0 0 3)
    (check! "n-items" (= 3 (.getNItems ^ListModel items)))
    (check! "get-item" (= "two" (.getProperty ^GObject (.getItem ^ListModel items 1) "title")))
    (check! "item-type" (= "QetraCheckItem" (GObjects/typeName (.getItemType ^ListModel items))))
    (check! "a template child" (= "hi" (.getLabel (class/child w :label))))
    (let [list (class/child w :list)]
      (.setFactory list (BuilderListItemFactory/fromBytes nil (.getBytes ^String row-ui "UTF-8")))
      (.setModel list (NoSelection. ^ListModel items)))
    (.emitClicked (class/child w :button))
    (.emitClicked (class/child w :button))
    (.emitClicked (class/child w :other))
    (check! "clicks" (= 2 (:clicks @(class/state w))))
    (check! "swapped" (= 1 (:swapped @(class/state w))))
    ;; a callback that throws: reported, and the app goes on
    (let [after (atom nil)]
      (.onClicked (class/child w :button) (cb/fn [] (throw (ex-info "thrown on purpose by template-check" {}))))
      (.onClicked (class/child w :button) (cb/fn [] (reset! after :called)))
      (.emitClicked (class/child w :button))
      (check! "a cb/fn that throws: the next handler still runs" (= :called @after)))
    (check! "cb/fn returns :or's value when it throws"
            (false? ((cb/fn :or false [] (throw (ex-info "thrown on purpose by template-check" {}))))))
    (.present w)
    (GLib/idleAdd GLib/PRIORITY_LOW
                  (fn []
                    ;; the rows were bound through <lookup type=\"QetraCheckItem\">
                    (let [labels (loop [^Widget c (.getFirstChild (class/child w :list)) acc []]
                                   (if c
                                     (recur (.getNextSibling c)
                                            (into acc (keep (fn [^Widget x] (when (instance? Label x) (.getLabel ^Label x))))
                                                  (tree-seq some? (fn [^Widget x] (take-while some? (iterate #(.getNextSibling ^Widget %) (.getFirstChild x)))) c)))
                                     acc))]
                      (check! "rows bound by type name" (= titles labels)))
                    (.close w)
                    (.quit app)
                    false))))

(defn -main [& _]
  (let [app (Application. "org.qetra.TemplateCheck" (EnumSet/of ApplicationFlags/NON_UNIQUE))]
    (.onActivate app (fn [] (run-checks app)))
    (.run app ^String/1 (into-array String ["template-check"]))
    (doseq [[what ok] @results] (println (if ok "ok  " "FAIL") what))
    (let [failed (count (remove second @results))]
      (println (count @results) "checks," failed "failed")
      (System/exit (if (zero? failed) 0 1)))))
