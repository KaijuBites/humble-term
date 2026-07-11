(ns build
  "Build tasks — self-contained uberjars of the dev tools (Linux-x64 native libs;
  need a display to run):

    clojure -T:build probe          ; key-probe   -> target/keyprobe.jar
    clojure -T:build demo           ; demo term   -> target/demoterm.jar
    clojure -T:build license-check  ; fail on any GPL/AGPL or unlisted dependency"
  (:require [clojure.tools.build.api :as b]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.java.io :as io]))

(defn- basis [] (b/create-basis {:project "deps.edn" :aliases [:probe]}))

(defn clean [_] (b/delete {:path "target"}))

(defn- build-uber
  "AOT-compile `main-ns` and bundle it with its deps (HumbleUI/skija/jwm, and for
  the demo pty4j) into a runnable uberjar at `jar`. Each tool gets its own class
  dir and only its own source file, so building one never deletes the other's
  jar and neither jar carries the other tool's code."
  [main-ns jar]
  (let [class-dir (str "target/classes-" (name main-ns))]
    (b/delete {:path class-dir})
    (b/copy-dir {:src-dirs ["dev"] :target-dir class-dir
                 :include (str (name main-ns) ".clj")})
    (b/compile-clj {:basis (basis) :ns-compile [main-ns] :class-dir class-dir})
    (b/uber {:class-dir class-dir :uber-file jar :basis (basis) :main main-ns})
    (println "Wrote" jar)))

(defn probe
  "Key-probe uberjar — logs :key/:text-input events for verifying meta-key delivery."
  [_] (build-uber 'keyprobe "target/keyprobe.jar"))

(defn demo
  "Demo-terminal uberjar — the real widget running a login shell, for driving the
  rendered path (ligatures, sixel, mouse, scrollback, Alt/meta keys) on a display."
  [_] (build-uber 'demoterm "target/demoterm.jar"))

;; --- license gate ----------------------------------------------------------
;; Resolve the full runtime dependency closure and check every lib against a
;; checked-in allowlist (licenses.edn). Fails on: a GPL/AGPL license, a license
;; not on the allowlist, or a dependency missing from licenses.edn (so a new dep
;; can't slip in unreviewed). Runtime deps only — the shipped surface.

(def ^:private allowed-licenses
  #{"MIT" "Apache-2.0" "BSD-2-Clause" "BSD-3-Clause" "ISC" "Zlib"
    "EPL-1.0" "EPL-2.0"                                ; weak copyleft, dependency boundary
    "Apache-2.0 OR LGPL-2.1-or-later"})                ; JNA dual-licence, Apache elected

(defn- strong-copyleft? [^String lic]
  (let [u (str/upper-case lic)]
    (or (str/includes? u "AGPL") (str/includes? u "AFFERO")
        (and (str/includes? u "GPL")            (not (str/includes? u "LGPL")))
        (and (str/includes? u "GENERAL PUBLIC") (not (str/includes? u "LESSER"))))))

(defn license-check
  "Fail (exit 1) if any runtime dependency is GPL/AGPL, carries a license not on
  the allowlist, or is absent from licenses.edn. `:list true` prints every
  resolved lib (to seed/refresh licenses.edn)."
  [{:keys [list]}]
  (let [libs   (keys (:libs (b/create-basis {:project "deps.edn"})))
        listed (if (.exists (io/file "licenses.edn")) (edn/read-string (slurp "licenses.edn")) {})]
    (when list
      (doseq [l (sort libs)] (println l "->" (get-in listed [l :license] "??"))))
    (let [problems
          (for [lib (sort libs)
                :let [lic (get-in listed [lib :license])]
                :let [p (cond
                          (nil? lic)                        (str "UNLISTED: " lib " (add to licenses.edn with a verified license)")
                          (strong-copyleft? lic)            (str "DENIED (GPL/AGPL): " lib " -> " lic)
                          (not (allowed-licenses lic))      (str "NOT ON ALLOWLIST (review): " lib " -> " lic))]
                :when p]
            p)]
      (if (seq problems)
        (do (println "License check FAILED:") (doseq [p problems] (println " -" p))
            (System/exit 1))
        (println "License check OK —" (count libs) "runtime deps, all allow-listed, no GPL/AGPL.")))))
