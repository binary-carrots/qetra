(ns qetra.callback
  "Callbacks that say when they throw. java-gi keeps an exception thrown in
  a callback (a signal handler, an AsyncReadyCallback, a SourceFunc) until
  Application.run returns, and then only the last one comes out: until
  then, a callback that throws looks like one that was never called.

      (.onClicked button (cb/fn [] (save!)))
      (.sendAndReadAsync session msg 0 nil
        (cb/fn [^AsyncResult r] (done (.sendAndReadFinish session r))))
      (GLib/timeoutAddSeconds 0 60 (cb/fn :or false [] (refresh!) true))

  cb/fn is fn with a try around its body: what it throws is printed on
  stderr with its stack trace, and the callback returns the value given
  with :or (nil by default). A callback that returns boolean must return
  true or false, not nil, so give one with :or."
  (:refer-clojure :exclude [fn]))

(defn report!
  "Prints what a callback threw, with its stack trace."
  [^Throwable e]
  (binding [*out* *err*]
    (println (str "qetra: a callback threw: " e))
    (.printStackTrace e)
    (flush)))

(defmacro fn
  "fn whose body's exceptions are reported (report!) rather than left to
  java-gi; then it returns `:or`'s value. Takes one arity."
  [& args]
  (let [[default args] (if (= :or (first args)) [(second args) (drop 2 args)] [nil args])
        [nm args]      (if (symbol? (first args)) [(first args) (rest args)] [nil args])
        [params & body] args]
    (when-not (vector? params)
      (throw (ex-info "qetra.callback/fn takes [params] body: one arity" {:form &form})))
    `(clojure.core/fn ~@(when nm [nm]) ~params
       (try ~@body
            (catch Throwable e#
              (report! e#)
              ~default)))))
