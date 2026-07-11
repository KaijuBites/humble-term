(ns keyprobe
  "Standalone key-delivery probe. Opens a HumbleUI window and logs every
  :key / :text-input event (especially Alt+<letter>) to stdout and to
  key-probe.edn, so meta-key handling can be confirmed on a real display
  instead of guessed.

  Run from source:  clojure -M:probe
  Build a jar:      clojure -T:build probe     (-> target/keyprobe.jar)
  Run the jar:      java -jar target/keyprobe.jar    (needs a display + JRE)"
  (:gen-class)
  (:require
   [io.github.humbleui.ui :as ui])
  (:import
   [io.github.humbleui.skija Canvas Paint]
   [io.github.humbleui.types Rect]))

(def ^:private log-file "key-probe.edn")

(defn- log! [ev]
  (let [rec (select-keys ev [:event :key :modifiers :text :pressed?])]
    (println "EVENT" (pr-str rec))
    (spit log-file (str (pr-str rec) "\n") :append true)))

(defn- root []
  [ui/focusable {}
   [ui/canvas
    {:on-paint (fn [_ctx ^Canvas canvas size]
                 (.drawRect canvas (Rect/makeXYWH 0 0 (:x size) (:y size))
                            (doto (Paint.) (.setColor (unchecked-int 0xff202830)))))
     :on-event (fn [_ctx ev]
                 (when (#{:key :text-input} (:event ev)) (log! ev))
                 false)}]])

(def ^:private *app (atom root))

(defn -main [& _]
  (spit log-file "")                          ; truncate any previous run
  (println "\n=== humble-term key-probe ===")
  (println "1. CLICK the window to focus it.")
  (println "2. Press each of these, one at a time:")
  (println "     b            (plain letter — baseline)")
  (println "     Alt+b        (readline meta — THE key question)")
  (println "     Alt+f")
  (println "     Alt+Shift+B")
  (println "     Ctrl+b")
  (println "     Ctrl+Left / Alt+Left")
  (println "3. CLOSE the window when done. Events are also in ./key-probe.edn\n")
  (ui/start-app!
   (ui/window {:title "humble-term key-probe — click me, then press keys"
               :width 700 :height 200}
              *app)))
