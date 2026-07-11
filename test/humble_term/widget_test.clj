(ns humble-term.widget-test
  "Tests for the widget's pure helpers (color mapping + key translation).
  The painter and PTY plumbing are verified by offscreen render against a
  real PTY, not here. Key output is checked by byte value so the assertions
  don't depend on control characters surviving in source."
  (:require
   [clojure.test :refer [deftest is testing]]
   [io.github.humbleui.clipboard :as clipboard]
   [humble-term.emulator :as e]
   [humble-term.widget :as w]))

(def ^:private argb          @#'w/argb)
(def ^:private key->bytes    #'w/key->bytes)
(def ^:private selection-pred #'w/selection-pred)
(def ^:private selected-text  #'w/selected-text)
(def ^:private px->cell       @#'w/px->cell)
(def ^:private event-fn       @#'w/event-fn)
(def ^:private paste!         @#'w/paste!)
(def ^:private cell-colors    @#'w/cell-colors)
(def ^:private ansi16         @#'w/ansi16)
(def ^:private default-fg     @#'w/default-fg)
(def ^:private default-bg     @#'w/default-bg)
(def ^:private mouse-report   @#'w/mouse-report)
(def ^:private cursor-wide?   @#'w/cursor-wide?)
(def ^:private reader-loop    @#'w/reader-loop)
(def ^:private mk-terminal    @#'w/mk-terminal)
(def ^:private font-metrics   @#'w/font-metrics)

(defn- codes [s] (mapv int s))

(deftest color-mapping
  (testing ":default resolves to the supplied fallback"
    (is (= (unchecked-int 0xff111111) (argb ansi16 :default (unchecked-int 0xff111111)))))
  (testing "an ansi index -> its palette color, opaque"
    (is (= (unchecked-int 0xffcc0403) (argb ansi16 1 0))))       ; index 1 = red
  (testing "a custom palette overrides the base 16 colors"
    (is (= (unchecked-int 0xff123456) (argb (assoc ansi16 1 0x123456) 1 0))))
  (testing "a 256-cube index (palette-independent)"
    (is (= (unchecked-int 0xffff8700) (argb ansi16 208 0))))     ; 208 = orange
  (testing "truecolor [r g b]"
    (is (= (unchecked-int 0xff0a141e) (argb ansi16 [10 20 30] 0)))))

(deftest cell-colors-reverse-and-selection
  ;; theme colors are unchecked-int at the paint site, so mirror that here — argb
  ;; returns signed ints and the comparison must be sign-consistent.
  (let [fg      (unchecked-int default-fg)
        bg      (unchecked-int default-bg)
        plain   {:glyph "x" :fg :default :bg :default :attrs #{}}
        reverse {:glyph "x" :fg :default :bg :default :attrs #{:reverse}}]
    (testing "a plain, unselected cell keeps fg/bg"
      (is (= [fg bg] (cell-colors ansi16 fg bg plain false))))
    (testing "reverse video swaps fg/bg"
      (is (= [bg fg] (cell-colors ansi16 fg bg reverse false))))
    (testing "selection inverts a plain cell"
      (is (= [bg fg] (cell-colors ansi16 fg bg plain true))))
    (testing "reverse AND selected cancel back to normal (XOR)"
      (is (= [fg bg] (cell-colors ansi16 fg bg reverse true))))))

(deftest key-translation
  (let [term    {:screen (atom (e/make 24 80))}
        k       #(key->bytes term %)
        app!    (fn [on?] (swap! (:screen term) update :modes (if on? conj disj) :app-cursor))
        E       0x1b
        csi     (fn [& cs] (into [E (int \[)] (map int cs)))   ; ESC [ …
        ss3     (fn [& cs] (into [E (int \O)] (map int cs)))]  ; ESC O … (app-cursor)
    (testing "simple keys"
      (is (= "\r" (k {:key :enter})))
      (is (= "\t" (k {:key :tab})))
      (is (= (csi \Z) (codes (k {:key :tab :modifiers #{:shift}}))) "shift-tab -> back-tab")
      (is (= [0x7f] (codes (k {:key :backspace}))))
      (is (= [E]    (codes (k {:key :escape})))))
    (testing "cursor/edit keys use CSI in normal mode; the ~ keys are always CSI; F1-F4 are always SS3"
      (is (= (csi \A) (codes (k {:key :up}))))
      (is (= (csi \B) (codes (k {:key :down}))))
      (is (= (csi \C) (codes (k {:key :right}))))
      (is (= (csi \D) (codes (k {:key :left}))))
      (is (= (csi \H) (codes (k {:key :home}))))
      (is (= (csi \F) (codes (k {:key :end}))))
      (is (= (csi \5 \~) (codes (k {:key :page-up}))))
      (is (= (csi \6 \~) (codes (k {:key :page-down}))))
      (is (= (csi \2 \~) (codes (k {:key :insert}))))
      (is (= (csi \3 \~) (codes (k {:key :delete}))))
      ;; F1-F4 are SS3 in BOTH modes (xterm) — the earlier CSI form collided
      ;; with DCH/SU (ESC[P is delete-character, not F1)
      (is (= (ss3 \P) (codes (k {:key :f1}))))
      (is (= (ss3 \Q) (codes (k {:key :f2}))))
      (is (= (ss3 \R) (codes (k {:key :f3}))))
      (is (= (ss3 \S) (codes (k {:key :f4})))))
    (testing "app-cursor mode switches the cursor/home/end/function keys to SS3 (~ keys stay CSI)"
      (app! true)
      (is (= (ss3 \A) (codes (k {:key :up}))))
      (is (= (ss3 \D) (codes (k {:key :left}))))
      (is (= (ss3 \H) (codes (k {:key :home}))))
      (is (= (ss3 \F) (codes (k {:key :end}))))
      (is (= (ss3 \P) (codes (k {:key :f1}))))
      (is (= (csi \5 \~) (codes (k {:key :page-up}))) "page-up is CSI even in app mode")
      (app! false))
    (testing "Ctrl+<letter> -> control byte 0x01..0x1a"
      (is (= [1]  (codes (k {:key :a :modifiers #{:control}}))))   ; ^A
      (is (= [3]  (codes (k {:key :c :modifiers #{:control}}))))   ; ^C
      (is (= [26] (codes (k {:key :z :modifiers #{:control}}))))   ; ^Z
      (is (nil? (k {:key :1 :modifiers #{:control}})) "Ctrl+non-letter is not mapped here"))
    (testing "unhandled and plain keys return nil (plain chars arrive via :text-input)"
      (is (nil? (k {:key :a})))
      ;; :f9 used to be unhandled; F5-F12 are now mapped (see key-modifiers-and-high-function-keys)
      (is (nil? (k {:key :caps-lock}))))))

(deftest key-modifiers-and-high-function-keys
  (let [term {:screen (atom (e/make 24 80))}
        k    #(key->bytes term %)
        E    (str (char 0x1b))]
    (testing "cursor/nav keys carry the xterm 1;<mod> parameter"
      (is (= (str E "[1;5D") (k {:key :left :modifiers #{:control}})) "Ctrl+Left")
      (is (= (str E "[1;2A") (k {:key :up :modifiers #{:shift}})) "Shift+Up")
      (is (= (str E "[1;3C") (k {:key :right :modifiers #{:alt}})) "Alt+Right")
      (is (= (str E "[1;7D") (k {:key :left :modifiers #{:control :alt}})) "Ctrl+Alt+Left")
      (is (= (str E "[1;5H") (k {:key :home :modifiers #{:control}})) "Ctrl+Home"))
    (testing "the ~ keys and F1-F4 carry the modifier too"
      (is (= (str E "[3;5~") (k {:key :delete :modifiers #{:control}})) "Ctrl+Delete")
      (is (= (str E "[1;2P") (k {:key :f1 :modifiers #{:shift}})) "Shift+F1"))
    (testing "unmodified keys are unchanged (no 1; prefix)"
      (is (= (str E "[D")  (k {:key :left})))
      (is (= (str E "[3~") (k {:key :delete}))))
    (testing "F5-F12 map to their CSI ~ codes and carry modifiers"
      (is (= (str E "[15~")   (k {:key :f5})))
      (is (= (str E "[24~")   (k {:key :f12})))
      (is (= (str E "[15;5~") (k {:key :f5 :modifiers #{:control}}))))
    (testing "Alt+<letter> sends the readline meta (ESC-prefix); Ctrl+Alt combines"
      (is (= (str E "b") (k {:key :b :modifiers #{:alt}})) "Alt+b -> ESC b")
      (is (= (str E "f") (k {:key :f :modifiers #{:alt}})) "Alt+f -> ESC f")
      (is (= (str E "B") (k {:key :b :modifiers #{:alt :shift}})) "Alt+Shift+b -> ESC B")
      (is (= (str E (char 2)) (k {:key :b :modifiers #{:control :alt}})) "Ctrl+Alt+b -> ESC ^B")
      (is (= (str (char 2)) (k {:key :b :modifiers #{:control}})) "Ctrl+b still -> ^B (unchanged)")
      (is (nil? (k {:key :b})) "plain b still nil (arrives via :text-input)"))))

(deftest selection
  (testing "reading-order membership across lines"
    (let [in? (selection-pred [[0 2] [1 3]])]     ; (0,2) → (1,3)
      (is (not (in? 0 1)))                          ; before start
      (is (in? 0 2))                                ; start
      (is (in? 0 9))                                ; rest of the first line
      (is (in? 1 0))                                ; start of the last line
      (is (in? 1 3))                                ; end (inclusive)
      (is (not (in? 1 4)))                          ; past end
      (is (not (in? 2 0)))))                         ; beyond
  (testing "a backwards drag selects the same cells as the equivalent forward drag"
    (let [pts     (for [r (range 3) c (range 5)] [r c])
          forward (selection-pred [[0 2] [1 3]])
          backward (selection-pred [[1 3] [0 2]])           ; same span, dragged the other way
          member  (fn [pred] (set (filter (fn [[r c]] (pred r c)) pts)))]
      (is (= (member forward) (member backward)) "membership is drag-direction independent")
      (is (contains? (member backward) [0 2]) "and it is the real span, not empty"))))

(deftest copy-extraction
  (let [term {:screen (atom (e/feed-str (e/make 3 10) "abcdef\r\nghijkl"))
              :scroll (atom 0)}]
    (testing "a single-line selection extracts that span"
      (is (= "bcd" (selected-text (assoc term :sel (atom [[0 1] [0 3]]))))))
    (testing "a multi-line selection joins rows with newlines, trailing blanks trimmed"
      (is (= "cdef\nghij" (selected-text (assoc term :sel (atom [[0 2] [1 3]]))))))
    (testing "nil selection -> nil"
      (is (nil? (selected-text (assoc term :sel (atom nil))))))))

;; --- widget runtime: event routing, px->cell, paste hardening ---------
;; request-repaint! reaches for the UI thread, which isn't running under test —
;; stub it so these exercise pure event logic (the screen atom is what matters).

(defn- fake-term []
  ;; built through mk-terminal (IO fields nil) so the helper cannot drift from
  ;; the production handle shape — a new record field breaks this at once
  (mk-terminal
   (merge (zipmap @#'w/terminal-fields (repeat nil))
          {:screen     (atom (e/make 24 80))
           :scroll     (atom 0)
           :sel        (atom nil)
           :dragging   (atom false)
           :metrics    (atom {:cw 8.0 :ch 16.0})
           :size       (atom [0 0])
           :pending?   (atom false)
           :mouse-btn  (atom nil)
           :mouse-cell (atom nil)
           :alt-down   (atom false)
           :alive?     (atom true)})))

(deftest px->cell-maps-pixels-to-grid
  (let [term {:metrics (atom {:cw 8.0 :ch 16.0})}]
    (is (= [0 0] (px->cell term 3.0 4.0)))
    (is (= [2 5] (px->cell term 40.0 32.0)))))   ; col = 40/8, row = 32/16

(deftest mouse-scroll-moves-through-scrollback
  (with-redefs [w/request-repaint! (fn [_] nil)]
    (let [term (fake-term)]
      (reset! (:screen term) (e/feed-str (e/make 3 10) "a\r\nb\r\nc\r\nd\r\ne"))  ; 2 lines of history
      (let [ev (event-fn term {})]
        (testing "wheel up scrolls into history, clamped at max-scroll"
          (ev nil {:event :mouse-scroll :delta-y 1})
          (is (= 2 @(:scroll term)) "one notch (step 3) clamps to the 2 available lines"))
        (testing "wheel down returns toward the live screen, clamped at 0"
          (ev nil {:event :mouse-scroll :delta-y -1})
          (is (= 0 @(:scroll term))))))))

(deftest mouse-drag-builds-and-clears-a-selection
  (with-redefs [w/request-repaint! (fn [_] nil)]
    (let [term (fake-term)
          ev   (event-fn term {})]
      (testing "press → move → an anchored selection spanning both cells"
        (ev nil {:event :mouse-button :button :primary :pressed? true :x 8.0 :y 0.0})   ; cell [0 1]
        (is (= [[0 1] [0 1]] @(:sel term)))
        (is (true? @(:dragging term)))
        (ev nil {:event :mouse-move :x 40.0 :y 16.0})                                    ; cell [1 5]
        (is (= [[0 1] [1 5]] @(:sel term))))
      (testing "a plain click (press+release at one cell) clears the selection"
        (ev nil {:event :mouse-button :button :primary :pressed? false :x 40.0 :y 16.0})
        (is (false? @(:dragging term)))
        (ev nil {:event :mouse-button :button :primary :pressed? true  :x 8.0 :y 0.0})
        (ev nil {:event :mouse-button :button :primary :pressed? false :x 8.0 :y 0.0})
        (is (nil? @(:sel term)))))))

(deftest paste-extracts-text-and-strips-the-bracket-end-marker
  ;; clipboard/get-text returns a ClipboardEntry MAP {:format :data :text}, not a
  ;; String — paste! must read :text (an earlier mock returned a String and hid
  ;; this: on a real display the whole map printed into the paste). Also: crafted
  ;; content containing ESC[201~ must not close the bracket early.
  (let [esc     (str (char 0x1b))
        payload (str "before" esc "[201~after")
        sent    (atom nil)
        term    {:screen (atom (update (e/make 24 80) :modes conj :bracketed-paste))
                 :alive? (atom true)}]
    (testing "the real map shape: :text is extracted, the embedded marker stripped"
      (with-redefs [clipboard/get-text (fn [] {:format :text/plain
                                               :data   (.getBytes payload "UTF-8")
                                               :text   payload})
                    w/write! (fn [_ data] (reset! sent data))]
        (paste! term)
        (is (= (str esc "[200~beforeafter" esc "[201~") @sent)
            "map -> :text -> wrapped, with the embedded marker removed")))
    (testing "a bare-String return is still handled (defensive)"
      (reset! sent nil)
      (with-redefs [clipboard/get-text (fn [] "hi")
                    w/write! (fn [_ data] (reset! sent data))]
        (paste! term)
        (is (= (str esc "[200~hi" esc "[201~") @sent))))
    (testing "an empty clipboard (nil) writes nothing"
      (reset! sent :untouched)
      (with-redefs [clipboard/get-text (fn [] nil)
                    w/write! (fn [_ data] (reset! sent data))]
        (paste! term)
        (is (= :untouched @sent))))
    (testing "non-bracketed mode writes the text raw (no wrapping markers)"
      (reset! sent nil)
      (let [plain {:screen (atom (e/make 24 80)) :alive? (atom true)}]   ; no :bracketed-paste
        (with-redefs [clipboard/get-text (fn [] {:format :text/plain :text "hello"})
                      w/write! (fn [_ data] (reset! sent data))]
          (paste! plain)
          (is (= "hello" @sent) "raw text, no ESC[200~/201~ wrapping"))))))

;; --- mouse reporting --------------------------------------------------------

(def ^:private ESC (str (char 0x1b)))

(defn- with-modes [term & ms]
  (swap! (:screen term) update :modes into ms) term)

(deftest mouse-report-sgr-encoding
  (let [term (with-modes (fake-term) :mouse :mouse-drag :mouse-sgr)
        rep  #(mouse-report term %)]
    (testing "primary press → SGR press at the 1-based cell (x=16,y=0 → col 3, row 1)"
      (is (= (str ESC "[<0;3;1M") (rep {:event :mouse-button :button :primary :pressed? true :x 16.0 :y 0.0}))))
    (testing "release → same button, lowercase terminator"
      (is (= (str ESC "[<0;3;1m") (rep {:event :mouse-button :button :primary :pressed? false :x 16.0 :y 0.0}))))
    (testing "wheel up → button 64"
      (is (= (str ESC "[<64;1;1M") (rep {:event :mouse-scroll :delta-y 1 :x 0.0 :y 0.0}))))
    (testing "drag (button held, mouse-drag mode) → motion bit +32, one report per new cell"
      (rep {:event :mouse-button :button :primary :pressed? true :x 0.0 :y 0.0})   ; hold the button, cell [0 0]
      (is (= (str ESC "[<32;3;1M") (rep {:event :mouse-move :x 16.0 :y 0.0})) "moved to col 3")
      (is (nil? (rep {:event :mouse-move :x 20.0 :y 0.0})) "same cell → no duplicate report"))
    (testing "Control is encoded (+16); Shift never reaches here (it bypasses)"
      (is (= (str ESC "[<16;1;1M")
             (rep {:event :mouse-button :button :primary :pressed? true :x 0.0 :y 0.0 :modifiers #{:control}}))))))

(deftest mouse-report-legacy-encoding
  (let [term (with-modes (fake-term) :mouse)          ; no :mouse-sgr → legacy X10
        rep  #(mouse-report term %)]
    (testing "legacy press: ESC[M then value+32 bytes (button 0, col 3, row 1)"
      (is (= (str ESC "[M" (char 32) (char 35) (char 33))                ; 0+32, 3+32, 1+32
             (rep {:event :mouse-button :button :primary :pressed? true :x 16.0 :y 0.0}))))
    (testing "legacy release reports button 3, not the actual button"
      (is (= (str ESC "[M" (char 35) (char 35) (char 33))                ; 3+32, 3+32, 1+32
             (rep {:event :mouse-button :button :primary :pressed? false :x 16.0 :y 0.0}))))))

;; event-fn sends mouse reports as ISO-8859-1 bytes (legacy X10 coords can be
;; > 0x7F and must not be UTF-8 expanded) — decode for string comparison.
(defn- sent->str [x] (if (bytes? x) (String. ^bytes x "ISO-8859-1") x))

(deftest mouse-reporting-gate
  (testing "app grabs the mouse → the event is reported and no local selection happens"
    (let [term (with-modes (fake-term) :mouse :mouse-sgr)
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d)) w/request-repaint! (fn [_])]
        (let [ev (event-fn term {})]
          (ev nil {:event :mouse-button :button :primary :pressed? true :x 16.0 :y 0.0})
          (is (= (str ESC "[<0;3;1M") (sent->str @sent)) "the report was sent to the child")
          (is (nil? @(:sel term)) "no local selection")))))
  (testing "holding Shift bypasses reporting and selects locally"
    (let [term (with-modes (fake-term) :mouse :mouse-sgr)
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d)) w/request-repaint! (fn [_])]
        (let [ev (event-fn term {})]
          (ev nil {:event :mouse-button :button :primary :pressed? true :x 16.0 :y 0.0 :modifiers #{:shift}})
          (is (nil? @sent) "nothing sent to the child")
          (is (= [[0 2] [0 2]] @(:sel term)) "a local selection was started")))))
  (testing ":mouse-reporting? false keeps local behavior even when the app grabbed the mouse"
    (let [term (with-modes (fake-term) :mouse :mouse-sgr)
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d)) w/request-repaint! (fn [_])]
        (let [ev (event-fn term {:mouse-reporting? false})]
          (ev nil {:event :mouse-button :button :primary :pressed? true :x 16.0 :y 0.0})
          (is (nil? @sent))
          (is (= [[0 2] [0 2]] @(:sel term))))))))

(deftest paint-run-path-renders-offscreen
  ;; smoke test: the run-based glyph pass (the ligature path) executes end-to-end
  ;; against a real Skija surface and produces a non-trivial image — catches a
  ;; throwing run/wide-char/flush bug that the pure tests can't see.
  (let [surface (io.github.humbleui.skija.Surface/makeRasterN32Premul 240 48)
        term    {:screen  (atom (e/feed-str (e/make 24 80) "fn -> x  plain text"))
                 :size    (atom [0 0])
                 :metrics (atom {:cw 8.0 :ch 16.0})
                 :scroll  (atom 0)
                 :sel     (atom nil)
                 :proc    nil}
        paint   ((deref #'w/paint-fn) term {})]
    (paint {:scale 1} (.getCanvas surface) {:x 240 :y 48})
    (let [png (.getBytes (.encodeToData (.makeImageSnapshot surface)))]
      (is (> (alength png) 200) "the run-based paint path rendered a non-trivial image"))))

(deftest ctrl-click-opens-hyperlink
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term   (fake-term)
          _      (reset! (:screen term)
                         (e/feed-str (e/make 24 80)
                                     (str (char 0x1b) "]8;;https://z.io" (char 0x1b) "\\" "link")))
          opened (atom nil)
          ev     (event-fn term {:on-link (fn [u] (reset! opened u))})]
      (testing "Ctrl+click on a linked cell opens it via :on-link, starts no selection"
        (ev nil {:event :mouse-button :button :primary :pressed? true :x 8.0 :y 0.0 :modifiers #{:control}})
        (is (= "https://z.io" @opened))
        (is (nil? @(:sel term))))
      (testing "a plain click on the same cell selects instead of opening"
        (reset! opened nil)
        (ev nil {:event :mouse-button :button :primary :pressed? true :x 8.0 :y 0.0})
        (is (nil? @opened))
        (is (some? @(:sel term)))))))

(deftest cursor-width-over-wide-glyph
  ;; the block cursor spans two cells when it sits on a double-width glyph.
  (let [view (e/scrollback-view (e/feed-str (e/make 2 10) "世x") 0)]
    (is (cursor-wide? view 0 0 10) "on the wide lead (col 0) → two cells")
    (is (not (cursor-wide? view 0 2 10)) "on the following narrow char → one cell")
    (is (not (cursor-wide? view 0 9 10)) "at the last column → one cell (no room)")))

(deftest mouse-report-buttons-and-motion
  (let [term (with-modes (fake-term) :mouse :mouse-any :mouse-sgr)
        rep  #(mouse-report term %)]
    (testing "middle and right buttons report as SGR codes 1 and 2"
      (is (= (str ESC "[<1;1;1M") (rep {:event :mouse-button :button :middle :pressed? true :x 0.0 :y 0.0})))
      (is (= (str ESC "[<2;1;1M") (rep {:event :mouse-button :button :secondary :pressed? true :x 0.0 :y 0.0}))))
    (testing "an unrecognized button produces no report"
      (is (nil? (rep {:event :mouse-button :button :thumb :pressed? true :x 0.0 :y 0.0}))))
    (testing "1003 (mouse-any) reports motion with no button held (button code 3 + motion 32)"
      (reset! (:mouse-btn term) nil) (reset! (:mouse-cell term) nil)
      (is (= (str ESC "[<35;3;1M") (rep {:event :mouse-move :x 16.0 :y 0.0}))))))

(deftest mouse-report-dedup-resets-per-drag
  ;; the motion dedup baseline is reset on each press, so a new drag's first
  ;; motion reports even if it lands on the previous drag's last reported cell.
  (let [term (with-modes (fake-term) :mouse :mouse-drag :mouse-sgr)
        rep  #(mouse-report term %)]
    (rep {:event :mouse-button :button :primary :pressed? true :x 0.0 :y 0.0})
    (rep {:event :mouse-move :x 16.0 :y 0.0})                                   ; drag ends at cell [0 2]
    (rep {:event :mouse-button :button :primary :pressed? false :x 16.0 :y 0.0})
    (rep {:event :mouse-button :button :primary :pressed? true :x 0.0 :y 0.0})  ; new press → baseline [0 0]
    (is (some? (rep {:event :mouse-move :x 16.0 :y 0.0}))
        "the first motion of the new drag onto [0 2] still reports")))

(deftest reader-loop-survives-a-parse-error
  ;; a chunk that throws in feed is dropped and handed to :on-error; the loop
  ;; keeps running and exits cleanly at EOF (instead of dying silently).
  (let [errs (atom []) exited (atom nil)
        term {:in       (java.io.ByteArrayInputStream. (byte-array [1 2 3]))
              :out      (java.io.ByteArrayOutputStream.)
              :proc     nil
              :screen   (atom (e/make 4 10))
              :title    (atom "")
              :alive?   (atom true)
              :on-title (fn [_])
              :on-exit  (fn [c] (reset! exited c))
              :on-error (fn [t] (swap! errs conj t))}]
    (with-redefs [e/feed (fn [_ _] (throw (ex-info "boom" {})))
                  w/request-repaint! (fn [_])]
      (reader-loop term))
    (is (= 1 (count @errs)) "the parse error was reported once")
    (is (some? @exited) "and the loop exited cleanly (on-exit fired)")))

(deftest shift-wheel-scrolls-locally-under-mouse-reporting
  ;; with the app grabbing the mouse, a plain wheel reports to it, but
  ;; Shift+wheel bypasses to local scrollback.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          _    (reset! (:screen term)
                       (e/feed-str (e/make 3 10)
                                   (str "a\r\nb\r\nc\r\nd\r\ne" ESC "[?1000h" ESC "[?1006h")))
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d))]
        (let [ev (event-fn term {})]
          (ev nil {:event :mouse-scroll :delta-y 1 :x 0.0 :y 0.0})
          (is (some? @sent) "plain wheel is reported to the app")
          (is (= 0 @(:scroll term)) "and does not move local history")
          (reset! sent nil)
          (ev nil {:event :mouse-scroll :delta-y 1 :x 0.0 :y 0.0 :modifiers #{:shift}})
          (is (nil? @sent) "Shift+wheel is not reported")
          (is (pos? @(:scroll term)) "it scrolls local history instead"))))))

(deftest terminal-handle-rejects-mistyped-fields
  ;; the handle is a checked record (not a bare map), so a typo'd/missing field
  ;; is an error at construction rather than a silent nil at read time.
  (let [full (zipmap [:proc :in :out :screen :dirty :pending? :size :title :scroll
                      :sel :dragging :mouse-btn :mouse-cell :metrics :alt-down
                      :on-title :on-exit :on-error :on-bell :alive?] (repeat nil))]
    (is (some? (mk-terminal full)) "a complete field set constructs")
    (is (= nil (:screen (mk-terminal full))) "and reads back by keyword")
    (is (thrown? clojure.lang.ExceptionInfo (mk-terminal (dissoc full :screen)))
        "a missing field is rejected")
    (is (thrown? clojure.lang.ExceptionInfo (mk-terminal (assoc full :scrol (atom 0))))
        "a mistyped field (:scrol) is rejected")))

(deftest font-family-opt-resolves-and-falls-back
  ;; :font-family selects by name; an unknown family (or none) falls back to an
  ;; installed monospace, so metrics are always usable.
  (doseq [opts [{} {:font-family "NoSuchFamily-ZZZ"} {:font-family "DejaVu Sans Mono"}]]
    (let [{:keys [font cw ch baseline]} (font-metrics 13.0 opts)]
      (is (some? font) (str "a font is resolved for " opts))
      (is (and (pos? cw) (pos? ch) (pos? baseline)) "with positive metrics"))))

(deftest ^:integration live-pty-echoes-through-the-emulator
  ;; End-to-end integration: spawn a real shell in a PTY, type a command,
  ;; and assert its echoed output reaches the emulator screen through the reader
  ;; loop. No display needed (only the painter needs one). Skips gracefully where
  ;; a shell or a PTY isn't available (e.g. a locked-down CI image).
  (let [bash (some #(let [f (java.io.File. ^String %)] (when (.canExecute f) %))
                   ["/bin/bash" "/usr/bin/bash" "/usr/sbin/bash"])
        t    (when bash
               (try (w/start {:command [bash "--norc" "--noprofile"] :cols 40 :rows 8})
                    (catch Throwable e (println "SKIP live-pty:" (.getMessage e)) nil)))]
    (if-not t
      (is true "skipped — no bash or PTY unavailable in this environment")
      (try
        (Thread/sleep 400)                       ; let the shell come up
        (w/write! t "echo hy_7bc\r")
        (let [deadline (+ (System/currentTimeMillis) 3000)]   ; poll for the echo
          (loop []
            (when (and (not (re-find #"hy_7bc" (e/text @(:screen t))))
                       (< (System/currentTimeMillis) deadline))
              (Thread/sleep 50) (recur))))
        (is (re-find #"hy_7bc" (e/text @(:screen t)))
            "the command output reached the emulator screen via the live PTY")
        (finally (w/stop! t))))))

(deftest alt-letter-suppresses-the-duplicate-text-input
  ;; JWM delivers Alt+b as BOTH a modified :key (-> ESC b, the readline meta) AND
  ;; a bare :text-input "b" (confirmed via key_probe on a real X display). The
  ;; widget must send only the meta, not also the raw character. A plain letter
  ;; (no Alt) still types normally.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          sent (atom [])]
      (with-redefs [w/write! (fn [_ d] (swap! sent conj d))]
        (let [ev (event-fn term {})]
          (testing "Alt+b: the meta is sent, the duplicate text-input is dropped"
            (ev nil {:event :key :key :alt :modifiers #{:alt} :pressed? true})
            (ev nil {:event :key :key :b   :modifiers #{:alt} :pressed? true})
            (ev nil {:event :text-input :text "b"})
            (is (= [(str ESC "b")] @sent) "only ESC b, not also \"b\""))
          (testing "a plain letter's text-input is written normally"
            (reset! sent [])
            (ev nil {:event :key :key :b :modifiers #{} :pressed? true})  ; releases the alt-held state
            (ev nil {:event :text-input :text "b"})
            (is (= ["b"] @sent)))
          (testing "a non-letter text-input while Alt is held still types (AltGr symbols)"
            (reset! sent [])
            (ev nil {:event :key :key :alt :modifiers #{:alt} :pressed? true})  ; Alt held again
            (ev nil {:event :text-input :text "€"})
            (is (= ["€"] @sent) "an AltGr-composed symbol is not swallowed")))))))

(deftest altgr-composition-is-not-treated-as-meta
  ;; Verified on a real US-International layout via key-probe (task #65): JWM
  ;; reports AltGr WITHOUT the :alt modifier — the AltGr key is :undefined, and
  ;; AltGr+q arrives as :key :q with modifiers #{}. So the meta path never fires
  ;; and the composed character types cleanly; no spurious ESC-prefix is sent.
  ;; This replays the exact event sequence the probe recorded for AltGr+q -> ä.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          sent (atom [])]
      (with-redefs [w/write! (fn [_ d] (swap! sent conj d))]
        (let [ev (event-fn term {})]
          (ev nil {:event :key :key :undefined :modifiers #{} :pressed? true})   ; AltGr down
          (ev nil {:event :key :key :q :modifiers #{} :pressed? true})           ; q with no :alt
          (ev nil {:event :text-input :text "ä"})
          (ev nil {:event :key :key :q :modifiers #{} :pressed? false})
          (ev nil {:event :key :key :undefined :modifiers #{} :pressed? false})  ; AltGr up
          (is (= ["ä"] @sent) "the composed character types; no ESC-meta prefix"))))))

(deftest ^:integration live-pty-tab-completion
  ;; End-to-end: the byte term/window-event-handler sends for Tab ("\t") drives
  ;; readline completion, which renders on the screen. Drives the PTY directly
  ;; (no display needed); the GUI routing past the focus controller is covered by
  ;; window-event-handler-routes-tab. Skips where no shell/PTY is available.
  (let [bash (some #(let [f (java.io.File. ^String %)] (when (.canExecute f) %))
                   ["/bin/bash" "/usr/bin/bash" "/usr/sbin/bash"])
        t    (when bash
               (try (w/start {:command [bash "--norc" "--noprofile"] :cols 50 :rows 8})
                    (catch Throwable e (println "SKIP tab-completion:" (.getMessage e)) nil)))]
    (if-not t
      (is true "skipped — no bash or PTY unavailable in this environment")
      (try
        (Thread/sleep 500)
        (w/write! t "ls /tm")
        (Thread/sleep 300)
        (w/write! t "\t")                    ; the byte term/window-event-handler sends for Tab
        (let [deadline (+ (System/currentTimeMillis) 3000)]
          (loop []
            (when (and (not (re-find #"/tmp/" (e/text @(:screen t))))
                       (< (System/currentTimeMillis) deadline))
              (Thread/sleep 50) (recur))))
        (is (re-find #"/tmp/" (e/text @(:screen t)))
            "Tab completed 'ls /tm' -> 'ls /tmp/' via readline")
        (finally (w/stop! t))))))

(deftest legacy-mouse-report-bytes-survive-large-coordinates
  ;; the legacy X10 encoding packs coord+32 into single bytes up to 0xFF; the
  ;; event path must send them as raw ISO-8859-1 bytes — UTF-8 would expand any
  ;; byte > 0x7F (cell ≥ 95) into two bytes and corrupt the report on the wire.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (with-modes (fake-term) :mouse)         ; no SGR → legacy encoding
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d))]
        (let [ev (event-fn term {})]
          ;; col 100 (cw 8.0 → x 800px): byte = 100+1+32 = 133 > 0x7F
          (ev nil {:event :mouse-button :button :primary :pressed? true :x 800.0 :y 0.0})
          (is (bytes? @sent) "sent as raw bytes, not a String")
          (is (= [0x1b (int \[) (int \M) 32 133 33]
                 (mapv #(bit-and % 0xff) @sent))
              "one byte per field — coord 133 not UTF-8 expanded"))))))

(deftest wheel-on-alt-screen-sends-arrows-not-history
  ;; there is no local history to composite over a TUI: on the alt screen the
  ;; wheel becomes arrow keys (alternate-scroll), so vim/less scroll themselves.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          _    (reset! (:screen term) (e/feed-str (e/make 3 10)
                                                  (str "a\r\nb\r\nc\r\nd" ESC "[?1049h")))
          sent (atom nil)]
      (with-redefs [w/write! (fn [_ d] (reset! sent d))]
        (let [ev (event-fn term {})]
          (ev nil {:event :mouse-scroll :delta-y 1 :x 0.0 :y 0.0})
          (is (= (apply str (repeat 3 (str ESC "[A"))) @sent) "wheel up → Up arrows")
          (is (zero? @(:scroll term)) "local scrollback untouched")
          (ev nil {:event :mouse-scroll :delta-y -1 :x 0.0 :y 0.0})
          (is (= (apply str (repeat 3 (str ESC "[B"))) @sent) "wheel down → Down arrows"))))))

(deftest zero-delta-scroll-is-ignored
  ;; a horizontal pan arrives as :mouse-scroll with :delta-y 0 — it must not be
  ;; treated as wheel-down (locally or in a mouse report)
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          _    (reset! (:screen term) (e/feed-str (e/make 3 10) "a\r\nb\r\nc\r\nd\r\ne"))
          sent (atom nil)]
      (reset! (:scroll term) 1)
      (with-redefs [w/write! (fn [_ d] (reset! sent d))]
        ((event-fn term {}) nil {:event :mouse-scroll :delta-y 0 :delta-x 5 :x 0.0 :y 0.0})
        (is (= 1 @(:scroll term)) "local scroll unchanged"))
      (let [rep (mouse-report (with-modes (fake-term) :mouse :mouse-sgr)
                              {:event :mouse-scroll :delta-y 0 :x 0.0 :y 0.0})]
        (is (nil? rep) "no wheel report for a zero vertical delta")))))

(deftest ctrl-space-and-ctrl-slash-control-bytes
  (let [term {:screen (atom (e/make 24 80))}
        k    #(key->bytes term %)]
    (is (= [0] (codes (k {:key :space :modifiers #{:control}}))) "Ctrl+Space → NUL")
    (is (= [0x1f] (codes (k {:key :slash :modifiers #{:control}}))) "Ctrl+/ → 0x1f")
    (is (= [0x1b 0] (codes (k {:key :space :modifiers #{:control :alt}}))) "Ctrl+Alt+Space")
    (is (nil? (k {:key :space})) "plain space still arrives via :text-input")
    (is (nil? (k {:key :slash})) "plain slash still arrives via :text-input")))

(deftest paste-translates-newlines-to-cr
  ;; xterm converts LF to CR on paste — raw-mode apps expect the Enter byte
  (let [sent (atom nil)
        term {:screen (atom (e/make 24 80)) :alive? (atom true)}]
    (with-redefs [clipboard/get-text (fn [] {:format :text/plain :text "one\ntwo\r\nthree"})
                  w/write! (fn [_ d] (reset! sent d))]
      (paste! term)
      (is (= "one\rtwo\rthree" @sent) "LF and CRLF both become CR"))))

(deftest font-size-opt-scales-the-cell
  ;; :font-size drives the metrics — a bigger size must yield a wider cell
  (let [surface (io.github.humbleui.skija.Surface/makeRasterN32Premul 240 48)
        mk      (fn [opts]
                  (let [term (fake-term)
                        p    ((deref #'w/paint-fn) term opts)]
                    (p {:scale 1} (.getCanvas surface) {:x 240 :y 48})
                    (:cw @(:metrics term))))]
    (is (< (mk {:font-size 10.0}) (mk {:font-size 20.0})))))

(deftest short-palette-is-rejected-at-construction
  (is (thrown? clojure.lang.ExceptionInfo
               ((deref #'w/paint-fn) (fake-term) {:palette [0x000000 0xff0000]}))
      "a palette with fewer than 16 colors fails fast, not mid-paint"))

(deftest selection-is-anchored-to-content-not-viewport
  ;; select text, then scroll — the same text stays selected and copies
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)]
      (reset! (:screen term) (e/feed-str (e/make 3 10) "aa\r\nbb\r\ncc\r\ndd\r\nee"))
      (let [ev (event-fn term {})]
        ;; at scroll 0 the view shows cc/dd/ee; select "dd" on view row 1
        (ev nil {:event :mouse-button :button :primary :pressed? true :x 0.0 :y 16.0})
        (ev nil {:event :mouse-move :x 8.0 :y 16.0})
        (ev nil {:event :mouse-button :button :primary :pressed? false :x 8.0 :y 16.0})
        (is (= "dd" (selected-text term)))
        (reset! (:scroll term) 2)                     ; scroll into history
        (is (= "dd" (selected-text term))
            "the selection follows the content, not the screen rows")))))

(deftest stop-does-not-fire-on-exit
  ;; :on-exit is reserved for the child exiting on its own; a stop! (alive?
  ;; already false) must not report an exit — hosts restart-on-exit safely.
  (let [exited (atom nil)
        term   {:in      (java.io.ByteArrayInputStream. (byte-array 0))
                :out     (java.io.ByteArrayOutputStream.)
                :proc    nil
                :screen  (atom (e/make 4 10))
                :title   (atom "")
                :alive?  (atom false)                 ; as after stop!
                :on-title (fn [_]) :on-bell (fn [_])
                :on-exit (fn [c] (reset! exited c))
                :on-error (fn [_])}]
    (with-redefs [w/request-repaint! (fn [_])]
      (reader-loop term))
    (is (nil? @exited) "no on-exit after a caller-initiated stop")))

(deftest bell-reaches-the-on-bell-callback
  (let [bells (atom [])
        term  {:in      (java.io.ByteArrayInputStream.
                         (byte-array [(int \a) 7 (int \b) 7]))  ; a BEL b BEL
               :out     (java.io.ByteArrayOutputStream.)
               :proc    nil
               :screen  (atom (e/make 4 10))
               :title   (atom "")
               :alive?  (atom true)
               :on-title (fn [_]) :on-exit (fn [_]) :on-error (fn [_])
               :on-bell (fn [n] (swap! bells conj n))}]
    (with-redefs [w/request-repaint! (fn [_])]
      (reader-loop term))
    (is (= [2] @bells) "one callback for the chunk, carrying the running count")))

(deftest shift-page-keys-scroll-local-history
  ;; Shift+PageUp/Down page through local scrollback (xterm convention) and are
  ;; NOT sent to the child — except on the alt screen, where they forward as
  ;; CSI 5;2~ / 6;2~ like any other modified key.
  (with-redefs [w/request-repaint! (fn [_])]
    (let [term (fake-term)
          sent (atom nil)]
      (reset! (:screen term) (e/feed-str (e/make 3 10) "a\r\nb\r\nc\r\nd\r\ne\r\nf\r\ng"))
      (with-redefs [w/write! (fn [_ d] (reset! sent d))]
        (let [ev (event-fn term {})]
          (ev nil {:event :key :key :page-up :modifiers #{:shift} :pressed? true})
          (is (pos? @(:scroll term)) "Shift+PageUp moved into history")
          (is (nil? @sent) "and sent nothing to the child")
          (ev nil {:event :key :key :page-down :modifiers #{:shift} :pressed? true})
          (is (zero? @(:scroll term)) "Shift+PageDown came back to the live view")
          (testing "on the alt screen the key goes to the app instead"
            (swap! (:screen term) update :modes conj :alt-screen)
            (ev nil {:event :key :key :page-up :modifiers #{:shift} :pressed? true})
            (is (= (str ESC "[5;2~") @sent))
            (is (zero? @(:scroll term)))))))))

(deftest window-event-handler-routes-tab
  ;; HumbleUI's FocusController consumes Tab (focus traversal) before it reaches a
  ;; focused widget; the window :on-event handler forwards it to the terminal so
  ;; shell completion / indent work. NOTE the window ignores this handler's return
  ;; value and always dispatches onward — in a multi-focusable host Tab will ALSO
  ;; traverse focus (documented limit; see the window-event-handler docstring).
  (let [term (fake-term)
        sent (atom nil)
        h    (w/window-event-handler term)]
    (with-redefs [w/write! (fn [_ d] (reset! sent d))]
      (testing "Tab pressed -> a literal tab to the child"
        (h nil {:event :key :key :tab :pressed? true})
        (is (= "\t" @sent)))
      (testing "Shift+Tab -> back-tab (CSI Z)"
        (reset! sent nil)
        (h nil {:event :key :key :tab :pressed? true :modifiers #{:shift}})
        (is (= (str (char 0x1b) "[Z") @sent)))
      (testing "Tab release and non-Tab keys are ignored (they reach the widget normally)"
        (reset! sent nil)
        (h nil {:event :key :key :tab :pressed? false})
        (h nil {:event :key :key :a :pressed? true})
        (is (nil? @sent)))
      (testing "a focused? predicate gates forwarding (multi-pane hosts)"
        (reset! sent nil)
        ((w/window-event-handler term (constantly false)) nil {:event :key :key :tab :pressed? true})
        (is (nil? @sent) "not forwarded when the terminal isn't focused")
        ((w/window-event-handler term (constantly true)) nil {:event :key :key :tab :pressed? true})
        (is (= "\t" @sent) "forwarded when focused")))))
