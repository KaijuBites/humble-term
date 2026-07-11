(ns humble-term.widget
  "The HumbleUI terminal widget: a real PTY (pty4j) driving the clean-room
  emulator, painted as a Skija character grid. `(start opts)` spawns the
  process + reader thread and returns a handle; `[render handle opts]` is a
  HumbleUI component that repaints on output and owns keyboard input while
  focused; `(stop! handle)` tears it down.

  Self-contained: it needs only HumbleUI + pty4j; it knows nothing about any
  host app."
  (:require
   [clojure.string :as str]
   [io.github.humbleui.app :as app]
   [io.github.humbleui.clipboard :as clipboard]
   [io.github.humbleui.ui :as ui]
   [humble-term.emulator :as e])
  (:import
   [com.pty4j PtyProcess PtyProcessBuilder WinSize]
   [io.github.humbleui.skija Canvas ColorAlphaType Font FontMgr FontStyle Image ImageInfo Paint Typeface]
   [io.github.humbleui.skija.shaper Shaper ShapingOptions]
   [java.nio ByteBuffer ByteOrder]
   [io.github.humbleui.types Rect]
   [java.io InputStream OutputStream]
   [java.util Arrays]))

(declare reader-loop write! request-repaint!)

(def ^:private base-font-px      13.0)  ; default cell font size (override via :font-size)
(def ^:private default-scroll-step 3)   ; rows per wheel notch (override via :scroll-step)
(def ^:private read-buffer-size  16384) ; PTY read chunk
(def ^:private cursor-color      (unchecked-int 0x80ffffff)) ; translucent block cursor

;; --- color -----------------------------------------------------------------

(def ^:private ansi16
  ;; 0-15: standard + bright (a common dark-theme palette)
  [0x000000 0xcc0403 0x19cb00 0xcecb00 0x0d73cc 0xcb1ed1 0x0dcdcd 0xdddddd
   0x767676 0xf2201f 0x23fd00 0xfffd00 0x1a8fff 0xfd28ff 0x14ffff 0xffffff])

(defn- cube [n] (if (zero? n) 0 (+ 55 (* n 40))))

(defn- xterm-256 ^long [palette ^long i]
  (cond
    (< i 16) (nth palette i)
    (< i 232) (let [i (- i 16) r (quot i 36) g (quot (mod i 36) 6) b (mod i 6)]
                (bit-or (bit-shift-left (cube r) 16) (bit-shift-left (cube g) 8) (cube b)))
    :else (let [v (+ 8 (* 10 (- i 232)))]
            (bit-or (bit-shift-left v 16) (bit-shift-left v 8) v))))

(def ^:private default-fg 0xffd6d9de)
(def ^:private default-bg 0xff17191d)

(defn- argb ^long [palette color default]
  (unchecked-int
   (cond
     (= color :default) default
     (vector? color) (bit-or 0xff000000 (bit-shift-left (long (nth color 0)) 16)
                             (bit-shift-left (long (nth color 1)) 8) (long (nth color 2)))
     (integer? color) (bit-or 0xff000000 (xterm-256 palette color))
     :else default)))

(defn- dim ^long [^long c]
  ;; SGR 2 (faint): scale the RGB channels to ~55%, keep alpha
  (let [ch (fn ^long [^long shift]
             (long (* 0.55 (bit-and (bit-shift-right c shift) 0xff))))]
    (unchecked-int (bit-or (bit-and c 0xff000000)
                           (bit-shift-left (ch 16) 16) (bit-shift-left (ch 8) 8) (ch 0)))))

;; A Paint is a native-backed object; the grid repaints thousands of cells per
;; frame but over a tiny set of distinct colors, so cache one Paint per ARGB and
;; reuse it (paint state is only ever its color, and drawing is single-threaded).
;; Bounded so a truecolor-heavy stream can't grow native Paints without limit —
;; at the cap the cache is dropped wholesale (old Paints are reclaimed by Skija's
;; cleaner) and refilled.
(def ^:private max-paints 1024)
(defonce ^:private *paint-cache (atom {}))

(defn- paint-of ^Paint [^long color]
  (or (@*paint-cache color)
      (let [p (doto (Paint.) (.setColor color))]
        (swap! *paint-cache (fn [m] (assoc (if (>= (count m) max-paints) {} m) color p)))
        p)))

;; sixel images: the emulator hands us a pure int-array of 0xAARRGGBB pixels;
;; wrap it into a Skija Image once (cached by the array's identity — the screen
;; value shares the same array across frames). Bounded like the paint cache so a
;; stream of distinct images can't grow native Images without limit.
(def ^:private max-cached-images 64)
(defonce ^:private *image-cache (atom {}))

(defn- sixel-image ^Image [w h ^ints argb]
  (or (@*image-cache argb)
      (let [bytes (byte-array (* 4 (alength argb)))
            bb    (doto (ByteBuffer/wrap bytes) (.order ByteOrder/LITTLE_ENDIAN))]
        (dotimes [i (alength argb)] (.putInt bb (aget argb i)))   ; N32 little-endian = BGRA
        (let [img (Image/makeRasterFromBytes (ImageInfo/makeN32 w h ColorAlphaType/UNPREMUL)
                                             bytes (* 4 w))]
          (swap! *image-cache (fn [m] (assoc (if (>= (count m) max-cached-images) {} m) argb img)))
          img))))

;; --- font ------------------------------------------------------------------

(defn- mono-typeface
  "The monospace typeface, resolved in order: an explicit `:font-path` (a .ttf),
  then an explicit `:font-family` name, then the first installed ligature-capable
  family, then any monospace. Use a ligature font (Fira Code / JetBrains Mono) —
  by path or family — to get programming ligatures."
  ^Typeface [{:keys [font-path font-family]}]
  (let [fm (FontMgr/getDefault)]
    (or (when font-path   (.makeFromFile fm ^String font-path))
        (when font-family (.matchFamilyStyle fm ^String font-family FontStyle/NORMAL))
        (some #(.matchFamilyStyle fm ^String % FontStyle/NORMAL)
              ["Fira Code" "JetBrains Mono" "Cascadia Code" "DejaVu Sans Mono"
               "Liberation Mono" "Menlo" "Consolas" "monospace"])
        (.matchFamilyStyle fm nil FontStyle/NORMAL))))

(defonce ^:private *font-cache (atom {}))   ; [px font-path font-family] -> {:font :cw :ch :baseline}

(defn- font-metrics [^double px {:keys [font-path font-family] :as font-opts}]
  (let [k [px font-path font-family]]
    (or (@*font-cache k)
        (let [f  (Font. (mono-typeface font-opts) (float px))
              m  (.getMetrics f)
              cw (double (.measureTextWidth f "M"))   ; exact advance, so shaped runs align to the grid
              ch (Math/ceil (- (.getDescent m) (.getAscent m)))
              r  {:font f :cw cw :ch ch :baseline (Math/ceil (- (.getAscent m)))}]
          (swap! *font-cache assoc k r)
          r))))

;; --- handle / lifecycle ----------------------------------------------------

(defrecord Terminal
  ;; The widget handle: the child process, its IO streams, and the mutable UI
  ;; state (atoms + the `dirty` signal). A record, not a bare map, so the field
  ;; set is declared in exactly one place; construction goes through
  ;; `mk-terminal`, which rejects a mistyped/missing field instead of leaving a
  ;; silent nil. (Reads stay ordinary keyword access — `(:screen term)`.)
  [proc in out screen dirty pending? size title scroll sel dragging
   mouse-btn mouse-cell metrics alt-down on-title on-exit on-error on-bell alive?])

(def ^:private terminal-fields (set (keys (map->Terminal {}))))

(defn- mk-terminal
  "Build a Terminal handle from `m`, checking its key set against the record's
  fields so a typo is an error, not a silent nil."
  [m]
  (when (not= terminal-fields (set (keys m)))
    (throw (ex-info "Terminal handle field mismatch (mistyped or missing field?)"
                    {:expected terminal-fields :got (set (keys m))})))
  (map->Terminal m))

(defn start
  "Spawn `:command` in a PTY and start pumping its output into an emulator.
  opts: {:command [\"bash\" \"-l\"] :env {…} :dir \"/path\" :cols 80 :rows 24
         :on-title (fn [s]) :on-exit (fn [code]) :on-error (fn [throwable])
         :on-bell (fn [count])}.
  `:dir` is the child's working directory (defaults to the JVM's). `:on-error`
  is called if parsing a chunk throws (the chunk is dropped, the terminal keeps
  running). `:on-exit` fires when the child exits on its own — `stop!` does NOT
  invoke it, so a host can restart-on-exit without looping on its own teardown.
  `:on-bell` fires when the child rings BEL (with the running count). Returns a
  handle.

  Note: `:on-title`, `:on-exit`, `:on-error`, and `:on-bell` are invoked on the
  internal reader thread, not the UI thread — if they touch HumbleUI state,
  marshal to the UI thread yourself (e.g. `app/doui`)."
  [{:keys [command env dir cols rows on-title on-exit on-error on-bell]
    :or   {cols 80 rows 24 on-title (fn [_]) on-exit (fn [_]) on-error (fn [_])
           on-bell (fn [_])}}]
  (let [env  (merge (into {} (System/getenv)) {"TERM" "xterm-256color"} env)
        pb   (doto (PtyProcessBuilder.)
               (.setCommand (into-array String command))
               (.setEnvironment env)
               (.setInitialColumns (int cols))
               (.setInitialRows (int rows)))
        _    (when dir (.setDirectory pb (str dir)))
        proc (.start pb)
        term (mk-terminal
              {:proc     proc
               :in       (.getInputStream proc)
               :out      (.getOutputStream proc)
               :screen   (atom (e/make rows cols))
               :dirty    (ui/signal 0)
               :pending? (atom false)
               :size     (atom [cols rows])
               :title    (atom "")
               :scroll   (atom 0)          ; lines scrolled up into history (0 = live)
               :sel      (atom nil)        ; [[r c] [r c]] selection in view coords, or nil
               :dragging (atom false)
               :mouse-btn  (atom nil)      ; button held while the app reports the mouse
               :mouse-cell (atom nil)      ; last cell reported for motion (dedup per cell)
               :metrics  (atom {:cw 8.0 :ch 16.0})  ; cell size in px (set during paint)
               :alt-down (atom false)      ; is Alt currently held? (to suppress the Alt+letter text-input dupe)
               :on-title on-title :on-exit on-exit :on-error on-error :on-bell on-bell
               :alive?   (atom true)})]
    (doto (Thread. #(reader-loop term)) (.setDaemon true) (.setName "humble-term") (.start))
    term))

(defn write!
  "Send bytes (a byte-array or String) to the PTY. Serialized so writes from the
  UI thread (keys, mouse reports) don't interleave with the reader thread's
  device-report writes."
  [term data]
  (when @(:alive? term)
    (try
      (let [^bytes bs (if (string? data) (.getBytes ^String data "UTF-8") data)
            ^OutputStream out (:out term)]
        (locking out (.write out bs) (.flush out)))
      (catch Throwable _))))

(defn- request-repaint!
  "Coalesced repaint: bump the dirty signal on the UI thread. Guarded so a
  doui failure (e.g. no running app during a headless render) never kills
  the reader loop — the screen atom is already updated regardless."
  [term]
  (when (compare-and-set! (:pending? term) false true)
    (try
      (app/doui
       (reset! (:pending? term) false)
       (swap! (:dirty term) inc))
      (catch Throwable _
        (reset! (:pending? term) false)))))

(defn- reader-loop [term]
  (let [in        (:in term)
        buf       (byte-array read-buffer-size)
        last-bell (volatile! 0)]                    ; loop-local: single reader thread
    (try
      (loop []
        (let [n (.read in buf)]
          (when (>= n 0)
            ;; a parse failure drops the offending chunk and notifies :on-error
            ;; rather than killing the reader loop (the parser is hardened, but
            ;; this keeps a stray bug from freezing the terminal).
            (try
              (let [chunk (Arrays/copyOf buf n)
                    out   (volatile! nil)]
                (swap! (:screen term)
                       (fn [s] (let [s (e/feed s chunk)
                                     [s2 o] (e/take-out s)]
                                 (vreset! out o) s2)))
                (when (seq @out)
                  (write! term (byte-array (map unchecked-byte @out))))
                (let [scr @(:screen term)
                      t   (:title scr)
                      bl  (long (:bell scr 0))]
                  (when (not= t @(:title term))
                    (reset! (:title term) t)
                    ((:on-title term) t))
                  (when (> bl (long @last-bell))
                    (vreset! last-bell bl)
                    ((:on-bell term) bl))))
              (catch Throwable t ((:on-error term) t)))
            (request-repaint! term)
            (recur))))
      (catch Throwable _))                        ; read error (e.g. PTY closed) — exit
    ;; :on-exit fires only when the child ended on its own — stop! flips
    ;; :alive? first, so a caller-initiated teardown doesn't look like an exit
    (let [child-exited? (compare-and-set! (:alive? term) true false)]
      (request-repaint! term)
      (when child-exited?
        ((:on-exit term) (try (.exitValue ^PtyProcess (:proc term)) (catch Throwable _ -1)))))))

(defn stop!
  "Tear the terminal down: close the PTY streams and destroy the child.
  Does not invoke `:on-exit` (that is reserved for the child exiting on its own)."
  [term]
  (reset! (:alive? term) false)
  (let [^OutputStream out (:out term)]
    (try (locking out (.close out)) (catch Throwable _)))  ; serialize with in-flight write!
  (try (.close ^InputStream (:in term)) (catch Throwable _))
  (try (.destroy ^PtyProcess (:proc term)) (catch Throwable _)))

;; --- key -> bytes ----------------------------------------------------------

(defn- ctrl? [event] (contains? (:modifiers event #{}) :control))

(def ^:private fkey-tilde   ; F5-F12 use CSI <n> ~ (16 and 22 are historically skipped)
  {:f5 15 :f6 17 :f7 18 :f8 19 :f9 20 :f10 21 :f11 23 :f12 24})

(defn- key-mod
  "The xterm modifier parameter — 1 + Shift(1) + Alt(2) + Ctrl(4) — or nil when
  the key is unmodified."
  [event]
  (let [m (:modifiers event #{})
        v (+ (if (contains? m :shift) 1 0) (if (contains? m :alt) 2 0) (if (contains? m :control) 4 0))]
    (when (pos? v) (inc v))))

(defn- key->bytes
  "Translate a special key / control combo to the bytes a terminal expects.
  Plain typed characters arrive via :text-input, not here. Modified cursor/
  function keys carry the xterm `1;<mod>` parameter (e.g. Ctrl+Left → ESC[1;5D).
  Returns a String or nil."
  [term event]
  (let [app?  (contains? (:modes @(:screen term)) :app-cursor)
        esc   (str (char 0x1b))                ; keep control bytes out of source literals
        mod   (key-mod event)
        ;; cursor/function key with final letter L: CSI 1;<mod>L when modified,
        ;; else SS3 (app mode) or CSI. The ~ keys take a leading number instead.
        cur   (fn [l] (if mod (str esc "[1;" mod l) (str esc (if app? "O" "[") l)))
        tilde (fn [n] (if mod (str esc "[" n ";" mod "~") (str esc "[" n "~")))
        ;; F1-F4 are SS3 (ESC O P…) in BOTH cursor-key modes (xterm) — the CSI
        ;; form without the 1;<mod> parameter would collide with DCH/SU/…
        ss3f  (fn [l] (if mod (str esc "[1;" mod l) (str esc "O" l)))]
    (case (:key event)
      :enter "\r"
      :backspace (str (char 0x7f))
      :tab (if (contains? (:modifiers event #{}) :shift) (str esc "[Z") "\t")
      :escape esc
      :up (cur "A") :down (cur "B") :right (cur "C") :left (cur "D")
      :home (cur "H") :end (cur "F")
      :page-up (tilde 5) :page-down (tilde 6)
      :insert (tilde 2) :delete (tilde 3)
      (:f1 :f2 :f3 :f4) (ss3f ({:f1 "P" :f2 "Q" :f3 "R" :f4 "S"} (:key event)))
      (:f5 :f6 :f7 :f8 :f9 :f10 :f11 :f12) (tilde (fkey-tilde (:key event)))
      ;; Ctrl combos below the letters: Ctrl+Space → NUL (emacs set-mark, a
      ;; common tmux prefix), Ctrl+/ → 0x1f (readline undo)
      :space (let [m (:modifiers event #{})]
               (when (contains? m :control)
                 (str (when (contains? m :alt) esc) (char 0))))
      :slash (let [m (:modifiers event #{})]
               (when (contains? m :control)
                 (str (when (contains? m :alt) esc) (char 0x1f))))
      ;; letter keys with Ctrl and/or Alt. Ctrl → control byte 0x01..0x1a;
      ;; Alt → the readline meta form (ESC-prefixed, e.g. M-b/M-f/M-d); Ctrl+Alt
      ;; → ESC + control byte. Plain letters arrive via :text-input, not here.
      ;; (Whether the platform delivers Alt+<letter> as a modified :key event —
      ;; vs a bare :text-input — is host-dependent; see dev/keyprobe.clj / `-M:probe`.)
      (let [k (:key event) m (:modifiers event #{})]
        (when (and (keyword? k) (= 1 (count (name k))))
          (let [ch0 (first (name k))]
            (when (<= (int \a) (int ch0) (int \z))
              (let [ctrl (contains? m :control)
                    alt  (contains? m :alt)
                    ctl  (char (- (int ch0) (int \a) -1))
                    ltr  (if (contains? m :shift) (Character/toUpperCase ch0) ch0)]
                (cond
                  (and ctrl alt) (str esc ctl)      ; M-C-x
                  ctrl           (str ctl)           ; C-x
                  alt            (str esc ltr)       ; M-x (readline meta)
                  :else          nil)))))))))       ; plain letter → :text-input

;; --- selection --------------------------------------------------------------
;; The selection is anchored to CONTENT — absolute line numbers (like sixel
;; images), not view rows — so scrolling after selecting (or new output
;; arriving) keeps the highlight on the text that was selected, and copy
;; extracts that text, not whatever later sat under the same screen rows.

(defn- view-top-line
  "Absolute line number of view row 0 for screen `s` at scroll offset `off`."
  ^long [s off]
  (- (long (:base s)) (min (long off) (long (e/max-scroll s)))))

(defn- sel->view
  "Convert a content-anchored selection to view coords for a given view top."
  [sel ^long top]
  (when sel (mapv (fn [[line c]] [(- (long line) top) c]) sel)))

(defn- selection-pred
  "Given a selection [[r c] [r c]] (any consistent row coords, or nil), a
  predicate (fn [r c] -> bool) marking cells inside it, in reading order."
  [sel]
  (if (nil? sel)
    (constantly false)
    (let [[a b] sel
          [[r0 c0] [r1 c1]] (if (or (< (first a) (first b))
                                    (and (= (first a) (first b)) (<= (second a) (second b))))
                              [a b] [b a])]
      (fn [r c]
        (cond
          (or (< r r0) (> r r1)) false
          (= r0 r1) (and (>= c c0) (<= c c1))
          (= r r0)  (>= c c0)
          (= r r1)  (<= c c1)
          :else     true)))))

;; --- clipboard --------------------------------------------------------------

(defn- paste! [term]
  ;; clipboard/get-text returns a ClipboardEntry map {:format :data :text} (or
  ;; nil), not a String — the text is under :text. (Guard for a String too, in
  ;; case a build returns one.)
  (when-some [txt (try (let [c (clipboard/get-text)] (if (string? c) c (:text c)))
                       (catch Throwable _ nil))]
    (let [esc      (str (char 0x1b))
          ;; newlines become CR on paste (xterm behavior) — raw-mode apps
          ;; expect the Enter byte, not LF
          txt      (-> txt (str/replace "\r\n" "\r") (str/replace "\n" "\r"))
          bracket? (contains? (:modes @(:screen term)) :bracketed-paste)]
      (if bracket?
        ;; strip any embedded end-marker so crafted clipboard content can't close
        ;; the bracket early and inject bytes the app treats as typed input
        (let [clean (str/replace txt (str esc "[201~") "")]
          (write! term (str esc "[200~" clean esc "[201~")))
        (write! term txt)))))

(defn- abs-row-cells
  "The cell row at absolute line `line` — from scrollback or the live grid —
  or nil when that line is no longer retained (or not yet written)."
  [s ^long line]
  (let [sb (:scrollback s) sbn (count sb)
        idx (- line (- (long (:base s)) sbn))]   ; index into [scrollback ++ grid]
    (cond
      (neg? idx) nil
      (< idx sbn) (nth sb idx)
      (< (- idx sbn) (:rows s)) (nth (:grid s) (- idx sbn))
      :else nil)))

(defn- selected-text [term]
  ;; extraction works in content coordinates, NOT through the current view —
  ;; copying must return the selected text even after scrolling it off-screen
  (when-some [sel @(:sel term)]
    (let [s    @(:screen term)
          pred (selection-pred sel)
          [a b] (map first sel)]
      (->> (for [line (range (min (long a) (long b)) (inc (max (long a) (long b))))
                 :let [row (abs-row-cells s line)]
                 :when row
                 :let [cells (for [c (range (count row)) :when (pred line c)]
                               (:glyph (nth row c)))]
                 :when (seq cells)]
             (str/trimr (apply str cells)))
           (str/join "\n")))))

(defn- copy! [term]
  (when-some [txt (selected-text term)]
    (when (seq txt) (try (clipboard/set-text txt) (catch Throwable _)))))

;; --- render ----------------------------------------------------------------

(defn- cursor-wide?
  "True when the cursor cell is the left half of a double-width glyph (the next
  cell in the view row is its :wide-cont spacer)."
  [view cr cc cols]
  (boolean (and (< (inc cc) cols)
                (:wide-cont (nth (nth view cr nil) (inc cc) nil)))))

(defn- cell-colors
  "Resolve [fg-argb bg-argb] for a cell, honoring reverse video and selection
  (either one inverts; both cancel — an XOR) and faint (SGR 2 dims the
  foreground), against the given theme."
  [palette theme-fg theme-bg {:keys [fg bg attrs]} selected?]
  (let [rev? (not= (contains? attrs :reverse) (boolean selected?))
        f    (argb palette (if rev? bg fg) (if rev? theme-bg theme-fg))]
    [(if (contains? attrs :faint) (dim f) f)
     (argb palette (if rev? fg bg) (if rev? theme-fg theme-bg))]))

;; One reused shaper for the whole widget (paint is single-threaded). The static
;; TextLine/make allocates + closes a Shaper on every call — wasteful in the hot
;; paint path, so shape through a shared instance instead.
(defonce ^:private ^Shaper shaper (Shaper/makeShapeDontWrapOrReorder))

;; shaped-run cache: terminal rows repeat across frames, so shaping the same
;; (text, font) through HarfBuzz every repaint is wasted work. Bounded like the
;; paint cache — at the cap it is dropped wholesale (TextLines are reclaimed by
;; Skija's cleaner) and refilled.
(def ^:private max-shaped 2048)
(defonce ^:private *shape-cache (atom {}))

(defn- shaped-line [^String text ^Font font]
  (let [k [text font]]
    (or (@*shape-cache k)
        (let [tl (.shapeLine shaper text font ShapingOptions/DEFAULT)]
          (swap! *shape-cache (fn [m] (assoc (if (>= (count m) max-shaped) {} m) k tl)))
          tl))))

(defn- draw-run
  "Shape `text` with `font` (HarfBuzz — programming ligatures form when the font
  has them) and draw it at x / baseline y in `paint`."
  [^Canvas canvas ^String text ^Font font x y ^Paint paint]
  (when (pos? (.length text))
    (.drawTextLine canvas (shaped-line text font) (float x) (float y) paint)))

(defn- paint-fn [term opts]
  ;; theme comes from render opts: :fg / :bg (default colors), :palette (the 16
  ;; base ANSI colors), and :font-path (a .ttf; a ligature font enables
  ;; ligatures). Each falls back to a built-in default.
  (let [theme-fg  (unchecked-int (:fg opts default-fg))
        theme-bg  (unchecked-int (:bg opts default-bg))
        palette   (:palette opts ansi16)
        font-px   (double (:font-size opts base-font-px))
        font-opts (select-keys opts [:font-path :font-family])]
    ;; fail at component construction, not per-cell mid-paint
    (when (< (count palette) 16)
      (throw (ex-info ":palette must have at least 16 colors" {:count (count palette)})))
    (fn [ctx ^Canvas canvas size]
      (let [scale (:scale ctx 1)
            {:keys [font cw ch baseline]} (font-metrics (* font-px scale) font-opts)
            w (:x size) h (:y size)
            cols (max 1 (long (quot w cw)))
            rows (max 1 (long (quot h ch)))]
        (reset! (:metrics term) {:cw cw :ch ch})   ; so events can map px -> cell
        (when (not= [cw ch] (:cell-px @(:screen term)))
          (swap! (:screen term) e/set-cell-px cw ch))  ; so sixels advance the cursor exactly
        ;; keep PTY + emulator sized to the visible grid
        (when (not= [cols rows] @(:size term))
          (reset! (:size term) [cols rows])
          (swap! (:screen term) e/resize rows cols)
          ;; include the pixel size — sixel clients read TIOCGWINSZ's
          ;; ws_xpixel/ws_ypixel to size their images to cells
          (try (.setWinSize ^PtyProcess (:proc term)
                            (WinSize. (int cols) (int rows)
                                      (int (* cols cw)) (int (* rows ch))))
               (catch Throwable _)))
        (let [s      @(:screen term)
              scroll @(:scroll term)
              view   (e/scrollback-view s scroll)   ; the visible window (scrollback-aware)
              sel    (sel->view @(:sel term) (view-top-line s scroll))
              in-sel? (selection-pred sel)]
          (.drawRect canvas (Rect/makeXYWH 0 0 w h) (paint-of theme-bg))
          ;; pass 1: backgrounds. pass 2: glyphs. Two passes so a double-width
          ;; glyph (drawn from its left cell, spanning ~2 cells) is never painted
          ;; over by the following cell's background rect.
          (dotimes [r (min rows (count view))]
            (let [row (nth view r) y (* r ch)]
              (dotimes [c (min cols (count row))]
                (let [[_ bgc] (cell-colors palette theme-fg theme-bg (nth row c) (in-sel? r c))]
                  (when (not= bgc theme-bg)
                    (.drawRect canvas (Rect/makeXYWH (* c cw) y cw ch) (paint-of bgc)))))))
          ;; pass 2: glyphs, grouped into runs of same-colour narrow cells and
          ;; shaped together so ligatures form. Wide chars (and blanks/spacers)
          ;; break the run; wide chars are drawn on their own.
          (dotimes [r (min rows (count view))]
            (let [row (nth view r)
                  rn  (min cols (count row))
                  y   (+ (* r ch) baseline)]
              (loop [c 0, start -1, run-fg 0, sb nil]
                (let [flush! (fn [] (when (and sb (pos? (.length ^StringBuilder sb)))
                                      (draw-run canvas (str sb) font (* start cw) y (paint-of run-fg))))]
                  (if (>= c rn)
                    (flush!)
                    (let [cell  (nth row c)
                          glyph (:glyph cell)]
                      (cond
                        (:wide-cont cell)                                   ; spacer — nothing
                        (do (flush!) (recur (inc c) -1 0 nil))
                        (and (< (inc c) rn) (:wide-cont (nth row (inc c))))  ; wide lead — drawn alone
                        (let [[f _] (cell-colors palette theme-fg theme-bg cell (in-sel? r c))]
                          (flush!)
                          (draw-run canvas glyph font (* c cw) y (paint-of f))
                          (recur (inc c) -1 0 nil))
                        (or (= " " glyph) (= "" glyph)                      ; blank — break run
                            (contains? (:attrs cell) :conceal))             ; SGR 8: bg only, no glyph
                        (do (flush!) (recur (inc c) -1 0 nil))
                        :else
                        (let [[f _] (cell-colors palette theme-fg theme-bg cell (in-sel? r c))]
                          (if (and (>= start 0) (= f run-fg))
                            (recur (inc c) start run-fg (doto ^StringBuilder sb (.append ^String glyph)))
                            (do (flush!)
                                (recur (inc c) c f (doto (StringBuilder.) (.append ^String glyph)))))))))))))
          ;; pass 3: underline OSC-8 hyperlink cells (skipped for link-free rows,
          ;; the common case — a boolean scan is far cheaper than the rect work)
          (dotimes [r (min rows (count view))]
            (let [row (nth view r)
                  uy  (float (+ (* r ch) ch -2.0))]
              (when (some :link row)
               (dotimes [c (min cols (count row))]
                (let [cell (nth row c)]
                  (when (:link cell)
                    (let [[fgc _] (cell-colors palette theme-fg theme-bg cell (in-sel? r c))]
                      (.drawRect canvas (Rect/makeXYWH (* c cw) uy cw 1.0) (paint-of fgc)))))))))
          ;; sixel images — anchored to an absolute line, so they render wherever
          ;; that line currently sits in the viewport (scrollback included). Screen
          ;; row = image-line - top-line + scroll; skip images fully off-screen.
          (let [base (long (:base s)) vh (* rows ch)]
            (doseq [{:keys [line col w h argb]} (:images s)]
              (when argb
                (let [y (* (+ (- (long line) base) scroll) ch)]
                  (when (and (> (+ y h) 0) (< y vh))
                    (.drawImage canvas (sixel-image w h argb) (float (* col cw)) (float y)))))))
          ;; cursor (block) — only at the live bottom, never while scrolled up;
          ;; two cells wide when it sits on a double-width glyph
          (when (and (zero? scroll) (contains? (:modes s) :cursor-visible))
            (let [[cr cc] (:cursor s)]
              (when (and (< cr rows) (< cc cols))
                (let [cwid (if (cursor-wide? view cr cc cols) (* 2 cw) cw)]
                  (.drawRect canvas (Rect/makeXYWH (* cc cw) (* cr ch) cwid ch)
                             (paint-of cursor-color)))))))))))

(defn- snap-to-bottom! [term]
  (when (pos? @(:scroll term)) (reset! (:scroll term) 0)))

(defn- px->cell [term x y]
  (let [{:keys [cw ch]} @(:metrics term)]
    [(long (quot (double y) ch)) (long (quot (double x) cw))]))

(defn- link-at
  "The OSC-8 hyperlink URI at pixel (x,y) in the current view, or nil."
  [term x y]
  (let [[row col] (px->cell term x y)]
    (:link (get-in (e/scrollback-view @(:screen term) @(:scroll term)) [row col]))))

(defn- shortcut? [event k]
  (and (= k (:key event))
       (contains? (:modifiers event #{}) :control)
       (contains? (:modifiers event #{}) :shift)))

;; --- mouse reporting -------------------------------------------------------
;; When the child app enables a mouse mode (DECSET 1000/1002/1003) we forward
;; events to it as escape sequences instead of doing local selection. Holding
;; Shift always bypasses this and selects locally (xterm convention).

;; Mouse-report button-code bits (xterm): the motion flag, the wheel buttons, the
;; modifier bits, the "no button" code, and the legacy value offset.
(def ^:private mouse-motion-bit   32)   ; +32 = a motion event
(def ^:private mouse-wheel-up     64)
(def ^:private mouse-wheel-down   65)
(def ^:private mouse-no-button    3)    ; motion with no button held / legacy release
(def ^:private mouse-mod-alt      8)
(def ^:private mouse-mod-ctrl     16)
(def ^:private mouse-legacy-base  32)   ; every legacy byte is value+32
(def ^:private mouse-legacy-max   223)  ; legacy coords cap (255-32)

(defn- shift? [event] (contains? (:modifiers event #{}) :shift))

(defn- app-grabs-mouse? [term]
  (let [m (:modes @(:screen term))]
    (or (contains? m :mouse) (contains? m :mouse-drag) (contains? m :mouse-any))))

(defn- mods-bits
  "Modifier bits for a mouse report — Alt and Control. Shift is the local bypass,
  so it is never present on a reported event."
  [event]
  (let [m (:modifiers event #{})]
    (+ (if (contains? m :alt) mouse-mod-alt 0) (if (contains? m :control) mouse-mod-ctrl 0))))

(defn- encode-mouse
  "One mouse report. `cb` is the button code (incl. motion/wheel + modifier
  bits); `col`/`row` are 0-based cells; `press?` picks the SGR terminator. Uses
  the SGR (1006) form when enabled, else the legacy X10 form (values +32, coords
  capped)."
  [sgr? cb col row press?]
  (let [esc (str (char 0x1b)) x (inc col) y (inc row)]
    (if sgr?
      (str esc "[<" cb ";" x ";" y (if press? "M" "m"))
      (str esc "[M" (char (+ cb mouse-legacy-base))
           (char (+ (min x mouse-legacy-max) mouse-legacy-base))
           (char (+ (min y mouse-legacy-max) mouse-legacy-base))))))

(defn- mouse-report
  "The bytes (a String) to send to the child for this mouse event, or nil when
  nothing should be sent (an unrecognized button, or a motion that didn't cross a
  cell boundary)."
  [term event]
  (let [modes (:modes @(:screen term))
        sgr?  (contains? modes :mouse-sgr)
        [row col] (px->cell term (:x event) (:y event))
        mods  (mods-bits event)]
    (case (:event event)
      :mouse-scroll
      (let [dy (:delta-y event 0)]
        (when-not (zero? dy)                          ; horizontal pan is not a wheel event
          (encode-mouse sgr? (+ (if (pos? dy) mouse-wheel-up mouse-wheel-down) mods) col row true)))

      :mouse-button
      (when-let [btn (case (:button event) :primary 0 :middle 1 :secondary 2 nil)] ; unknown → no report
        (if (:pressed? event)
          (do (reset! (:mouse-btn term) btn)
              (reset! (:mouse-cell term) [row col])   ; fresh dedup baseline for the drag
              (encode-mouse sgr? (+ btn mods) col row true))
          (do (reset! (:mouse-btn term) nil)
              (encode-mouse sgr? (+ (if sgr? btn mouse-no-button) mods) col row false)))) ; legacy release = button 3

      :mouse-move
      (let [btn  @(:mouse-btn term)
            cell [row col]]
        (when (and (not= cell @(:mouse-cell term))          ; one report per cell crossed
                   (or (and btn (contains? modes :mouse-drag))
                       (contains? modes :mouse-any)))
          (reset! (:mouse-cell term) cell)
          (encode-mouse sgr? (+ (if btn btn mouse-no-button) mouse-motion-bit mods) col row true)))

      nil)))

(defn- ascii-letter?
  "True for a single a-z/A-Z character string (the shape of an Alt+letter dup)."
  [^String t]
  (and (= 1 (.length t))
       (let [c (int (.charAt t 0))] (or (<= (int \a) c (int \z)) (<= (int \A) c (int \Z))))))

(defn- scroll-by!
  "Move the local scrollback view by `step` rows (positive = into history)."
  [term step]
  (swap! (:scroll term)
         #(-> (+ % step) (max 0) (min (e/max-scroll @(:screen term)))))
  (request-repaint! term))

(defn- abs-cell
  "The content-anchored [line col] under pixel (x,y) in the current view."
  [term x y]
  (let [s (deref (:screen term))
        [r c] (px->cell term x y)]
    [(+ r (view-top-line s @(:scroll term))) c]))

(defn- event-fn [term opts]
  (let [reporting? (:mouse-reporting? opts true)
        on-link    (:on-link opts)
        step       (:scroll-step opts default-scroll-step)]
   (fn [_ctx event]
    (if (and reporting?
             (#{:mouse-button :mouse-move :mouse-scroll} (:event event))
             (app-grabs-mouse? term)
             (not (shift? event)))
      (do (when-some [bs (mouse-report term event)]
            ;; legacy X10 reports carry raw bytes up to 0xFF — they must not be
            ;; UTF-8 expanded, so encode ISO-8859-1 (identical for the SGR form)
            (write! term (.getBytes ^String bs "ISO-8859-1")))
          true)   ; consumed by the app's mouse mode (even if this motion emitted nothing)
      (case (:event event)
      :mouse-scroll
      (let [dy (:delta-y event 0)]
        (when-not (zero? dy)                        ; ignore horizontal pans
          (if (contains? (:modes @(:screen term)) :alt-screen)
            ;; alt screen: there is no local history to show over a TUI —
            ;; send arrow keys instead (the "alternate scroll" convention),
            ;; so vim/less scroll their own content
            (let [esc  (str (char 0x1b))
                  app? (contains? (:modes @(:screen term)) :app-cursor)
                  one  (str esc (if app? "O" "[") (if (pos? dy) "A" "B"))]
              (write! term (apply str (repeat step one))))
            (scroll-by! term (if (pos? dy) step (- step)))))   ; wheel up -> into history
        true)

      :mouse-button
      (when (= :primary (:button event))
        (if (:pressed? event)
          ;; Ctrl+click on a hyperlink opens it (via :on-link); else start a selection
          (if-let [url (and on-link (ctrl? event) (link-at term (:x event) (:y event)))]
            (on-link url)
            (let [cell (abs-cell term (:x event) (:y event))]
              (reset! (:sel term) [cell cell])
              (reset! (:dragging term) true)))
          (do (reset! (:dragging term) false)
              (when-let [[a b] @(:sel term)]
                (when (= a b) (reset! (:sel term) nil)))))  ; a plain click clears
        (request-repaint! term)
        true)

      :mouse-move
      (when @(:dragging term)
        (let [cell (abs-cell term (:x event) (:y event))]
          (swap! (:sel term) (fn [[a _]] [a cell]))
          (request-repaint! term)
          true))

      :key (do
             ;; track whether Alt is held (updated on every key edge) so the
             ;; :text-input handler can drop the Alt+letter character dupe
             (reset! (:alt-down term) (contains? (:modifiers event #{}) :alt))
             (when (:pressed? event)
               (cond
                 (shortcut? event :c) (do (copy! term) true)
                 (shortcut? event :v) (do (snap-to-bottom! term) (paste! term) true)
                 ;; Shift+PageUp/Down page through local history (xterm
                 ;; convention; not sent to the app) — except on the alt
                 ;; screen, where CSI 5;2~ goes to the app as usual
                 (and (shift? event) (#{:page-up :page-down} (:key event))
                      (not (contains? (:modes @(:screen term)) :alt-screen)))
                 (let [page (max 1 (dec (:rows @(:screen term))))]
                   (scroll-by! term (if (= :page-up (:key event)) page (- page)))
                   true)
                 :else (do (snap-to-bottom! term)
                           (when-some [bs (key->bytes term event)]
                             (write! term bs) true)))))
      ;; Alt+<letter> arrives as BOTH a modified :key (→ ESC+letter above, the
      ;; readline meta) AND a bare :text-input; drop that duplicated character so
      ;; the child gets "ESC b", not "ESC b" then "b". (JWM emits both; text-input
      ;; carries no modifiers — see dev/keyprobe.clj.) The a-z/A-Z restriction is
      ;; defense-in-depth: verified via key-probe on a US-International layout that
      ;; JWM reports AltGr *without* :alt (the AltGr key is :undefined, and AltGr+q
      ;; arrives as plain :q with #{}), so AltGr never reaches the meta path and its
      ;; composed character types regardless.
      :text-input (do (snap-to-bottom! term)
                      (let [t (:text event)]
                        (when-not (and @(:alt-down term) (ascii-letter? t))
                          (write! term t)))
                      true)
      nil)))))

(defn render
  "HumbleUI component — use as `[render term opts]`. Subscribes to the term's
  dirty signal (repaints on output) and owns key/text input while focused.

  opts (all optional):
  - `:fg` / `:bg` — default foreground/background as 0xAARRGGBB ints.
  - `:palette` — a 16-element vector of RGB ints overriding the base ANSI colors
    (fewer than 16 is rejected at construction).
  - `:font-size` — cell font size in logical px (default 13; scaled by DPI).
  - `:scroll-step` — rows per mouse-wheel notch (default 3).
  - `:mouse-reporting?` (default true) — when the child app enables mouse mode
    (DECSET 1000/1002/1003), forward mouse events to it. Set false to always keep
    local selection/scrollback.
  - `:font-family` — a font family name (e.g. `\"Fira Code\"`) to select an
    installed font by name; the ergonomic way to pick a ligature font.
  - `:font-path` — a .ttf to load directly (takes precedence over `:font-family`;
    use for a bundled font not installed on the system).
  - `:on-link` `(fn [uri])` — called on **Ctrl+click** of an OSC-8 hyperlink;
    the widget underlines linked cells but leaves opening the URI to you.
  Omitted keys use the built-in dark theme / default behavior (which already
  hunts for an installed ligature family, so ligatures work with no font opt).

  Keys while focused: typing and the usual control keys go to the child;
  **Ctrl+Shift+C** copies the mouse selection, **Ctrl+Shift+V** pastes (plain
  Ctrl+C still sends ^C). **Alt+<letter>** is sent as the readline meta form
  (`Alt+b`→`ESC b`). **Shift+PageUp/PageDown** page through local history. The
  mouse selects text (drag; the selection is anchored to content, so it survives
  scrolling) and the wheel scrolls back through history — on the alt screen the
  wheel sends arrow keys instead (vim/less scroll their own content) — unless
  the app has grabbed the mouse, in which case **hold Shift** to select locally."
  [term opts]
  @(:dirty term)
  [ui/focusable {}
   [ui/canvas {:on-paint (paint-fn term opts)
               :on-event (event-fn term opts)}]])

(defn window-event-handler
  "An `ui/window` `:on-event` handler that forwards keys HumbleUI's
  FocusController steals from a focused terminal — currently **Tab**. The
  controller consumes Tab for focus traversal *before* it reaches the widget, so
  Tab-completion / indent would never reach the child. The window's `:on-event`
  fires ahead of the app node, so routing Tab here fixes it:

      (ui/window {:on-event (term/window-event-handler t)} root)

  Limits (be honest about them): HumbleUI's window ignores the `:on-event`
  return value and ALWAYS dispatches the event to the app afterwards, so this
  handler cannot stop the FocusController from also acting on Tab. With a single
  focusable (the demo, a terminal-only window) that is fine — the focus move is
  a no-op. In a **multi-focusable** app, a `focused?` thunk stops the terminal
  from swallowing Tab while unfocused, but while it IS focused Tab will both
  reach the child *and* move focus away; hosts that need both behaviors must
  manage focus themselves (there is no consume hook at this layer)."
  ([term] (window-event-handler term nil))
  ([term focused?]
   (fn [_window event]
     (when (and (= :key (:event event)) (= :tab (:key event)) (:pressed? event)
                (or (nil? focused?) (focused?)))
       (write! term (if (contains? (:modifiers event #{}) :shift)
                      (str (char 0x1b) "[Z")     ; shift-tab → back-tab (CSI Z)
                      "\t"))))))
