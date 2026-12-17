(ns load-check
  "Compiles every generated namespace; reports failures and reflection.

      clojure -M:dev -m load-check"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- file->ns [^java.io.File f]
  (-> (.getPath f) (subs (count "generated/")) (str/replace #"\.clj$" "")
      (str/replace "/" ".") (str/replace "_" "-") symbol))

(defn -main [& _]
  (let [nss   (sort (map file->ns (filter #(.isFile ^java.io.File %) (file-seq (io/file "generated")))))
        warns (java.io.StringWriter.)
        t0    (System/nanoTime)
        fails (binding [*err* warns]
                (doall (keep (fn [n] (try (require n) nil
                                          (catch Throwable e [n (.getMessage (or (.getCause e) e))])))
                             nss)))
        ws    (filter #(str/includes? % "Reflection warning") (str/split-lines (str warns)))]
    (println (count nss) "namespaces," (count fails) "failed," (count ws) "reflection warnings,"
             (quot (- (System/nanoTime) t0) 1000000) "ms")
    (doseq [[n m] (take 15 fails)] (println " " n "-" (subs m 0 (min 200 (count m)))))
    (doseq [w (take 10 ws)] (println " " w))
    (shutdown-agents)))
