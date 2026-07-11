(ns demoterm
  "A minimal standalone terminal: embeds humble-term.widget running a login
  shell, so the *rendered* widget can be driven on a real display — rendering,
  ligatures, sixel images, mouse select/scrollback, and Alt/meta keys — the whole
  path headless tests can't exercise.

  Run from source:  clojure -M:demo
  Build a jar:      clojure -T:build demo     (-> target/demoterm.jar)
  Run the jar:      java -jar target/demoterm.jar    (needs a display + JRE)"
  (:gen-class)
  (:require
   [clojure.java.io :as io]
   [io.github.humbleui.ui :as ui]
   [humble-term.widget :as term]))

(defn- ligature-font
  "A path to a ligature font, so the demo shows programming ligatures without a
  system-installed one. Reuses the Fira Code (OFL) that HumbleUI already bundles
  as a resource — extracted to a temp file, since Skija loads fonts by path. nil
  if absent (then the widget falls back to an installed ligature family)."
  []
  (when-some [res (io/resource "io/github/humbleui/fonts/FiraCode-Regular.ttf")]
    (let [tmp (doto (java.io.File/createTempFile "FiraCode" ".ttf") (.deleteOnExit))]
      (with-open [in (io/input-stream res)] (io/copy in tmp))
      (.getAbsolutePath tmp))))

(defn -main [& _]
  (let [shell (or (System/getenv "SHELL") "/bin/bash")
        font  (ligature-font)
        t     (term/start {:command  [shell "-l"]
                           :on-title (fn [s] (println "title:" s))
                           :on-exit  (fn [c]
                                       (println "shell exited:" c)
                                       (System/exit 0))})
        ;; use the bundled ligature font when present (falls back to an installed
        ;; family otherwise)
        root  (fn [] [term/render t (cond-> {} font (assoc :font-path font))])]
    (println "\n=== humble-term demo ===")
    (println "CLICK the window to focus it, then try:")
    (println "  ls --color=auto        (colours)")
    (println "  printf 'a -> b != c >= d\\n'   (ligatures, with a ligature font)")
    (println "  Alt+b / Alt+f          (readline word motion — the meta-key fix)")
    (println "  vim / htop / less      (full-screen TUIs, mouse)")
    (println "  drag to select, wheel to scroll history")
    (println "Close the window or exit the shell to quit.\n")
    (ui/start-app!
     (ui/window {:title "humble-term demo — click to focus, then type"
                 :width 900 :height 560
                 ;; route Tab to the terminal (HumbleUI's FocusController would
                 ;; otherwise steal it for focus traversal) so bash completion works
                 :on-event (term/window-event-handler t)}
                (atom root)))))
