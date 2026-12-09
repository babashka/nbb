(ns nbb.impl.nrepl-server
  "Original implementation taken from https://github.com/viesti/nrepl-cljs-sci."
  (:require
   ["node:async_hooks" :refer [AsyncLocalStorage]]
   ["node:fs" :as fs]
   ["node:net" :as node-net]
   ["node:path" :as path]
   ["node:process" :as process]
   [clojure.pprint :as pp]
   [clojure.string :as str]
   [goog.string :as gstring]
   [goog.string.format]
   [nbb.api :as api]
   [nbb.classpath :as cp]
   [nbb.core :as nbb]
   [nbb.impl.bencode :refer [decode-all encode]]
   [nbb.impl.repl-utils :as utils :refer [the-sci-ns]]
   [sci.core :as sci]
   [sci.ctx-store :as store]
   [sci.impl.io :as sio]
   [sci.impl.vars :as vars]))

(defn debug [& strs]
  (when (:debug @nbb/opts)
    (.debug js/console (str/join " " strs))))

(defn warn [& strs]
  (.warn js/console (str/join " " strs)))

(defn info [& strs]
  (.info js/console (str/join " " strs)))

(defn response-for-mw [handler]
  (fn [{:keys [id session] :as request} response]
    (let [response (cond-> (assoc response
                                  "id" id)
                     session (assoc "session" session))]
      (handler request response))))

(defn coerce-request-mw [handler]
  (fn [request send-fn]
    (handler (update request :op keyword) send-fn)))

(defn log-request-mw [handler]
  (fn [request send-fn]
    (debug "request" request)
    (handler request send-fn)))

(defn log-response-mw [handler]
  (fn [request response]
    (debug "response" response)
    (handler request response)))

(defn eval-ctx-mw [handler _]
  (fn [request send-fn]
    (handler request
             send-fn)))

(declare ops)

(defn version-string->data [v]
  (assoc (zipmap ["major" "minor" "incremental"]
                 (js->clj (.split v ".")))
         "version-string" v))

(defn handle-describe [request send-fn]
  (send-fn request
           {"versions" {"nbb-nrepl" (version-string->data "TODO")
                        "node" (version-string->data process/version)}
            "aux" {}
            "ops" (zipmap (map name (keys ops)) (repeat {}))
            "status" ["done"]}))

(def ^:private sessions (atom {}))

(defn- session [request]
  (get @sessions (:session request)))

(defn- update-session! [request f & args]
  (swap! sessions update (:session request) #(apply f % args)))

(def ^:private session-print-vars
  [sci/print-length sci/print-level sci/print-meta sci/print-namespace-maps])

(defn- print-bindings []
  (into {} (map (fn [v] [v @v])) session-print-vars))

(defn- pprint-value [options value]
  (let [option (fn [k default] (if (contains? options k) (get options k) default))]
    (binding [*print-length* (option :length @sci/print-length)
              *print-level* (option :level @sci/print-level)
              *print-namespace-maps* @sci/print-namespace-maps
              pp/*print-right-margin* (option :right-margin pp/*print-right-margin*)]
      (with-out-str (pp/write value)))))

(def ^:private pr-option-vars
  {:print-length sci/print-length
   :print-level sci/print-level
   :print-meta sci/print-meta
   :print-namespace-maps sci/print-namespace-maps
   :print-readably sci/print-readably
   :print-dup sci/print-dup})

(defn- pr-value [options value]
  (sci/with-bindings (into {}
                           (keep (fn [[k v]]
                                   (when-let [var (pr-option-vars k)]
                                     [var v])))
                           options)
    (sio/pr-str value)))

(def ^:private printers
  {"cider.nrepl.pprint/pprint" pprint-value
   "cider.nrepl.pprint/clojure-pprint" pprint-value
   "nrepl.util.print/pprint" pprint-value
   "nrepl.util.print/pr" pr-value})

(defn format-value [printer options value]
  (if-let [print-value (printers printer)]
    (print-value options value)
    (sio/pr-str value)))

(defn- check-printer [request send-fn]
  (let [printer (:nrepl.middleware.print/print request)]
    (when (and printer (not (printers printer)))
      (send-fn request {"nrepl.middleware.print/error" (str "Couldn't resolve var " printer)
                        "status" ["nrepl.middleware.print/error"]}))))

(defn send-value [request send-fn v]
  (let [[v opts] v
        sci-ns (:ns opts)]
    (sci/set! sci/*3 @sci/*2)
    (sci/set! sci/*2 @sci/*1)
    (sci/set! sci/*1 v)
    (update-session! request
                     #(cond-> (assoc % :*1 v :*2 @sci/*2 :*3 @sci/*3)
                        (not (:ns request)) (assoc :ns sci-ns)))
    (if (nbb/thenable? v)
      (.then v (fn [resolved]
                 (send-fn request {"value" (str "#<Promise " (sio/pr-str resolved) ">")
                                   "ns" (str sci-ns)})))
      (let [v (format-value (:nrepl.middleware.print/print request)
                            (:nrepl.middleware.print/options request)
                            v)]
        (send-fn request {"value" v
                          "ns" (str sci-ns)})))))

(defn- ex-class [e]
  (str "class " (if (instance? ExceptionInfo e)
                  "cljs.core.ExceptionInfo"
                  (or (some-> e .-constructor .-name) "nil"))))

(defn- sci-error? [e]
  (isa? (:type (ex-data e)) :sci/error))

(defn handle-error [send-fn request ns e]
  (sci/set! sci/*e e)
  (update-session! request assoc :*e e)
  (let [data (ex-data e)
        causes (take-while some? (iterate ex-cause e))
        root (last causes)
        thrown (or (first (remove sci-error? causes)) root)]
    (when-let [message (or (:message data) (some-> e .-message))]
      (send-fn request {"err" (str message "\n")}))
    (send-fn request {"ex" (ex-class thrown)
                      "root-ex" (ex-class root)
                      "ns" (str ns)
                      "status" ["eval-error"]})))

;; async code started by an eval inherits the store, code that runs outside of
;; an eval has none
(def eval-storage (AsyncLocalStorage.))

(deftype ^:private AsyncFrame [fallback ^:mutable last-store]
  IDeref
  (-deref [_]
    (let [store (.getStore eval-storage)]
      ;; jitted call sites cache var derefs on the epoch
      (when-not (identical? store last-store)
        (set! last-store store)
        (vars/bump-var-epoch!))
      (if store
        (.-frame ^js store)
        @fallback)))
  IVolatile
  (-vreset! [_ frame]
    (if-let [store (.getStore eval-storage)]
      (set! (.-frame ^js store) frame)
      (vreset! fallback frame))))

(def ^:private async-frames-installed? (atom false))

(defn install-async-frames!
  "Keeps the binding frame of each eval in its async context.
  Does nothing when called again."
  []
  (when (compare-and-set! async-frames-installed? false true)
    (set! vars/dvals (AsyncFrame. vars/dvals nil))))

(def ^:private print-fn-installed? (atom false))

(defn install-print-fn!
  "Sets the root binding of `*print-fn*`. Output of an eval is sent to the
  client that started it, other output goes to the console. Does nothing when
  called again."
  []
  (when (compare-and-set! print-fn-installed? false true)
    (let [console-print-fn @sci/print-fn]
      (sci/alter-var-root sci/print-fn
                          (constantly
                           (fn [s]
                             (if-let [store (.getStore eval-storage)]
                               ((.-sendFn ^js store) (.-request ^js store) {"out" s})
                               (console-print-fn s))))))))

(defn do-handle-eval [{:keys [eval-ns code file
                              _load-file? _line] :as request} send-fn]
  (check-printer request send-fn)
  (let [rdr (sci/reader code)
        current-ns (volatile! eval-ns)
        on-error (fn [e]
                   (when-not (:ns request)
                     (update-session! request assoc :ns @current-ns))
                   (handle-error send-fn request @current-ns e))
        loop-fn (fn loop-fn []
                  (try (let [ns @current-ns
                             next-val (nbb/read-next rdr {:ns ns
                                                          :file file
                                                          :wrap vector})]
                         (cond
                           (= :sci.core/eof next-val)
                           (js/Promise.resolve nil)
                           (instance? js/Promise next-val)
                           next-val
                           :else
                           (-> (nbb/eval-next* next-val {:ns ns
                                                         :file file
                                                         :wrap vector
                                                         :current-ns current-ns})
                               (.then (fn [v]
                                        (vreset! current-ns (:ns (second v)))
                                        (send-value request send-fn v)))
                               (.then (fn [_] (loop-fn))
                                      (fn [e]
                                        (on-error e)
                                        (loop-fn))))))
                       (catch :default e
                         (on-error e)
                         (loop-fn))))]
    (.run eval-storage #js {:request request
                            :sendFn send-fn
                            :frame (vars/get-thread-binding-frame)}
          (fn []
            (let [{:keys [*1 *2 *3 *e] :as state} (session request)]
              (vars/push-thread-bindings (merge (print-bindings)
                                                (:print-bindings state)
                                                {sci/ns eval-ns
                                                 sci/file file
                                                 sci/print-newline true
                                                 sci/*1 *1
                                                 sci/*2 *2
                                                 sci/*3 *3
                                                 sci/*e *e})))
            (-> (loop-fn)
                (.catch #(handle-error send-fn request @current-ns %))
                (.finally (fn []
                            ;; of two overlapping evals in a session, the last to finish wins
                            (update-session! request assoc :print-bindings (print-bindings))
                            (send-fn request {"ns" (str @current-ns)
                                              "status" ["done"]}))))))))

(defn handle-eval [{:keys [ns] :as request} send-fn]
  (if-let [eval-ns (if ns
                     (the-sci-ns (store/get-ctx) (symbol ns))
                     (or (:ns (session request)) @sci/ns))]
    (do-handle-eval (assoc request :eval-ns eval-ns) send-fn)
    (send-fn request {"ns" ns
                      "status" ["error" "namespace-not-found" "done"]})))

(defn handle-clone [request send-fn]
  (let [id (str (random-uuid))]
    (swap! sessions assoc id (when (:session request) (session request)))
    (send-fn request {"new-session" id
                      "status" ["done"]})))

(defn handle-close [request send-fn]
  (swap! sessions dissoc (:session request))
  (send-fn request {"status" ["done" "session-closed"]}))

(defn
  handle-classpath [request send-fn]
  (send-fn
   request
   {"status" ["done"]
    "classpath"
    (cp/split-classpath (cp/get-classpath))}))

(defn
  handle-macroexpand
  [{:keys [code expander] :as request} send-fn]
  (try
    (handle-eval
     (assoc
      request
      :code
      (str "(" (case expander
                 (nil "macroexpand") "clojure.core/macroexpand"
                 "macroexpand-1" "clojure.core/macroexpand-1"
                 "macroexpand-all" "clojure.walk/macroexpand-all"
                 expander)
           " (quote " code "\n))"))
     (fn
       [request response]
       (send-fn
        request
        (if-let [value (response "value")]
          (assoc response "expansion" value)
          response))))
    (catch js/Error e
      (send-fn request {"ex" (str e)
                        "ns" (str @sci/ns)
                        "status" ["done"]}))))

;; compare [[babashka.nrepl.impl.server]]

(defn forms-join [forms]
  (->> (map pr-str forms)
       (str/join \newline)))

(defn handle-lookup [{:keys [ns] :as request} send-fn]
  (let [mapping-type (-> request :op)]
    (try
      (let [ns-str (:ns request)
            sym-str (or (:sym request) (:symbol request))
            sci-ns
            (or (when ns
                  (the-sci-ns (store/get-ctx) (symbol ns)))
                (:ns (session request))
                @sci/ns)]
        (sci/binding [sci/ns sci-ns]
          (let [m (sci/eval-string* (store/get-ctx) (gstring/format "
(let [ns '%s
      full-sym '%s]
  (when-let [v (ns-resolve ns full-sym)]
    (let [m (meta v)]
      (assoc m :arglists (:arglists m)
       :doc (:doc m)
       :name (:name m)
       :ns (some-> m :ns ns-name)
       :val @v))))" ns-str sym-str))
                doc (:doc m)
                file (:file m)
                line (:line m)
                reply (case (when m mapping-type)
                        nil {"status" ["done" (if (= :eldoc mapping-type)
                                                "no-eldoc"
                                                "no-info")]}
                        :eldoc (cond->
                                {"ns" (:ns m)
                                 "name" (:name m)
                                 "eldoc" (mapv #(mapv str %) (:arglists m))
                                 "type" (cond
                                          (ifn? (:val m)) "function"
                                          :else "variable")
                                 "status" ["done"]}
                                 doc (assoc "docstring" doc))
                        (:info :lookup) (cond->
                                         {"ns" (:ns m)
                                          "name" (:name m)
                                          "arglists-str" (forms-join (:arglists m))
                                          "status" ["done"]}
                                          doc (assoc "doc" doc)
                                          file (assoc "file" file)
                                          line (assoc "line" line)))]
            (send-fn request reply))))
      (catch js/Error e
        (let [status (cond->
                      #{"done"}
                       (= mapping-type :eldoc)
                       (conj "no-eldoc"))]
          (send-fn
           request
           {"status" status "ex" (str e)}))))))

(defn handle-load-file [{:keys [file file-path file-name] :as request} send-fn]
  (do-handle-eval (-> request
                      (dissoc :ns)
                      (assoc :code file
                             :file (or file-path file-name)
                             :load-file? true
                             :eval-ns (or (:ns (session request)) @sci/ns)))
                  send-fn))

;;;; Completions, based on babashka.nrepl

(defn handle-complete [request send-fn]
  (send-fn request (utils/handle-complete* request)))

;;;; End completions

(def ops
  "Operations supported by the nrepl server"
  {:eval handle-eval
   :describe handle-describe
   :info handle-lookup
   :lookup handle-lookup
   :eldoc handle-lookup
   :clone handle-clone
   :close handle-close
   :macroexpand handle-macroexpand
   :classpath handle-classpath
   :load-file handle-load-file
   :complete handle-complete
   :completions handle-complete})

(defn handle-request [{:keys [op] :as request} send-fn]
  (if-let [op-fn (get ops op)]
    (op-fn request send-fn)
    (do
      (warn "Unhandled operation" op)
      (send-fn request {"status" ["error" "unknown-op" "done"]}))))

(defn make-request-handler [opts]
  (-> handle-request
      coerce-request-mw
      (eval-ctx-mw opts)
      log-request-mw))

(defn make-send-fn [socket]
  (fn [_request response]
    (when (.-writable ^node-net/Socket socket)
      (.write socket (encode response)))))

(defn make-reponse-handler [socket]
  (-> (make-send-fn socket)
      log-response-mw
      response-for-mw))

(defn on-connect [opts socket]
  (debug "Connection accepted")
  (.setNoDelay ^node-net/Socket socket true)
  (let [handler (make-request-handler opts)
        response-handler (make-reponse-handler socket)
        pending (atom nil)]
    (.on ^node-net/Socket socket "data"
         (fn [data]
           (let [data (if-let [p @pending]
                        (let [buf (js/Buffer.concat #js [p data])]
                          (reset! pending nil)
                          buf)
                        data)
                 [requests unprocessed] (decode-all data :keywordize-keys true)]
             (when (not (str/blank? unprocessed))
               (reset! pending unprocessed))
             (doseq [request requests]
               (handler request response-handler))))))
  (.on ^node-net/Socket socket "error"
       (fn [e]
         (debug "Connection error:" (.-message e))))
  (.on ^node-net/Socket socket "close"
       (fn [had-error?]
         (if had-error?
           (debug "Connection lost")
           (debug "Connection closed")))))

(def !server (atom nil))

(defn start-server!
  "Start nRepl server. Accepts options either as JS object or Clojure map."
  [opts]
  (-> (js/Promise.resolve (api/initialize (path/resolve "script.cljs") nil))
      (.then
       (fn []
         (let [eval-require (fn
                              [ns-form]
                              (nbb/eval-require
                               (list
                                'quote
                                (list 'quote ns-form))))
               [ns1 ns2] nbb/repl-requires]
           (->
            (eval-require ns1)
            (.then (fn [] (eval-require ns2)))))))
      (.then
       (fn []
         (let [opts (merge @nbb/opts opts)
               port (or (:port opts)
                        0)
               host (or (:host opts)
                        "127.0.0.1" ;; default
                        )
               _log_level (or (if (object? opts)
                                (.-log_level ^Object opts)
                                (:log_level opts))
                              "info")
               server (node-net/createServer
                       (partial on-connect {}))]
           ;; Expose "app" key under js/app in the repl
           (.listen server
                    port
                    host
                    (fn []
                      (let [addr (-> server (.address))
                            port (-> addr .-port)
                            host (-> addr .-address)]
                        (println (str "nREPL server started on port " port " on host " host " - nrepl://" host ":" port))
                        ;; `println` does not normally emit a final
                        ;; newline in cljs because it is redirected to
                        ;; the `js/console` which explicitly adds
                        ;; it. This behavior is controlled by the
                        ;; dynamic variable
                        ;; `cljs.core/*print-newline*` which
                        ;; `sci/print-newline` is set to.
                        ;;
                        ;; When sending output to an nREPL client, the
                        ;; `do-handle-eval` bindings set the
                        ;; corresponding var to true, so that a final
                        ;; newline is sent to the client. However, if
                        ;; the client does a `println` in an async
                        ;; call such as `js/setTimeout`, the old
                        ;; binding is used and no newline is sent to
                        ;; the client.
                        ;;
                        ;; As a workaround, the dynamic root binding
                        ;; is changed so that when the nREPL is up, a
                        ;; final newline is always sent with
                        ;; `println`.
                        (sci/alter-var-root sci/print-newline (constantly true))
                        (install-print-fn!)
                        (install-async-frames!)
                        (try
                          (.writeFileSync fs ".nrepl-port" (str port))
                          (catch :default e
                            (warn "Could not write .nrepl-port" e))))))
           (reset! !server server))))
      #_(let [onExit (js/require "signal-exit")]
          (onExit (fn [_code _signal]
                    (debug "Process exit, removing .nrepl-port")
                    (fs/unlinkSync ".nrepl-port"))))))

(defn stop-server!
  ([] (stop-server! @!server))
  ([server]
   (.close server
           (fn []
             ;; restore dynamic vars assumed root values changed
             ;; by server.
             (sci/alter-var-root sci/print-fn (constantly cljs.core/*print-fn*))
             (sci/alter-var-root sci/print-newline (constantly cljs.core/*print-newline*))
             (when (fs/existsSync ".nrepl-port")
               (fs/unlinkSync ".nrepl-port"))))))

(def nns (sci/create-ns 'nbb.nrepl-server nil))

(def nrepl-server-namespace {'start-server! (sci/copy-var start-server! nns)
                             'stop-server! (sci/copy-var stop-server! nns)})

(defn
  init
  []
  (nbb/register-plugin!
   ::nrepl-server
   {:namespaces {'nbb.nrepl-server nrepl-server-namespace}}))
