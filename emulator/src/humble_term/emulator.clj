(ns humble-term.emulator
  "A clean-room VT100/xterm terminal emulator: a PURE state machine that
  turns a PTY byte stream into a screen model. No IO, no threads, no
  rendering — `(feed screen bytes) -> screen`.

  Implemented solely from public specifications (ECMA-48, the DEC VT
  manuals, xterm's ctlseqs, and the well-known Williams parser state
  diagram). No terminal-emulator source was consulted.

  Screen model:
    {:rows n :cols n
     :cursor [row col]                 ; 0-based
     :pen {:fg c :bg c :attrs #{…}}    ; c = :default | 0-255 | [r g b]
     :grid [[cell …] …]                ; rows of cells
     :cell {:glyph \"x\" :fg c :bg c :attrs #{:bold :underline :reverse …}}
     ;; cells may also carry :link (the OSC-8 URI), :wrap (last cell of a
     ;; soft-wrapped row — resize rejoins on it), and :wide-cont (the spacer
     ;; half of a double-width glyph)
     :scroll-top t :scroll-bot b       ; scroll region, inclusive
     :modes #{:autowrap :cursor-visible :alt-screen :app-cursor …}
     :pending-wrap bool                ; deferred (VT) end-of-line wrap
     :tabs #{…} :saved {…} :scrollback [row …] :title s
     :parser {…} :out [byte …]}        ; :out = bytes to send back to the PTY"
  (:require [clojure.string :as str]))

;; --- model ------------------------------------------------------------------

(def default-pen {:fg :default :bg :default :attrs #{}})

(def ^:private default-scrollback-max 1000)   ; lines of history retained by `make`

;; Bounds on parser state so untrusted output can't overflow or exhaust memory
;; (a terminal parses whatever the child writes). Params saturate rather than
;; grow; the OSC string is length-capped.
(def ^:private max-param  65535)     ; per-parameter value cap (xterm-like)
(def ^:private max-params 256)       ; CSI parameter-list length cap
(def ^:private max-osc    4096)      ; OSC string length cap
(def ^:private max-inter  8)         ; intermediate-byte cap (the spec needs ≤ 2)
;; Note the interplay with the sixel dimension caps below: an uncompressed
;; sixel payload of max-dcs bytes encodes ~6M pixels, so 4096×4096 is reachable
;; only via run-length repeats — tighten either cap with the other in mind.
(def ^:private max-dcs    (* 1024 1024)) ; DCS/sixel payload length cap (images are large)
(def ^:private max-cell-glyph 32)    ; chars per cell glyph (base + combining marks)
(def ^:private replacement "�") ; U+FFFD, for undecodable bytes/code points

(defn- blank
  ([] (blank :default))
  ([bg] {:glyph " " :fg :default :bg bg :attrs #{}}))

(defn- blank-row [cols bg] (vec (repeat cols (blank bg))))

(defn make
  "A fresh screen of rows×cols, retaining `scrollback-max` lines of history
  (default 1000)."
  ([rows cols] (make rows cols default-scrollback-max))
  ([rows cols scrollback-max]
   (let [rows (max 1 rows) cols (max 1 cols)]
     {:rows rows :cols cols
      :cursor [0 0]
      :pen default-pen
      :grid (vec (repeat rows (blank-row cols :default)))
      :scroll-top 0 :scroll-bot (dec rows)
      :saved nil
      :modes #{:autowrap :cursor-visible}
      :pending-wrap false
      :tabs (into (sorted-set) (range 8 cols 8))
      :alt nil                       ; saved {:grid :cursor :pen} while in alt-screen
      :scrollback [] :scrollback-max (max 0 scrollback-max)
      :g [:ascii :ascii :ascii :ascii] ; G0..G3 charset designations
      :gl 0                            ; which G-slot is invoked into GL (SI=0, SO=1)
      :link nil                        ; current OSC-8 hyperlink URI (tags printed cells)
      :images []                       ; sixel images: {:line :col :w :h :argb}, :line absolute
      :base 0                          ; absolute line number of grid row 0 (grows as lines
                                       ; scroll off the top) — images anchor to it
      :cell-px nil                     ; [w h] font cell size in px, set by the widget so a
                                       ; sixel can advance the cursor ceil(img-h/cell-h) rows
      :title ""
      :bell 0                          ; BEL count — a renderer can watch it to surface the bell
      ;; :osc accumulates raw bytes (ints) and is UTF-8-decoded at dispatch, so
      ;; non-ASCII titles/URIs survive; :dcs stays chars (sixel is ASCII).
      :parser {:state :ground :params [] :cur nil :priv nil :inter [] :osc [] :dcs []
               :utf-need 0 :utf-cp 0 :utf-min 0}
      :out []})))

(defn- clamp [v lo hi] (max lo (min hi v)))
(defn- crow [s] (nth (:cursor s) 0))
(defn- ccol [s] (nth (:cursor s) 1))

(defn- move
  "Absolute cursor move, clamped, clearing pending-wrap."
  [s r c]
  (assoc s :cursor [(clamp r 0 (dec (:rows s))) (clamp c 0 (dec (:cols s)))]
           :pending-wrap false))

(defn- set-cell [s r c cell] (assoc-in s [:grid r c] cell))

;; --- sixel image lifetime ---------------------------------------------------
;; Images anchor to an absolute line (:line). They live as long as that line is
;; still reachable — on screen or within retained scrollback — and are bounded
;; by a total-pixel byte budget (a 10×10 icon and a full-screen render no longer
;; count the same, the way a flat count would).

(def ^:private max-image-bytes (* 64 1024 1024)) ; total sixel pixel budget (~64 MB)

(defn- image-bytes ^long [img] (* 4 (long (:w img)) (long (:h img))))

(defn- evict-images
  "Drop images whose anchor line has scrolled out of retained history, then, if
  still over the pixel budget, drop oldest-first until under it. The budget can
  be overridden per-screen via `:image-budget` (mainly so the policy is testable
  without allocating tens of MB)."
  [s]
  (let [budget (long (:image-budget s max-image-bytes))
        oldest (- (long (:base s)) (count (:scrollback s))) ; oldest reachable line
        live   (filterv #(>= (long (:line %)) oldest) (:images s))]
    (assoc s :images
           (loop [imgs live, tot (reduce + 0 (map image-bytes live))]
             (if (and (> tot budget) (seq imgs))
               (recur (subvec imgs 1) (- tot (image-bytes (nth imgs 0))))
               imgs)))))

(defn- image-rows
  "Grid rows an image spans: ceil(h / cell-height) when the cell size is known,
  else 1 (the anchor row)."
  ^long [s img]
  (let [ch (some-> (:cell-px s) (nth 1) long)]
    (if (and ch (pos? ch)) (max 1 (quot (+ (long (:h img)) (dec ch)) ch)) 1)))

(defn- drop-images-in-rows
  "Remove images whose row span intersects grid rows [r0, r1] inclusive — how an
  erase clears the graphics under it (xterm removes images the erase touches)."
  [s r0 r1]
  (let [a (+ (long (:base s)) (long r0)) b (+ (long (:base s)) (long r1))]
    (update s :images
            (fn [imgs]
              (filterv #(let [l0 (long (:line %)) l1 (+ l0 (dec (image-rows s %)))]
                          (or (< l1 a) (> l0 b)))
                       imgs)))))

;; --- scrolling --------------------------------------------------------------

(defn- scroll-up
  "Move region [top,bot] up by n, blank the bottom n rows. When the region is
  the whole primary screen AND `allow-scrollback?` (the default — true for a
  genuine top-of-screen scroll, false for region ops like DL), the lines pushed
  off the top go to scrollback."
  ([s n] (scroll-up s n true))
  ([s n allow-scrollback?]
   (let [{:keys [grid scroll-top scroll-bot cols pen rows]} s
         h (inc (- scroll-bot scroll-top))
         n (clamp n 0 h)]
     (if (zero? n)
       s
       (let [region (subvec grid scroll-top (inc scroll-bot))
             off    (subvec region 0 n)
             kept   (subvec region n)
             fill   (vec (repeat n (blank-row cols (:bg pen))))
             grid'  (into (into (subvec grid 0 scroll-top) (into kept fill))
                          (subvec grid (inc scroll-bot)))
             whole? (and allow-scrollback? (zero? scroll-top) (= scroll-bot (dec rows)))
             alt?   (contains? (:modes s) :alt-screen)
             full?  (and whole? (not alt?))]
         (cond-> (assoc s :grid grid')
           full? (-> (update :base + n)          ; the top row's absolute line advances
                     ;; trim with slack (not on every line) — an exact trim
                     ;; rebuilds the whole vector per scrolled line during bulk
                     ;; output; the ≤64 extra retained lines are harmless.
                     (update :scrollback
                             (fn [sb]
                               (let [sb'  (into sb off)
                                     smax (long (:scrollback-max s))]
                                 (cond
                                   (zero? smax) []
                                   (> (count sb') (+ smax 64)) (vec (take-last smax sb'))
                                   :else sb'))))
                     evict-images)
           ;; the alt screen has no scrollback and a fixed :base, so images
           ;; drawn on it track a full-screen scroll by shifting their anchor;
           ;; anything pushed above the top is gone (no history to live in).
           (and whole? alt?)
           (update :images (fn [imgs]
                             (filterv #(>= (long (:line %)) (long (:base s)))
                                      (mapv #(update % :line - n) imgs))))))))))

(defn- scroll-down
  "Move region [top,bot] down by n, blank the top n rows (no scrollback)."
  [s n]
  (let [{:keys [grid scroll-top scroll-bot cols pen]} s
        h (inc (- scroll-bot scroll-top))
        n (clamp n 0 h)]
    (if (zero? n)
      s
      (let [region (subvec grid scroll-top (inc scroll-bot))
            kept   (subvec region 0 (- h n))
            fill   (vec (repeat n (blank-row cols (:bg pen))))
            grid'  (into (into (subvec grid 0 scroll-top) (into fill kept))
                         (subvec grid (inc scroll-bot)))
            s      (assoc s :grid grid')]
        ;; mirror scroll-up: alt-screen images ride a full-screen scroll-down
        (if (and (contains? (:modes s) :alt-screen)
                 (zero? scroll-top) (= scroll-bot (dec (:rows s))))
          (update s :images
                  (fn [imgs]
                    (filterv #(< (long (:line %)) (+ (long (:base s)) (:rows s)))
                             (mapv #(update % :line + n) imgs))))
          s)))))

(defn- line-feed
  "Cursor down one row; scroll the region if already at its bottom. When the
  cursor is outside (below) the region, move down but stay on-screen."
  [s]
  (if (= (crow s) (:scroll-bot s))
    (scroll-up s 1)
    (assoc s :cursor [(min (inc (crow s)) (dec (:rows s))) (ccol s)] :pending-wrap false)))

(defn- reverse-index
  "Cursor up one row; scroll the region down if at its top. When the cursor is
  outside (above) the region, move up but stay on-screen."
  [s]
  (if (= (crow s) (:scroll-top s))
    (scroll-down s 1)
    (assoc s :cursor [(max (dec (crow s)) 0) (ccol s)] :pending-wrap false)))

(defn- carriage-return [s] (assoc s :cursor [(crow s) 0] :pending-wrap false))

;; DECSC/DECRC (and SCOSC/SCORC) save/restore the cursor together with the pen,
;; the charset designations, and the deferred-wrap flag — not just the position.
(defn- save-cursor [s]
  (assoc s :saved (select-keys s [:cursor :pen :g :gl :pending-wrap])))

(defn- restore-cursor [s]
  (if-some [sv (:saved s)]
    ;; clamp the restored position — a resize may have shrunk the screen since
    ;; the save, and an out-of-bounds cursor corrupts the next print
    (let [m (merge s sv)
          [r c] (:cursor m)]
      (assoc m :cursor [(clamp r 0 (dec (:rows s))) (clamp c 0 (dec (:cols s)))]))
    (assoc s :cursor [0 0] :pen default-pen :pending-wrap false)))  ; no save → home + defaults (DEC)

;; --- character width --------------------------------------------------------
;; A terminal cell is one column wide, but Unicode has zero-width (combining)
;; and double-width (East Asian, emoji) characters. Widths are derived from the
;; public Unicode East Asian Width property + general categories — no port.

(def ^:private wide-ranges
  "Code-point ranges that occupy two cells (East Asian Wide/Fullwidth + the
  common emoji blocks) — the same set wcwidth treats as width 2."
  [[0x1100 0x115F]    ; Hangul Jamo
   [0x2329 0x232A]    ; angle brackets
   [0x2E80 0x303E]    ; CJK radicals · Kangxi · CJK symbols
   [0x3041 0x33FF]    ; Hiragana · Katakana · … · CJK compat
   [0x3400 0x4DBF]    ; CJK Unified Ext A
   [0x4E00 0x9FFF]    ; CJK Unified
   [0xA000 0xA4CF]    ; Yi
   [0xA960 0xA97F]    ; Hangul Jamo Extended-A
   [0xAC00 0xD7A3]    ; Hangul Syllables
   [0xF900 0xFAFF]    ; CJK Compatibility Ideographs
   [0xFE10 0xFE19]    ; Vertical forms
   [0xFE30 0xFE6F]    ; CJK Compatibility / small forms
   [0xFF00 0xFF60]    ; Fullwidth forms
   [0xFFE0 0xFFE6]    ; Fullwidth signs
   [0x1F000 0x1F02F]  ; Mahjong
   [0x1F300 0x1FAFF]  ; emoji & pictographs
   [0x20000 0x3FFFD]]) ; CJK Unified Ext B+

(def ^:private zero-width-cats
  "Unicode general categories that render with no advance: non-spacing mark (Mn),
  enclosing mark (Me), and format (Cf — ZWJ, ZWNJ, directional marks, …)."
  (set (map int [Character/NON_SPACING_MARK Character/ENCLOSING_MARK Character/FORMAT])))

(defn- char-width
  "Cells a code point occupies: 0 (combining/zero-width), 2 (wide), else 1.
  ASCII/Latin (the hot path) returns in one comparison; the linear range scan
  below runs only for code points >= 0x300 (CJK/emoji/symbols), a cold path where
  ~17 comparisons are cheaper than the complexity of a sorted/binary lookup."
  ^long [^long cp]
  (cond
    (< cp 0xa0) 1                                     ; ASCII + C1 fast path
    (= cp 0xad) 0                                     ; SOFT HYPHEN (Cf) — the one zero-width point < 0x300
    (< cp 0x300) 1                                    ; rest of Latin-1/Extended: width 1 (no wide/combining)
    (contains? zero-width-cats (Character/getType (int cp))) 0
    (some (fn [[lo hi]] (<= (long lo) cp (long hi))) wide-ranges) 2  ; cold path — linear scan is intentional
    :else 1))

;; --- charsets (DEC graphics + national replacement sets) --------------------
;; A designated non-ASCII charset (ESC ( ) * + <f>, invoked via SI/SO) remaps a
;; handful of ASCII positions. DEC Special Graphics gives box-drawing; the
;; National Replacement Character Sets (NRCS) are the pre-Unicode way 7-bit
;; terminals produced accented letters. All tables are the public DEC VT220 sets.

(def ^:private dec-graphics
  {\_ " " \` "◆" \a "▒" \b "␉" \c "␌" \d "␍" \e "␊" \f "°" \g "±" \h "␤"
   \i "␋" \j "┘" \k "┐" \l "┌" \m "└" \n "┼" \o "⎺" \p "⎻" \q "─" \r "⎼"
   \s "⎽" \t "├" \u "┤" \v "┴" \w "┬" \x "│" \y "≤" \z "≥" \{ "π" \| "≠"
   \} "£" \~ "·"})

(def ^:private nrcs
  "National Replacement Character Sets — each remaps only the ASCII positions
  listed; everything else stays US-ASCII. From the DEC VT220 NRCS tables,
  cross-checked against the documented reference set (Wikipedia's DEC NRCS table)."
  {:uk               {\# "£"}
   :french           {\# "£" \@ "à" \[ "°" \\ "ç" \] "§" \{ "é" \| "ù" \} "è" \~ "¨"}
   :german           {\@ "§" \[ "Ä" \\ "Ö" \] "Ü" \{ "ä" \| "ö" \} "ü" \~ "ß"}
   :italian          {\# "£" \@ "§" \[ "°" \\ "ç" \] "é" \` "ù" \{ "à" \| "ò" \} "è" \~ "ì"}
   :spanish          {\# "£" \@ "§" \[ "¡" \\ "Ñ" \] "¿" \{ "°" \| "ñ" \} "ç"}
   :swedish          {\@ "É" \[ "Ä" \\ "Ö" \] "Å" \^ "Ü" \` "é" \{ "ä" \| "ö" \} "å" \~ "ü"}
   :finnish          {\[ "Ä" \\ "Ö" \] "Å" \^ "Ü" \` "é" \{ "ä" \| "ö" \} "å" \~ "ü"}
   :norwegian-danish {\[ "Æ" \\ "Ø" \] "Å" \{ "æ" \| "ø" \} "å"}
   :swiss            {\# "ù" \@ "à" \[ "é" \\ "ç" \] "ê" \^ "î" \_ "è" \` "ô" \{ "ä" \| "ö" \} "ü" \~ "û"}
   :french-canadian  {\@ "à" \[ "â" \\ "ç" \] "ê" \^ "î" \` "ô" \{ "é" \| "ù" \} "è" \~ "û"}
   :dutch            {\# "£" \@ "¾" \[ "ĳ" \\ "½" \] "|" \{ "¨" \| "ƒ" \} "¼" \~ "´"}})

(def ^:private charset-finals
  "The designation final byte → charset keyword (US-ASCII / DEC graphics / NRCS)."
  {\0 :dec-graphics \B :ascii
   \A :uk \R :french \K :german \Y :italian \Z :spanish
   \H :swedish \7 :swedish \5 :finnish \C :finnish
   \E :norwegian-danish \6 :norwegian-danish
   \= :swiss \Q :french-canadian \9 :french-canadian \4 :dutch})

(defn- charset-table [cs]
  (case cs :ascii nil :dec-graphics dec-graphics (nrcs cs)))

(defn- charset-translate
  "Map a single ASCII glyph through the active charset (GL). UTF-8 (length > 1,
  and any code point the table doesn't list) passes through untouched."
  [s ^String g]
  (let [cs (nth (:g s) (:gl s))]
    (if (= cs :ascii)                          ; hot path — no lookup for plain ASCII
      g
      (let [table (charset-table cs)]
        (if (and table (= 1 (.length g))) (or (table (.charAt g 0)) g) g)))))

;; --- printing ---------------------------------------------------------------

(declare insert-chars)   ; defined below (insert/delete); used by put-glyph for IRM

(defn- put-glyph
  "Print a grapheme (a single code point's String) at the cursor, honoring the
  active charset, the deferred wrap, autowrap, and the character's display width.
  Zero-width marks attach to the preceding cell; double-width characters occupy
  two cells (the second a `:wide-cont` spacer) and never straddle a wrap."
  [s g]
  (let [g (charset-translate s g)
        w (char-width (.codePointAt ^String g 0))]
    (if (zero? w)
      ;; combining mark → append to the base cell; don't move the cursor
      (let [[r c] (:cursor s)
            base (cond (:pending-wrap s) (dec (:cols s)) (pos? c) (dec c) :else -1)
            base (if (and (>= base 1) (:wide-cont (get-in s [:grid r base]))) (dec base) base)]
        (if (>= base 0)
          ;; cap the cluster length so a combining-mark flood can't grow one
          ;; cell's glyph without bound (a state-growth DoS like the OSC cap)
          (update-in s [:grid r base]
                     #(if (< (.length ^String (:glyph %)) max-cell-glyph)
                        (update % :glyph str g)
                        %))
          s))
      (let [autowrap? (contains? (:modes s) :autowrap)
            s (if (and (:pending-wrap s) autowrap?)
                ;; mark the row we're leaving as soft-wrapped (last cell), so
                ;; resize can rejoin it — the flag rides along in the cell data
                (-> s (update-in [:grid (crow s) (dec (:cols s))] assoc :wrap true)
                      (assoc :pending-wrap false) carriage-return line-feed)
                (assoc s :pending-wrap false))
            [r c] (:cursor s)
            cols  (:cols s)
            pen   (:pen s)]
        (cond
          (and (= w 2) (= c (dec cols)) autowrap? (>= cols 2))
          (recur (-> s carriage-return line-feed) g)   ; a wide char won't fit → wrap first

          ;; autowrap off (or a 1-col screen): a wide char that can't fit at the
          ;; last column is not displayed — writing it would overwrite its own
          ;; lead with the spacer and leave an orphan (xterm discards it too)
          (and (= w 2) (= c (dec cols)))
          s

          :else
          (let [lk   (:link s)
                ;; IRM (insert mode): open w cells at the cursor before writing,
                ;; shifting the rest of the row right (DCH's inverse).
                s    (if (contains? (:modes s) :insert) (insert-chars s w) s)
                base {:glyph g :fg (:fg pen) :bg (:bg pen) :attrs (:attrs pen)}
                cell (cond-> base lk (assoc :link lk))
                s    (set-cell s r c cell)
                s    (if (= w 2)
                       (set-cell s r (min (inc c) (dec cols))
                                 (cond-> {:glyph "" :fg (:fg pen) :bg (:bg pen) :attrs (:attrs pen) :wide-cont true}
                                   lk (assoc :link lk)))
                       s)
                last-col (+ c (dec w))]           ; rightmost cell this glyph wrote
            (if (< last-col (dec cols))
              (assoc s :cursor [r (inc last-col)])
              (assoc s :cursor [r last-col] :pending-wrap true))))))))   ; ended at the last column → defer

;; --- wide-char healing ------------------------------------------------------
;; Cell-wise row edits (ICH/DCH/ECH/erase) can split a double-width char and its
;; :wide-cont spacer. `heal-row` blanks whichever half is left orphaned so the
;; row never renders a dangling spacer or a lead with nothing under its right cell.

(defn- wide-lead? [cell]
  (let [g (:glyph cell)]
    (and cell (not (:wide-cont cell)) (seq g) (not= " " g)
         (= 2 (char-width (.codePointAt ^String g 0))))))

(defn- heal-row [row bg]
  (vec (map-indexed
        (fn [i cell]
          (cond
            (and (:wide-cont cell) (not (wide-lead? (nth row (dec i) nil))))  ; spacer with no lead
            (blank bg)
            (and (wide-lead? cell) (not (:wide-cont (nth row (inc i) nil))))  ; lead with no spacer
            (blank bg)
            :else cell))
        row)))

;; --- erasing ----------------------------------------------------------------

(defn- erase-cells
  "Blank cells in row r from col a to col b inclusive (current bg)."
  [s r a b]
  (let [bg (:bg (:pen s)) last-col (dec (:cols s)) a* (max 0 a) b* (min last-col b)]
    (update-in s [:grid r]
               (fn [row]
                 (let [erased (reduce (fn [row c] (assoc row c (blank bg))) row (range a* (inc b*)))]
                   ;; a full-row erase can't split a wide pair, so skip the heal pass
                   (if (and (<= a* 0) (>= b* last-col)) erased (heal-row erased bg)))))))

(defn- erase-line [s mode]
  (let [r (crow s) last (dec (:cols s)) c (ccol s)]
    (case (int mode)
      0 (erase-cells s r c last)
      1 (erase-cells s r 0 c)
      2 (erase-cells s r 0 last)
      s)))

(defn- blank-rows [s a b]
  (reduce (fn [s r] (erase-cells s r 0 (dec (:cols s)))) s
          (range (max 0 a) (inc (min (dec (:rows s)) b)))))

(defn- erase-display [s mode]
  ;; every display erase also removes the sixel images whose rows it touches
  ;; (row-granular, like xterm's erase-removes-graphics behavior)
  (let [r (crow s) last-row (dec (:rows s))]
    (case (int mode)
      0 (-> s (erase-line 0) (blank-rows (inc r) last-row) (drop-images-in-rows r last-row))
      1 (-> s (blank-rows 0 (dec r)) (erase-line 1) (drop-images-in-rows 0 r))
      ;; ED 2 clears the whole screen — images fully inside scrollback survive;
      ;; anything whose span still touches the screen goes.
      2 (-> (blank-rows s 0 last-row) (drop-images-in-rows 0 last-row))
      ;; ED 3 clears saved lines only (not the visible screen); evict the images
      ;; that just became unreachable in the emptied scrollback.
      3 (-> (assoc s :scrollback []) evict-images)
      s)))

(defn- erase-chars [s n]                 ; ECH: blank n cells from cursor
  (let [r (crow s) c (ccol s)]
    (erase-cells s r c (+ c (dec (max 1 n))))))

;; --- insert / delete --------------------------------------------------------

(defn- insert-chars [s n]                ; ICH: shift row right from cursor
  (let [r (crow s) c (ccol s) cols (:cols s) n (clamp n 0 (- cols c)) bg (:bg (:pen s))]
    (update-in s [:grid r]
               (fn [row]
                 (let [head (subvec row 0 c)
                       body (subvec row c (- cols n))]
                   (heal-row (into (into head (repeat n (blank bg))) body) bg))))))

(defn- delete-chars [s n]                ; DCH: shift row left from cursor
  (let [r (crow s) c (ccol s) cols (:cols s) n (clamp n 0 (- cols c)) bg (:bg (:pen s))]
    (update-in s [:grid r]
               (fn [row]
                 (let [head (subvec row 0 c)
                       tail (subvec row (+ c n))]
                   (heal-row (into (into head tail) (repeat n (blank bg))) bg))))))

(defn- insert-lines [s n]                ; IL: at/below cursor within region
  (if (<= (:scroll-top s) (crow s) (:scroll-bot s))
    (let [saved-top (:scroll-top s)]
      (-> s (assoc :scroll-top (crow s)) (scroll-down n) (assoc :scroll-top saved-top)
            (assoc :cursor [(crow s) 0] :pending-wrap false)))
    s))

(defn- delete-lines [s n]                ; DL
  (if (<= (:scroll-top s) (crow s) (:scroll-bot s))
    (let [saved-top (:scroll-top s)]
      ;; a region op — the removed lines are discarded, never sent to scrollback
      (-> s (assoc :scroll-top (crow s)) (scroll-up n false) (assoc :scroll-top saved-top)
            (assoc :cursor [(crow s) 0] :pending-wrap false)))
    s))

;; --- tabs -------------------------------------------------------------------

(defn- tab-forward [s]
  (let [c (ccol s) cols (:cols s)
        nc (or (first (subseq (:tabs s) > c)) (dec cols))]
    (assoc s :cursor [(crow s) (min nc (dec cols))] :pending-wrap false)))

;; --- SGR (colors + attributes) ----------------------------------------------

(defn- sgr [s params]
  (loop [pen (:pen s) ps (seq (if (empty? params) [0] params))]
    (if (nil? ps)
      (assoc s :pen pen)
      (let [p (int (first ps))]
        (cond
          (= p 0)  (recur default-pen (next ps))
          (= p 1)  (recur (update pen :attrs conj :bold) (next ps))
          (= p 2)  (recur (update pen :attrs conj :faint) (next ps))
          (= p 3)  (recur (update pen :attrs conj :italic) (next ps))
          (= p 4)  (recur (update pen :attrs conj :underline) (next ps))
          (= p 5)  (recur (update pen :attrs conj :blink) (next ps))
          (= p 7)  (recur (update pen :attrs conj :reverse) (next ps))
          (= p 8)  (recur (update pen :attrs conj :conceal) (next ps))
          (= p 9)  (recur (update pen :attrs conj :strike) (next ps))
          (= p 22) (recur (update pen :attrs #(disj % :bold :faint)) (next ps)) ; 22 = normal intensity
          (= p 23) (recur (update pen :attrs disj :italic) (next ps))
          (= p 24) (recur (update pen :attrs disj :underline) (next ps))
          (= p 25) (recur (update pen :attrs disj :blink) (next ps))
          (= p 27) (recur (update pen :attrs disj :reverse) (next ps))
          (= p 28) (recur (update pen :attrs disj :conceal) (next ps))
          (= p 29) (recur (update pen :attrs disj :strike) (next ps))
          (<= 30 p 37) (recur (assoc pen :fg (- p 30)) (next ps))
          (= p 39) (recur (assoc pen :fg :default) (next ps))
          (<= 40 p 47) (recur (assoc pen :bg (- p 40)) (next ps))
          (= p 49) (recur (assoc pen :bg :default) (next ps))
          (<= 90 p 97)   (recur (assoc pen :fg (+ 8 (- p 90))) (next ps))
          (<= 100 p 107) (recur (assoc pen :bg (+ 8 (- p 100))) (next ps))
          ;; 38/48 extended color: ;5;n (256) or ;2;r;g;b (truecolor)
          (or (= p 38) (= p 48))
          (let [k (if (= p 38) :fg :bg) mode (some-> (fnext ps) int)
                c8 (fn [i] (clamp (int (nth ps i 0)) 0 255))]  ; guard out-of-range values
            (cond
              (= mode 5) (recur (assoc pen k (c8 2)) (nnext (next ps)))
              (= mode 2) (recur (assoc pen k [(c8 2) (c8 3) (c8 4)]) (nthnext ps 5))
              :else (recur pen (next ps))))
          :else (recur pen (next ps)))))))

;; --- modes (DECSET/DECRST, private '?') -------------------------------------

(def ^:private dec-modes
  {1 :app-cursor, 6 :origin, 7 :autowrap, 25 :cursor-visible, 2004 :bracketed-paste,
   1000 :mouse, 1002 :mouse-drag, 1003 :mouse-any, 1006 :mouse-sgr})

(defn- origin? [s] (contains? (:modes s) :origin))

(defn- home
  "Cursor to the home position — the screen top, or the scroll-region top under
  origin mode (DECOM)."
  [s]
  (assoc s :cursor [(if (origin? s) (:scroll-top s) 0) 0] :pending-wrap false))

(defn- cup
  "Absolute cursor move for CUP/HVP/VPA. Under origin mode, `r` (0-based) is
  relative to the scroll-region top and clamps within the region."
  [s r c]
  (if (origin? s)
    (assoc s :cursor [(clamp (+ (:scroll-top s) r) (:scroll-top s) (:scroll-bot s))
                      (clamp c 0 (dec (:cols s)))]
             :pending-wrap false)
    (move s r c)))

(defn- enter-alt [s]
  (if (contains? (:modes s) :alt-screen)
    s
    ;; the alt screen has its own (empty) image layer — primary-screen sixels are
    ;; saved and hidden so they don't render over a TUI, and restored on exit.
    (-> s (assoc :alt {:grid (:grid s) :cursor (:cursor s) :pen (:pen s)
                       :g (:g s) :gl (:gl s) :images (:images s)}
                 :grid (vec (repeat (:rows s) (blank-row (:cols s) :default)))
                 :images [])
          (update :modes conj :alt-screen)
          (move 0 0))))

(defn- exit-alt
  "Leave the alt screen. `restore-cursor?` distinguishes 1049 (which bundles a
  DECSC-style save — cursor, pen, charsets come back) from plain 1047 (screen
  switch only; the cursor and pen stay where the alt session left them)."
  ([s] (exit-alt s true))
  ([s restore-cursor?]
   (if-some [a (:alt s)]
     (-> (if restore-cursor?
           (assoc s :cursor (:cursor a) :pen (:pen a) :g (:g a) :gl (:gl a))
           s)
         (assoc :grid (:grid a) :images (:images a) :alt nil)
         (update :modes disj :alt-screen)
         (assoc :pending-wrap false))
     s)))

(defn- set-mode [s params set? priv?]
  (reduce
   (fn [s p]
     (let [p (int p)]
       (cond
         (and priv? (= p 1049)) (if set? (enter-alt s) (exit-alt s))
         (and priv? (= p 1047)) (if set? (enter-alt s) (exit-alt s false))  ; alt-screen only — no cursor restore
         (and priv? (= p 1048)) (if set? (save-cursor s) (restore-cursor s)) ; save/restore cursor
         (and priv? (contains? dec-modes p))
         (update s :modes (if set? conj disj) (dec-modes p))
         (and (not priv?) (= p 4)) (update s :modes (if set? conj disj) :insert) ; IRM (insert mode)
         :else s)))
   s params))

;; --- responses (device reports) ---------------------------------------------

(defn- respond [s ^String bytes]
  (update s :out into (map #(bit-and (int %) 0xff) bytes)))

(defn- osc-dispatch
  "Apply a completed OSC string. 0/2 set the window title; 8 sets/clears the
  current hyperlink (`OSC 8 ; params ; URI` — an empty URI clears it, so
  subsequently printed cells carry `:link` while a URI is active)."
  [s osc]
  (cond
    (re-find #"^[02];" osc) (assoc s :title (subs osc 2))
    (re-find #"^8;"    osc) (let [rest (subs osc 2)                 ; "params;uri"
                                  i    (str/index-of rest ";")
                                  uri  (if i (subs rest (inc i)) "")]
                              (assoc s :link (when (seq uri) uri)))
    :else s))

;; --- sixel graphics (DCS ... q ... ST) --------------------------------------
;; Pure decode: a sixel payload -> {:w :h :argb} where :argb is an int-array of
;; 0xAARRGGBB pixels (0 = transparent). No rendering — the widget blits the
;; pixels with Skija. Pure + array-only, so it runs in babashka too.
;;
;; Untrusted-input bounds (a terminal decodes whatever the child writes): every
;; numeric param saturates, and the decoded image is clamped to max-sixel-w ×
;; max-sixel-h. That bounds the decode loop, the pixel map, the int-array, and
;; the cursor advance — a small payload (`!999999999~`) can't hang or OOM. The
;; height cap also keeps the packed y below 20 bits, so the key never overflows.

(def ^:private max-sixel-int 1000000)  ; saturating cap for sixel numeric params (repeat/colour)
(def ^:private max-sixel-w   4096)     ; hard cap on decoded width  (bounds loop + allocation)
(def ^:private max-sixel-h   4096)     ; hard cap on decoded height (also keeps packed y < 2^20)

(defn- sixel-int
  "Read consecutive decimal digits at index i -> [value next-index]. The value
  saturates at `max-sixel-int` so a long digit run can't overflow or request an
  unbounded repeat."
  [^String s i]
  (let [n (.length s)]
    (loop [j i, v 0]
      (if (and (< j n) (<= 48 (int (.charAt s j)) 57))
        (recur (inc j) (min max-sixel-int (+ (* 10 v) (- (int (.charAt s j)) 48))))
        [v j]))))

(defn- hls->argb
  "DEC sixel HLS → a packed 0xffRRGGBB int. Sixel HLS is blue-origin
  (hue 0°=blue, 120°=red, 240°=green — verified against the VT340 colour map /
  wezterm#775), so the hue is rotated onto the standard red-origin HSL wheel
  (`+240 mod 360`) before the standard HSL→RGB conversion. h in 0-360; l,s 0-100."
  ^long [^long h ^long l ^long s]
  (let [hh (mod (+ (clamp h 0 360) 240) 360)            ; blue-origin → red-origin
        l  (/ (double (clamp l 0 100)) 100.0)
        s  (/ (double (clamp s 0 100)) 100.0)
        c  (* (- 1.0 (Math/abs (- (* 2.0 l) 1.0))) s)   ; chroma
        h' (/ (double hh) 60.0)
        x  (* c (- 1.0 (Math/abs (- (mod h' 2.0) 1.0))))
        m  (- l (/ c 2.0))
        [r g b] (cond (< h' 1) [c x 0.0] (< h' 2) [x c 0.0] (< h' 3) [0.0 c x]
                      (< h' 4) [0.0 x c] (< h' 5) [x 0.0 c] :else [c 0.0 x])
        ->8 (fn ^long [v] (long (Math/round (* 255.0 (+ (double v) m)))))]
    (unchecked-int (bit-or 0xff000000
                           (bit-shift-left (->8 r) 16) (bit-shift-left (->8 g) 8) (->8 b)))))

(defn- decode-sixel
  "Decode the sixel payload (the string after the `q` introducer)."
  [^String data]
  (let [n      (.length data)
        pix    (java.util.HashMap.)          ; packed (x<<20|y) -> argb int
        colors (java.util.HashMap.)]         ; register int -> argb int
    (letfn [(put! [x y color] (when (and (< x max-sixel-w) (< y max-sixel-h))   ; ignore out-of-bounds pixels
                                (.put pix (bit-or (bit-shift-left (long x) 20) (long y)) color)))
            (band-put! [x y0 bits color] (dotimes [b 6] (when (bit-test bits b) (put! x (+ y0 b) color))))]
      (loop [i 0, x 0, band 0, color (unchecked-int 0xffffffff), maxx -1, maxy -1]
        (if (>= i n)
          (when (and (>= maxx 0) (>= maxy 0))
            (let [w (inc (min maxx (dec max-sixel-w))) h (inc (min maxy (dec max-sixel-h)))
                  argb (int-array (* w h))]
              ;; iterate keys (not entrySet — sci/babashka blocks HashMap$Node accessors)
              (doseq [key (.keySet pix)]
                (let [k  (long key)
                      px (bit-shift-right k 20) py (bit-and k 0xFFFFF)]
                  (aset argb (+ (* py w) px) (int (.get pix key)))))
              {:w w :h h :argb argb}))
          (let [c (int (.charAt data i)) y0 (* band 6)]
            (cond
              (<= 0x3F c 0x7E)                                   ; sixel byte: 6 vertical pixels
              (do (band-put! x y0 (- c 0x3F) color)
                  (recur (inc i) (inc x) band color (max maxx x) (max maxy (+ y0 5))))
              (= c 0x24) (recur (inc i) 0 band color maxx maxy)          ; $  carriage return
              (= c 0x2D) (recur (inc i) 0 (inc band) color maxx maxy)    ; -  next band (down 6px)
              (= c 0x23)                                                 ; #  select/define colour
              (let [[pc j] (sixel-int data (inc i))]
                (if (and (< j n) (= (.charAt data j) \;))
                  (let [[pu j] (sixel-int data (inc j))                  ; colour space (2 = RGB)
                        [p1 j] (if (and (< j n) (= (.charAt data j) \;)) (sixel-int data (inc j)) [0 j])
                        [p2 j] (if (and (< j n) (= (.charAt data j) \;)) (sixel-int data (inc j)) [0 j])
                        [p3 j] (if (and (< j n) (= (.charAt data j) \;)) (sixel-int data (inc j)) [0 j])
                        ;; RGB (pu=2): components 0-100 → 0-255, clamped so an
                        ;; out-of-range value can't spill into the next channel/alpha.
                        ;; HLS (pu=1): p1;p2;p3 = hue;lightness;saturation. Anything
                        ;; else → opaque white.
                        argb   (cond
                                 (= pu 2)
                                 (unchecked-int (bit-or 0xff000000
                                          (bit-shift-left (quot (* (clamp p1 0 100) 255) 100) 16)
                                          (bit-shift-left (quot (* (clamp p2 0 100) 255) 100) 8)
                                          (quot (* (clamp p3 0 100) 255) 100)))
                                 (= pu 1) (hls->argb p1 p2 p3)
                                 :else    (unchecked-int 0xffffffff))]
                    (.put colors (int pc) argb)
                    (recur j x band argb maxx maxy))
                  (recur j x band (let [v (.get colors (int pc))] (if v v (unchecked-int 0xffffffff))) maxx maxy)))
              (= c 0x21)                                                 ; !  run-length repeat
              (let [[pn j] (sixel-int data (inc i))]
                (if (and (< j n) (<= 0x3F (int (.charAt data j)) 0x7E))
                  (let [bits (- (int (.charAt data j)) 0x3F)
                        pn   (clamp pn 0 (max 0 (- max-sixel-w x)))]  ; bound the run to the width cap
                    (dotimes [k pn] (band-put! (+ x k) y0 bits color))
                    (recur (inc j) (+ x pn) band color (max maxx (+ x (dec pn))) (max maxy (+ y0 5))))
                  (recur j x band color maxx maxy)))
              (= c 0x22)                                                 ; "  raster attrs — skip params
              (recur (loop [j (inc i)] (if (and (< j n) (let [d (int (.charAt data j))] (or (<= 48 d 57) (= d 0x3B)))) (recur (inc j)) j))
                     x band color maxx maxy)
              :else (recur (inc i) x band color maxx maxy))))))))

(defn- image-advance
  "Move the cursor to the line below a just-placed image `h` pixels tall. If the
  widget has told us the cell pixel height (`:cell-px`), advance the exact
  ceil(h / cell-h) rows; otherwise fall back to a single line."
  [s h]
  (let [ch (some-> (:cell-px s) (nth 1) long)
        k  (if (and ch (pos? ch)) (max 1 (quot (+ (long h) (dec ch)) ch)) 1)]
    (nth (iterate line-feed s) k)))

(defn- dcs-dispatch
  "A completed DCS string (after `ESC P`). Only sixel is handled — `DCS <P1;P2;P3>
  q <data>`, i.e. a `q` preceded solely by numeric params. A non-sixel DCS such as
  DECRQSS (`DCS $ q …`) is ignored, not fed to the sixel decoder. The decoded image
  is anchored at the cursor's absolute line and the cursor moves below it."
  [s dcs]
  (if-some [qi (str/index-of dcs "q")]
    (if (re-matches #"[0-9;]*" (subs dcs 0 qi))     ; sixel introducer: numeric params only
      (if-some [img (decode-sixel (subs dcs (inc qi)))]
        (-> s
            (update :images conj (assoc img :line (+ (long (:base s)) (long (crow s)))
                                            :col  (ccol s)))
            evict-images
            (image-advance (:h img)))
        s)
      s)
    s))

;; --- CSI dispatch -----------------------------------------------------------

(defn- p1 [params i] (let [v (nth params i nil)] (if (or (nil? v) (zero? v)) 1 v)))
(defn- p0 [params i] (nth params i 0))

(defn- csi [s final params priv]     ; CSI intermediates aren't used by any handled sequence
  (let [f (char final)]
    (case f
      \A (move s (- (crow s) (p1 params 0)) (ccol s))
      \B (move s (+ (crow s) (p1 params 0)) (ccol s))
      \C (move s (crow s) (+ (ccol s) (p1 params 0)))
      \D (move s (crow s) (- (ccol s) (p1 params 0)))
      \E (move s (+ (crow s) (p1 params 0)) 0)
      \F (move s (- (crow s) (p1 params 0)) 0)
      \G (move s (crow s) (dec (p1 params 0)))
      \d (cup s (dec (p1 params 0)) (ccol s))          ; VPA (origin-aware)
      (\H \f) (cup s (dec (p1 params 0)) (dec (p1 params 1)))   ; CUP/HVP (origin-aware)
      \J (erase-display s (p0 params 0))
      \K (erase-line s (p0 params 0))
      \L (insert-lines s (p1 params 0))
      \M (delete-lines s (p1 params 0))
      \@ (insert-chars s (p1 params 0))
      \P (delete-chars s (p1 params 0))
      \X (erase-chars s (p1 params 0))
      \S (scroll-up s (p1 params 0) false)   ; SU: explicit scroll, lines are not saved (xterm)
      \T (scroll-down s (p1 params 0))
      \r (let [top (dec (p1 params 0))
               bot (dec (if (zero? (p0 params 1)) (:rows s) (nth params 1)))]
           (if (< top bot)
             (-> s (assoc :scroll-top (clamp top 0 (dec (:rows s)))
                          :scroll-bot (clamp bot 0 (dec (:rows s))))
                   home)                          ; DECSTBM homes to the region origin
             s))
      \g (case (int (p0 params 0))                ; TBC — clear tab stops
           0 (update s :tabs disj (ccol s))       ; at the cursor
           3 (assoc s :tabs (sorted-set))         ; all
           s)
      \m (sgr s params)
      \h (set-mode s (if (empty? params) [0] params) true  (= priv \?))
      \l (set-mode s (if (empty? params) [0] params) false (= priv \?))
      \s (save-cursor s)
      \u (restore-cursor s)
      \c (if (= priv \>)
           (respond s (str (char 0x1b) "[>0;10;0c")) ; secondary DA
           ;; primary DA: VT220-class with sixel (4) and ANSI color (22) — the
           ;; capability probe sixel-emitting clients rely on
           (respond s (str (char 0x1b) "[?62;4;22c")))
      \n (case (int (p0 params 0))                    ; DSR
           ;; CPR — under origin mode (DECOM) the row is region-relative
           6 (let [r (if (origin? s) (- (crow s) (:scroll-top s)) (crow s))]
               (respond s (format "%c[%d;%dR" (char 0x1b) (inc r) (inc (ccol s)))))
           5 (respond s (str (char 0x1b) "[0n"))                  ; operating status → OK
           s)
      s)))

;; --- ESC dispatch (non-CSI) -------------------------------------------------

(defn- esc [s final inter]
  (let [i0 (first inter)]
    (if (and i0 (<= 0x28 i0 0x2b))                    ; ESC ( ) * + <f> — designate G0..G3
      (assoc-in s [:g (- i0 0x28)] (charset-finals (char final) :ascii))
      (case (char final)
        \7 (save-cursor s)                               ; DECSC
        \8 (restore-cursor s)                            ; DECRC
        \D (line-feed s)
        \M (reverse-index s)
        \E (-> s carriage-return line-feed)
        \H (update s :tabs conj (ccol s))
        \n (assoc s :gl 2)                               ; LS2 — invoke G2 into GL
        \o (assoc s :gl 3)                               ; LS3 — invoke G3 into GL
        ;; RIS full reset — the screen/modes/pen reset, but queued device-report
        ;; bytes, the scrollback (xterm's reset keeps saved lines; only ED 3
        ;; clears them), its images, and the widget-provided cell size survive.
        \c (let [kept (:images (drop-images-in-rows s 0 (dec (:rows s))))]
             (assoc (make (:rows s) (:cols s) (:scrollback-max s))
                    :out (:out s) :scrollback (:scrollback s) :base (:base s)
                    :cell-px (:cell-px s) :images kept))
        s))))

;; --- parser -----------------------------------------------------------------

(defn- reset-csi [p] (assoc p :params [] :cur nil :priv nil :inter []))

(defn- push-param [p]
  (if (>= (count (:params p)) max-params)      ; cap the list length (DoS bound)
    (assoc p :cur nil)
    (-> p (update :params conj (or (:cur p) 0)) (assoc :cur nil))))

(defn- osc-string
  "Decode the accumulated OSC bytes as UTF-8 (so non-ASCII titles/URIs survive
  instead of turning into byte-per-char mojibake)."
  [p]
  (String. (byte-array (map unchecked-byte (:osc p))) "UTF-8"))

(defn- finalize-params [p]
  (if (or (:cur p) (empty? (:params p))) (:params (push-param p)) (:params p)))

(defn- exec-c0
  "A C0 control byte in ground state (ESC handled by the parser)."
  [s b]
  (case (int b)
    7  (update s :bell (fnil inc 0))       ; BEL — counted so a renderer can react
    8  (move s (crow s) (dec (ccol s)))    ; BS
    9  (tab-forward s)                     ; HT
    (10 11 12) (line-feed s)               ; LF/VT/FF
    13 (carriage-return s)                 ; CR
    14 (assoc s :gl 1)                     ; SO (LS1) — invoke G1 into GL
    15 (assoc s :gl 0)                     ; SI (LS0) — invoke G0 into GL
    s))

(defn- feed-byte [s b]
  (let [b (bit-and (int b) 0xff)
        st (:state (:parser s))]
    (case st
      :ground
      (let [need (:utf-need (:parser s))]
        (cond
          ;; UTF-8 continuation
          (pos? need)
          (if (= 0x80 (bit-and b 0xc0))
            (let [cp (bit-or (bit-shift-left (:utf-cp (:parser s)) 6) (bit-and b 0x3f))
                  need (dec need)]
              (if (zero? need)
                (-> s (update :parser assoc :utf-need 0 :utf-cp 0)
                      ;; a structurally-valid sequence can still encode an illegal
                      ;; code point (> U+10FFFF from a 0xf5–0xf7 lead, or a
                      ;; surrogate — Character/toChars would throw) OR an overlong,
                      ;; non-minimal encoding (cp below the range for its length,
                      ;; e.g. 0xC0 0xAF → '/'); reject all of these to U+FFFD.
                      (put-glyph (if (and (Character/isValidCodePoint cp)
                                          (not (<= 0xD800 cp 0xDFFF))
                                          (>= cp (:utf-min (:parser s))))
                                   (String. (Character/toChars cp))
                                   replacement)))
                (update s :parser assoc :utf-need need :utf-cp cp)))
            ;; malformed → drop the partial, reprocess this byte fresh
            (feed-byte (update s :parser assoc :utf-need 0 :utf-cp 0) b))

          (= b 0x1b) (update s :parser assoc :state :escape)
          (< b 0x20) (exec-c0 s b)
          (= b 0x7f) s                         ; DEL — ignore
          (< b 0x80) (put-glyph s (String. (Character/toChars b)))
          ;; UTF-8 lead byte — :utf-min is the smallest code point this length may
          ;; legally encode, so an overlong sequence is caught on completion.
          (= 0xc0 (bit-and b 0xe0)) (update s :parser assoc :utf-need 1 :utf-cp (bit-and b 0x1f) :utf-min 0x80)
          (= 0xe0 (bit-and b 0xf0)) (update s :parser assoc :utf-need 2 :utf-cp (bit-and b 0x0f) :utf-min 0x800)
          (= 0xf0 (bit-and b 0xf8)) (update s :parser assoc :utf-need 3 :utf-cp (bit-and b 0x07) :utf-min 0x10000)
          :else (put-glyph s replacement)))   ; invalid lead → replacement

      :escape
      (cond
        (= b 0x5b) (update s :parser #(assoc (reset-csi %) :state :csi))     ; '['
        (= b 0x5d) (update s :parser assoc :state :osc :osc [])              ; ']'
        (= b 0x50) (update s :parser assoc :state :dcs :dcs [])              ; 'P' — DCS (sixel)
        (#{0x58 0x5e 0x5f} b) (update s :parser assoc :state :sos)          ; SOS/PM/APC — consume to ST, ignore
        (= b 0x1b) (update s :parser #(assoc (reset-csi %) :state :escape))  ; ESC ESC — restart
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground)             ; CAN/SUB abort
        (< b 0x20) (exec-c0 s b)                     ; other C0 executes; stay in escape
        (<= 0x20 b 0x2f) (update s :parser #(-> % (update :inter conj b) (assoc :state :escape-inter)))
        (<= 0x30 b 0x7e) (-> (esc s b (:inter (:parser s))) (update :parser assoc :state :ground))
        :else (update s :parser assoc :state :ground))

      :escape-inter
      (cond
        (= b 0x1b) (update s :parser #(assoc (reset-csi %) :state :escape))  ; restart
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground)
        (< b 0x20) (exec-c0 s b)
        (<= 0x30 b 0x7e) (-> (esc s b (:inter (:parser s)))
                             (update :parser #(assoc (reset-csi %) :state :ground)))
        (<= 0x20 b 0x2f) (update s :parser update :inter                     ; capped (DoS bound)
                                 #(if (< (count %) max-inter) (conj % b) %))
        (= b 0x7f) s
        :else (update s :parser assoc :state :ground))

      :csi
      (cond
        (<= 0x30 b 0x39) (update s :parser update :cur
                                 #(min max-param (+ (* 10 (long (or % 0))) (- b 0x30))))  ; digit (saturating)
        (= b 0x3b) (update s :parser push-param)                                          ; ';'
        ;; a colon subparameter (SGR 38:5:… etc.) isn't supported, but per
        ;; ECMA-48 the rest of the sequence must be consumed, never printed
        (= b 0x3a) (update s :parser assoc :state :csi-ignore)
        (<= 0x3c b 0x3f) (update s :parser assoc :priv (char b))                          ; ?<=>
        (<= 0x20 b 0x2f) (update s :parser update :inter                                  ; capped (DoS bound)
                                 #(if (< (count %) max-inter) (conj % b) %))
        (<= 0x40 b 0x7e)                                                                  ; final
        (let [p (:parser s)
              params (finalize-params p)]
          (-> (csi s b params (:priv p))
              (update :parser #(assoc (reset-csi %) :state :ground))))
        (= b 0x1b) (update s :parser #(assoc (reset-csi %) :state :escape))  ; ESC restarts
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground)             ; CAN/SUB abort
        (< b 0x20) (exec-c0 s b)                     ; C0 executes mid-sequence; stay
        (= b 0x7f) s                                 ; DEL ignored
        :else (update s :parser assoc :state :ground))

      ;; an unsupported-but-well-formed CSI (colon subparams): swallow the rest
      ;; of the sequence up to its final byte, dispatching nothing
      :csi-ignore
      (cond
        (<= 0x40 b 0x7e) (update s :parser #(assoc (reset-csi %) :state :ground))
        (= b 0x1b) (update s :parser #(assoc (reset-csi %) :state :escape))
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground)
        (< b 0x20) (exec-c0 s b)
        :else s)

      :osc
      (cond
        (= b 0x07)                                   ; BEL terminates OSC
        (-> (osc-dispatch s (osc-string (:parser s)))
            (update :parser assoc :state :ground :osc []))
        (= b 0x1b) (update s :parser assoc :state :osc-esc)   ; maybe ST (ESC \)
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground :osc [])     ; CAN/SUB abort
        :else (if (< (count (:osc (:parser s))) max-osc)      ; length-cap (DoS bound)
                (update s :parser update :osc conj b)         ; raw bytes; UTF-8-decoded at dispatch
                s))

      :osc-esc
      (if (= b 0x5c)                                 ; ST
        (-> (osc-dispatch s (osc-string (:parser s)))
            (update :parser assoc :state :ground :osc []))
        ;; not ST — the OSC is cancelled and the ESC starts a fresh sequence;
        ;; reprocess this byte in the escape state (per the Williams diagram)
        (feed-byte (update s :parser #(assoc (reset-csi %) :state :escape :osc [])) b))

      :dcs                                            ; DCS payload (sixel)
      (cond
        (= b 0x1b) (update s :parser assoc :state :dcs-esc)  ; maybe ST (ESC \)
        (#{0x18 0x1a} b) (update s :parser assoc :state :ground :dcs [])     ; CAN/SUB abort
        ;; accumulate into a vector (O(1) append) — repeated `str` here was O(n²)
        ;; in the payload length, so a mid-size sixel would hang the parser.
        :else (if (< (count (:dcs (:parser s))) max-dcs)
                (update s :parser update :dcs conj (char b))
                s))

      :dcs-esc
      (if (= b 0x5c)                                 ; ST terminates the DCS
        (-> (dcs-dispatch s (apply str (:dcs (:parser s))))
            (update :parser assoc :state :ground :dcs []))
        ;; not ST — discard the DCS and reprocess as a fresh escape sequence
        (feed-byte (update s :parser #(assoc (reset-csi %) :state :escape :dcs [])) b))

      ;; SOS/PM/APC — a device string we don't act on; drop its bytes (no
      ;; accumulation, so no growth). ESC ends the string and starts a fresh
      ;; sequence (ESC \ = ST lands in the escape state's ignored finals).
      :sos
      (if (= b 0x1b) (update s :parser #(assoc (reset-csi %) :state :escape)) s)

      s)))

;; --- public -----------------------------------------------------------------

(defn feed
  "Feed bytes (a byte-array, or a seq of ints 0-255) into the screen.
  Returns the updated screen. Safe across arbitrary byte boundaries
  (incremental UTF-8 + parser state are carried in the screen)."
  [s bytes]
  (reduce feed-byte s (if (bytes? bytes) (map #(bit-and (int %) 0xff) bytes) bytes)))

(defn feed-str
  "Convenience for tests: feed a String as UTF-8 bytes."
  [s ^String text]
  (feed s (.getBytes text "UTF-8")))

;; --- reflow (used by resize) ------------------------------------------------

(defn- trim-trailing
  "Drop trailing padding cells (glyph \" \") — not wide-cont spacers (glyph \"\")."
  [cells]
  (let [v (vec cells)
        keep (loop [i (count v)]
               (if (and (pos? i) (= " " (:glyph (nth v (dec i))))) (recur (dec i)) i))]
    (subvec v 0 keep)))

(defn- logical-lines
  "Split a grid into logical lines: consecutive rows are joined where a row's
  last cell is `:wrap`-marked (a soft wrap). The `:wrap` layout flag is stripped
  (it's re-derived on rewrap); the terminating row's trailing padding is dropped."
  [grid]
  (loop [rows (seq grid), acc [], cur []]
    (if-not rows
      (if (seq cur) (conj acc (trim-trailing cur)) acc)
      (let [row      (first rows)
            wrapped? (:wrap (peek row))
            joined   (into cur (map #(dissoc % :wrap) row))]
        (if wrapped?
          (recur (next rows) acc joined)
          (recur (next rows) (conj acc (trim-trailing joined)) []))))))

(defn- rewrap
  "Re-wrap one logical line's cells into `cols`-wide rows, marking every row but
  the last as soft-wrapped, healing any wide pair split at a boundary."
  [cells cols]
  (if (empty? cells)
    [(blank-row cols :default)]
    (let [chunks (vec (partition-all cols cells))
          m      (count chunks)]
      (map-indexed
       (fn [i chunk]
         (let [row (into (vec chunk) (repeat (- cols (count chunk)) (blank :default)))
               row (if (= i (dec m)) row (update row (dec cols) assoc :wrap true))]
           (heal-row row :default)))          ; a wide char split at the seam is blanked, not corrupted
       chunks))))

(defn- reflow-grid
  "Reflow one grid to rows×cols (rejoin soft-wrapped lines, re-wrap, pad/trim)."
  [grid rows cols]
  (let [reflowed (vec (mapcat #(rewrap % cols) (logical-lines grid)))
        kept     (if (> (count reflowed) rows) (subvec reflowed 0 rows) reflowed)]
    (into kept (repeat (- rows (count kept)) (blank-row cols :default)))))

(defn resize
  "Resize to rows×cols. Content is **reflowed**: soft-wrapped lines are rejoined
  and re-wrapped to the new width (hard newlines are preserved). Content anchors
  to the top; the cursor is clamped (not reflow-tracked); the scroll region
  resets to the full screen and custom tab stops reset to every 8 columns.
  Scrollback is not reflowed. The saved DECSC cursor and the saved-primary
  `:alt` state are resized/clamped too — a stale save must never restore
  out-of-bounds geometry (that used to crash the renderer)."
  [s rows cols]
  (let [rows (max 1 rows) cols (max 1 cols)
        clamp-cursor (fn [[r c]] [(clamp r 0 (dec rows)) (clamp c 0 (dec cols))])]
    (-> s (assoc :rows rows :cols cols
                 :grid (reflow-grid (:grid s) rows cols)
                 :scroll-top 0 :scroll-bot (dec rows)
                 :tabs (into (sorted-set) (range 8 cols 8)))
          (update :saved (fn [sv] (some-> sv (update :cursor clamp-cursor))))
          (update :alt (fn [a] (when a (-> a (update :grid reflow-grid rows cols)
                                             (update :cursor clamp-cursor)))))
          (move (crow s) (ccol s)))))

(defn set-cell-px
  "Record the font cell size in pixels [w h]. The widget calls this so a sixel
  image can advance the cursor by its exact height in rows (see `image-advance`).
  Pure and pixel-agnostic otherwise: the emulator only uses the height, only for
  sixel cursor placement."
  [s w h]
  (assoc s :cell-px [w h]))

(defn take-out
  "Return [screen-without-out out-bytes] — bytes the emulator wants written
  back to the PTY (device reports). The widget drains this after each feed.
  Pure: it returns a new screen value, mutating nothing."
  [s]
  [(assoc s :out []) (:out s)])

(def ^:deprecated take-out!
  "Deprecated alias of [[take-out]] — the `!` wrongly suggested mutation."
  take-out)

(defn line-text
  "The plain text of row r (trailing blanks trimmed) — for tests/inspection."
  [s r]
  (str/trimr (apply str (map :glyph (nth (:grid s) r)))))

(defn text
  "The whole screen as newline-joined trimmed rows — for tests/inspection."
  [s]
  (str/join "\n" (map #(line-text s %) (range (:rows s)))))

(defn max-scroll
  "How many lines of scrollback exist (the maximum scroll-up offset)."
  [s]
  (count (:scrollback s)))

(defn scrollback-view
  "The `:rows` cell-rows to display given a scroll-up `offset` (0 = live
  bottom, up to `max-scroll`). Composites the scrollback above the live grid;
  rows are normalized to `:cols` width. Only the visible window is materialized,
  so the cost is O(:rows), not O(scrollback)."
  [s offset]
  (let [rows (:rows s) cols (:cols s)
        sb   (:scrollback s) sbn (count sb)
        grid (:grid s)
        norm (fn [row] (let [row (vec (take cols row))]
                         (into row (repeat (max 0 (- cols (count row))) (blank :default)))))
        off   (max 0 (min offset sbn))
        end   (+ sbn rows (- off))          ; exclusive index into [scrollback ++ grid]
        start (max 0 (- end rows))
        window (mapv (fn [i] (if (< i sbn) (norm (nth sb i)) (nth grid (- i sbn))))
                     (range start end))]
    (into (vec (repeat (max 0 (- rows (count window))) (blank-row cols :default)))
          window)))
