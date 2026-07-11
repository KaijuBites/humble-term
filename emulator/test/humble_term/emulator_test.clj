(ns humble-term.emulator-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [humble-term.emulator :as e]))

(defn- scr
  "A fresh 5×10 screen fed the given string."
  ([text] (scr 5 10 text))
  ([rows cols text] (e/feed-str (e/make rows cols) text)))

(def ESC (str (char 0x1b)))

(deftest printing-and-newlines
  (let [s (scr "hi\r\nyo")]
    (is (= "hi" (e/line-text s 0)))
    (is (= "yo" (e/line-text s 1)))
    (is (= [1 2] (:cursor s))))
  (testing "LF alone moves down without carriage return (raw mode)"
    (let [s (scr "ab\nc")]
      (is (= "c" (subs (e/line-text s 1) 2 3)) "c lands at col 2 of row 1")
      (is (= [1 3] (:cursor s))))))                    ; and the cursor advanced past it

(deftest autowrap-and-pending-wrap
  (let [s (scr 3 4 "abcd")]                    ; exactly fills row 0, defers wrap
    (is (= "abcd" (e/line-text s 0)))
    (is (:pending-wrap s))
    (is (= [0 3] (:cursor s))))
  (let [s (scr 3 4 "abcde")]                   ; 5th char wraps to row 1
    (is (= "abcd" (e/line-text s 0)))
    (is (= "e" (e/line-text s 1)))
    (is (= [1 1] (:cursor s))))
  (testing "autowrap off overwrites the last column"
    (let [s (e/feed-str (e/make 3 4) (str ESC "[?7l" "abcde"))]
      (is (= "abce" (e/line-text s 0))))))

(deftest cursor-moves
  (let [s (scr (str ESC "[3;5H" "X"))] ; CUP row3 col5 (1-based)
    (is (= "X" (subs (e/line-text s 2) 4 5)))
    (is (= [2 5] (:cursor s))))
  (let [s (scr (str "abc" ESC "[2D" "Z"))]     ; CUB 2 → over 'b'
    (is (= "aZc" (e/line-text s 0))))
  (testing "CHA (column) and VPA (row) absolute"
    (is (= [0 4] (:cursor (scr (str ESC "[5G")))))
    (is (= [2 0] (:cursor (scr (str ESC "[3d")))))))

(deftest erase
  (testing "EL 0 erases cursor→eol"
    (let [s (scr (str "hello" ESC "[3G" ESC "[0K"))]  ; cursor col3, erase to eol
      (is (= "he" (e/line-text s 0)))))
  (testing "ED 2 clears the screen"
    (is (clojure.string/blank? (e/text (scr (str "junk\r\nmore" ESC "[2J")))))))

(deftest sgr-colors-and-attrs
  (let [s (scr (str ESC "[1;31m" "R" ESC "[0m" "n"))]
    (is (= #{:bold} (:attrs (get-in s [:grid 0 0]))))
    (is (= 1 (:fg (get-in s [:grid 0 0]))))            ; red
    (is (= #{} (:attrs (get-in s [:grid 0 1]))))
    (is (= :default (:fg (get-in s [:grid 0 1])))))
  (testing "256-color and truecolor"
    (let [s (scr (str ESC "[38;5;208m" "a" ESC "[48;2;10;20;30m" "b"))]
      (is (= 208 (:fg (get-in s [:grid 0 0]))))
      (is (= [10 20 30] (:bg (get-in s [:grid 0 1])))))))

(deftest scroll-region-and-scrollback
  (testing "LF at the bottom scrolls; the top line goes to scrollback"
    (let [s (scr 3 10 "a\r\nb\r\nc\r\nd")]     ; 4 lines into 3 rows
      (is (= "b" (e/line-text s 0)))
      (is (= "d" (e/line-text s 2)))
      (is (= ["a"] (mapv #(clojure.string/trimr (apply str (map :glyph %))) (:scrollback s))))))
  (testing "DECSTBM confines scrolling to a region"
    (let [s (e/feed-str (e/make 4 10)
                        (str ESC "[2;3r" ; region rows 2..3
                             ESC "[2;1H" "x\r\ny\r\nz"))] ; fill region, one extra LF scrolls it
      (is (= "" (e/line-text s 3)))              ; row 4 (outside region) untouched-blank
      (is (= "y" (e/line-text s 1))))))

(deftest insert-delete
  (is (= "abZc" (e/line-text (scr (str "abc" ESC "[3G" ESC "[1@" "Z")) 0)))   ; ICH
  (is (= "ac"   (e/line-text (scr (str "abc" ESC "[2G" ESC "[1P")) 0)))       ; DCH deletes 'b'
  (testing "IL/DL"
    (let [s (scr 4 6 (str "r0\r\nr1\r\nr2" ESC "[1;1H" ESC "[1L"))] ; insert a line at top
      (is (= "" (e/line-text s 0)))
      (is (= "r0" (e/line-text s 1))))))

(deftest alt-screen
  (let [s (scr (str "primary" ESC "[?1049h"))]
    (is (contains? (:modes s) :alt-screen))
    (is (clojure.string/blank? (e/text s)) "alt screen starts blank"))
  (let [s (scr (str "primary" ESC "[?1049h" "onalt" ESC "[?1049l"))]
    (is (not (contains? (:modes s) :alt-screen)))
    (is (= "primary" (e/line-text s 0)) "primary restored on exit")))

(deftest utf8-and-boundaries
  (is (= "héllo→λ" (e/line-text (scr "héllo→λ") 0)))
  (testing "a multibyte char split across two feeds still decodes"
    (let [bs (.getBytes "→" "UTF-8")            ; 3 bytes
          s (-> (e/make 2 6)
                (e/feed (byte-array [(aget bs 0)]))
                (e/feed (byte-array [(aget bs 1) (aget bs 2)])))]
      (is (= "→" (e/line-text s 0))))))

(deftest osc-title-and-reports
  (is (= "my title" (:title (scr (str ESC "]0;my title" (str (char 7)))))))
  (testing "DSR cursor-position report is queued to :out"
    (let [[_ out] (e/take-out (scr (str ESC "[2;4H" ESC "[6n")))]
      (is (= (str ESC "[2;4R") (apply str (map char out)))))))

(deftest tabs
  (is (= [0 8] (:cursor (scr (str "\t")))))
  (is (= [0 8] (:cursor (scr 5 20 (str "ab\t"))))) ; tab from col2 → col8
  (is (= "X" (subs (e/line-text (scr 5 20 (str "ab\tX")) 0) 8 9)))) ; X printed at the tab stop

(deftest resize-preserves-topleft
  (let [s (-> (scr 3 6 "hello") (e/resize 4 4))]
    (is (= 4 (:rows s)))
    (is (= "hell" (e/line-text s 0)))
    (is (= "o" (e/line-text s 1)) "reflow keeps the overflow instead of truncating it")))

(deftest resize-reflows-content
  (testing "narrowing re-wraps a line to the new width"
    (let [s (-> (scr 4 10 "abcdefgh") (e/resize 4 4))]   ; fit in 10, no wrap; rewrap to 4
      (is (= "abcd" (e/line-text s 0)))
      (is (= "efgh" (e/line-text s 1)))))
  (testing "widening rejoins a previously soft-wrapped line"
    (let [s (-> (scr 3 4 "abcdef") (e/resize 3 10))]     ; wrapped at 4 → rejoin at 10
      (is (= "abcdef" (e/line-text s 0)))
      (is (= "" (e/line-text s 1)) "the continuation row is gone — one line again")))
  (testing "hard newlines are preserved as separate lines (not joined)"
    (let [s (-> (scr 3 10 "ab\r\ncd") (e/resize 3 4))]
      (is (= "ab" (e/line-text s 0)))
      (is (= "cd" (e/line-text s 1)))))
  (testing "a round-trip narrow→wide restores the original single line"
    (let [wide (-> (scr 3 20 "the quick brown fox") (e/resize 3 8) (e/resize 3 20))]
      (is (= "the quick brown fox" (e/line-text wide 0))))))

(deftest hardening-against-untrusted-output
  (testing "IND with the cursor below the scroll region stays on-screen (was: grid corruption)"
    (let [s (e/feed-str (e/make 5 10) (str ESC "[1;3r" ESC "[5;1H" "\n" "x"))] ; region rows1-3, cursor row5, LF, print
      (is (= 5 (:rows s)))
      (is (= 5 (count (:grid s))) "grid did not grow past :rows")
      (is (= 4 (first (:cursor s))) "cursor clamped to the last row")
      (is (every? vector? (:grid s)) "every row is still a proper cell vector")))
  (testing "RI with the cursor above the scroll region stays on-screen (was: IndexOutOfBounds)"
    (let [s (e/feed-str (e/make 5 10) (str ESC "[3;5r" ESC "[1;1H" ESC "M" "x"))] ; region rows3-5, cursor row1, RI
      (is (= 0 (first (:cursor s))) "cursor clamped at row 0")
      (is (= "x" (e/line-text s 0)))))
  (testing "an out-of-range UTF-8 sequence yields U+FFFD, not a thrown exception"
    (let [s (e/feed (e/make 3 10) (byte-array (map unchecked-byte [0xf7 0xbf 0xbf 0xbf])))]
      (is (= "�" (e/line-text s 0)))))
  (testing "a huge CSI parameter saturates instead of overflowing long"
    (let [s (e/feed-str (e/make 3 10) (str ESC "[9999999999999999999m" "x"))]  ; was: ArithmeticException
      (is (= "x" (e/line-text s 0)))))
  (testing "DL does not push the removed lines into scrollback"
    (let [s (e/feed-str (e/make 3 10) (str "a\r\nb\r\nc" ESC "[1;1H" ESC "[1M"))] ; home, delete-line
      (is (empty? (:scrollback s)) "no scrollback from a region delete")
      (is (= "b" (e/line-text s 0)))))
  (testing "ED 3 clears scrollback only, leaving the visible screen intact"
    (let [s (e/feed-str (e/make 3 10) (str "l0\r\nl1\r\nl2\r\nl3" ESC "[3J"))]  ; 4 lines → 1 in scrollback
      (is (empty? (:scrollback s)) "saved lines cleared")
      (is (= "l3" (e/line-text s 2)) "the visible screen is untouched")))
  (testing "out-of-range SGR color values are clamped to 0-255"
    (let [s (e/feed-str (e/make 3 10) (str ESC "[38;5;999m" "a" ESC "[38;2;300;20;30m" "b"))]
      (is (= 255 (:fg (get-in s [:grid 0 0]))) "256-index clamped")
      (is (= [255 20 30] (:fg (get-in s [:grid 0 1]))) "truecolor components clamped")))
  (testing "an unterminated OSC is length-capped, not grown without bound"
    (let [long-osc (apply str (repeat 10000 "A"))
          s (e/feed-str (e/make 3 10) (str ESC "]0;" long-osc))] ; never terminated
      (is (<= (count (:osc (:parser s))) 4096) "OSC buffer stays capped"))))

(deftest device-reports-and-resets
  (testing "SU (CSI S) scrolls the region without saving lines to scrollback"
    (let [s (e/feed-str (e/make 3 10) (str "a\r\nb\r\nc" ESC "[1S"))]  ; fill, then scroll up 1
      (is (empty? (:scrollback s)) "an explicit scroll-up does not feed scrollback")))
  (testing "RIS keeps queued device-report bytes (and the scrollback cap)"
    (let [s (e/feed-str (e/make 3 10) (str ESC "[6n" ESC "c"))       ; queue a DSR, then RIS
          [_ out] (e/take-out s)]
      (is (= (str ESC "[1;1R") (apply str (map char out))) "the report survives the reset")
      (is (clojure.string/blank? (e/text s)) "but the screen is reset")))
  (testing "DSR 5 (operating status) and secondary DA are answered"
    (let [[_ o5] (e/take-out (e/feed-str (e/make 3 10) (str ESC "[5n")))]
      (is (= (str ESC "[0n") (apply str (map char o5)))))
    (let [[_ o2] (e/take-out (e/feed-str (e/make 3 10) (str ESC "[>c")))]
      (is (= (str ESC "[>0;10;0c") (apply str (map char o2)))))
    ;; primary DA advertises VT220-class + sixel (4) + ANSI color (22) — the
    ;; probe sixel-emitting clients rely on; a bare "?6c" denied sixel support
    (let [[_ o1] (e/take-out (e/feed-str (e/make 3 10) (str ESC "[c")))]
      (is (= (str ESC "[?62;4;22c") (apply str (map char o1))) "primary DA advertises sixel"))))

(deftest osc-title-terminators
  (testing "an ST-terminated (ESC \\) OSC sets the title, like the BEL form"
    (is (= "hi" (:title (e/feed-str (e/make 3 10) (str ESC "]0;hi" ESC "\\")))))))

(deftest osc8-hyperlinks
  ;; OSC 8 ; params ; URI  tags subsequently-printed cells with the link; an
  ;; empty URI clears it.
  (let [s (e/feed-str (e/make 2 40)
                      (str ESC "]8;;https://x.io" ESC "\\" "link"
                           ESC "]8;;" ESC "\\" " plain"))]
    (is (= "https://x.io" (:link (get-in s [:grid 0 0]))) "linked cells carry the URI")
    (is (= "https://x.io" (:link (get-in s [:grid 0 3]))) "…through the whole link text")
    (is (nil? (:link (get-in s [:grid 0 5]))) "text after the clear is not linked")
    (is (nil? (:link s)) "the active link is cleared"))
  (testing "the BEL terminator works too, and params before the URI are ignored"
    (let [s (e/feed-str (e/make 2 40) (str ESC "]8;id=42;http://a.b" (char 7) "X"))]
      (is (= "http://a.b" (:link (get-in s [:grid 0 0])))))))

(deftest sixel-images
  (testing "a sixel DCS decodes to an image anchored at the cursor"
    (let [s   (e/feed-str (e/make 6 20) (str ESC "Pq#0;2;100;0;0#0~~~~" ESC "\\"))
          img (first (:images s))]
      (is (= 1 (count (:images s))))
      (is (= [4 6] [(:w img) (:h img)]) "4 columns × 6 rows")
      (is (= [0 0] [(:line img) (:col img)]) "anchored at absolute line 0, column 0")
      (is (= 0 (:base s)) "nothing has scrolled off yet")
      (is (= (unchecked-int 0xffff0000) (aget ^ints (:argb img) 0)) "a red pixel")))
  (testing "images anchor to an absolute line, so they track scrollback"
    (let [s   (-> (e/feed-str (e/make 3 10) (str ESC "Pq#0;2;0;100;0#0~" ESC "\\"))
                  (e/feed-str (apply str (repeat 5 "\r\n"))))
          img (first (:images s))]
      (is (some? img) "still retained (its line is within scrollback)")
      (is (neg? (- (long (:line img)) (long (:base s))))
          "its live-screen row is now above the top")))
  (testing "with a known cell height the cursor advances past a tall image"
    (let [s (-> (e/set-cell-px (e/make 10 20) 8 10)          ; 10px-tall cells
                (e/feed-str (str ESC "Pq#0;2;100;100;100"
                                 "#0~-#0~-#0~" ESC "\\")))]   ; 3 bands = 18px tall
      (is (= 2 (first (:cursor s)))
          "cursor dropped ceil(18/10)=2 rows below the image, not just one"))))

(deftest wide-and-combining-characters
  ;; The emulator is width-aware: East Asian / emoji chars take two cells (the
  ;; second a :wide-cont spacer) and combining marks take none.
  (testing "a double-width CJK char occupies two cells (glyph + wide-cont spacer)"
    (let [s (e/feed-str (e/make 2 10) "世界")]
      (is (= "世界" (e/line-text s 0)) "text round-trips with no spurious spaces")
      (is (= [0 4] (:cursor s)) "two wide chars advance the cursor by four cells")
      (is (= "世" (:glyph (get-in s [:grid 0 0]))))
      (is (:wide-cont (get-in s [:grid 0 1])) "the second cell is a spacer")
      (is (= "界" (:glyph (get-in s [:grid 0 2]))))))
  (testing "an emoji is treated as double-width"
    (is (= [0 2] (:cursor (e/feed-str (e/make 2 10) "😀")))))
  (testing "a wide char that won't fit in the last column wraps to the next row"
    (let [s (e/feed-str (e/make 2 4) "abc世")]   ; a b c fill cols 0-2; 世 can't fit col 3 alone
      (is (= "abc" (e/line-text s 0)))
      (is (= "世" (e/line-text s 1)) "the wide char moved to the next line")
      (is (= [1 2] (:cursor s)))))
  (testing "a combining mark merges into the preceding cell (no advance)"
    (let [s (e/feed-str (e/make 2 10) (str "e" (char 0x301)))]   ; e + combining acute
      (is (= [0 1] (:cursor s)) "the mark does not consume a cell")
      (is (= (str "e" (char 0x301)) (:glyph (get-in s [:grid 0 0]))) "it composes onto the base")))
  (testing "a combining mark after a wide char attaches to the wide glyph, not its spacer"
    (let [s (e/feed-str (e/make 2 10) (str "世" (char 0x301)))]
      (is (= (str "世" (char 0x301)) (:glyph (get-in s [:grid 0 0]))))
      (is (:wide-cont (get-in s [:grid 0 1]))))))

(deftest resize-edge-cases
  (testing "shrinking clamps the cursor into the new bounds"
    (let [s (-> (e/feed-str (e/make 5 10) (str ESC "[5;9H")) (e/resize 3 4))] ; cursor at (4,8)
      (is (= [2 3] (:cursor s)) "cursor clamped to the last row/col")))
  (testing "DECSTBM with top >= bottom is ignored (region and cursor untouched)"
    (let [s (e/feed-str (e/make 4 10) (str ESC "[2;2H" ESC "[3;2r"))] ; move, then invalid region
      (is (= 0 (:scroll-top s)))
      (is (= 3 (:scroll-bot s)) "the scroll region is unchanged")
      (is (= [1 1] (:cursor s)) "and the cursor is not homed"))))

(deftest dec-special-graphics-charset
  (testing "ESC ( 0 maps ASCII to box-drawing; ESC ( B restores ASCII"
    ;; l q k = ┌ ─ ┐ — how older ncurses TUIs draw a frame's top edge
    (let [s (e/feed-str (e/make 2 10) (str ESC "(0" "lqk" ESC "(B" "x"))]
      (is (= "┌─┐x" (e/line-text s 0)))))
  (testing "SO/SI invoke G1/G0, so a G1-graphics designation toggles per shift"
    (let [s (e/feed-str (e/make 2 10)
                        (str ESC ")0" "A" (char 14) "q" (char 15) "B"))]  ; )0=G1 gfx; SO→G1; SI→G0
      (is (= "A─B" (e/line-text s 0)))))
  (testing "a wide UTF-8 char is unaffected by the graphics charset"
    (let [s (e/feed-str (e/make 2 10) (str ESC "(0" "世"))]
      (is (= "世" (e/line-text s 0)) "translation only touches single ASCII cells"))))

(deftest national-replacement-charsets
  (testing "French (ESC ( R): # → £, { → é, } → è"
    (is (= "£éè" (e/line-text (e/feed-str (e/make 2 10) (str ESC "(R" "#{}")) 0))))
  (testing "German (ESC ( K): [ → Ä, { → ä, ~ → ß"
    (is (= "Ääß" (e/line-text (e/feed-str (e/make 2 10) (str ESC "(K" "[{~")) 0))))
  (testing "UK (ESC ( A) remaps only #; other letters pass through"
    (is (= "£A" (e/line-text (e/feed-str (e/make 2 10) (str ESC "(A" "#A")) 0))))
  (testing "Norwegian/Danish (ESC ( E) maps [\\]{|} → ÆØÅæøå and leaves @ ^ ` ~ alone"
    ;; verified against the DEC NRCS reference — @/^/`/~ are NOT remapped here
    (is (= "ÆØÅæøå" (e/line-text (e/feed-str (e/make 2 10) (str ESC "(E" "[\\]{|}")) 0)))
    (is (= "@^`~"   (e/line-text (e/feed-str (e/make 2 10) (str ESC "(E" "@^`~")) 0))))
  (testing "ESC ( B restores US-ASCII mid-line"
    (is (= "é{" (e/line-text (e/feed-str (e/make 2 10) (str ESC "(R" "{" ESC "(B" "{")) 0))))
  (testing "an NRCS designated into G1 is reached via SO/SI"
    ;; )R = G1 French; { in G0(ascii) = { ; SO → G1, { → é ; SI → G0, { → {
    (is (= "{é{" (e/line-text (e/feed-str (e/make 2 10)
                                          (str ESC ")R" "{" (char 14) "{" (char 15) "{")) 0)))))

(deftest charset-save-restore-and-g2g3
  (testing "DECSC/DECRC save and restore the charset, not just the cursor"
    ;; designate graphics, save, reset to ASCII, restore → the graphics set is back
    (let [s (e/feed-str (e/make 2 10) (str ESC "(0" ESC "7" ESC "(B" ESC "8" "q"))]
      (is (= "─" (e/line-text s 0)) "DECRC restored the graphics charset")))
  (testing "the charset survives alt-screen enter/exit"
    (let [s (e/feed-str (e/make 2 10) (str ESC "(0" ESC "[?1049h" ESC "[?1049l" "q"))]
      (is (= "─" (e/line-text s 0)))))
  (testing "G2 is designable and reachable via LS2 (ESC n)"
    (let [s (e/feed-str (e/make 2 10) (str ESC "*0" ESC "n" "q"))]  ; *0 = G2 graphics; ESC n = LS2
      (is (= "─" (e/line-text s 0)))))
  (testing "G3 via LS3 (ESC o)"
    (let [s (e/feed-str (e/make 2 10) (str ESC "+0" ESC "o" "q"))]  ; +0 = G3 graphics; ESC o = LS3
      (is (= "─" (e/line-text s 0))))))

(deftest origin-mode-tbc-and-decrc
  (testing "DECOM makes CUP region-relative and clamps to the region"
    (let [s (e/feed-str (e/make 6 10) (str ESC "[2;4r" ESC "[?6h" ESC "[1;1H" "X"))] ; region rows 2-4
      (is (= "X" (subs (e/line-text s 1) 0 1)) "CUP 1;1 lands at the region top (row index 1)")
      (is (= [1 1] (:cursor s))))
    (let [s (e/feed-str (e/make 6 10) (str ESC "[2;4r" ESC "[?6h" ESC "[99;1H"))]
      (is (= 3 (first (:cursor s))) "CUP past the region clamps to the region bottom (row 3)")))
  (testing "TBC 3 clears all tab stops, so a tab falls to the last column"
    (let [s (e/feed-str (e/make 2 40) (str ESC "[3g"))]
      (is (empty? (:tabs s))))
    (let [s (e/feed-str (e/make 2 40) (str ESC "[3g" "\t"))]
      (is (= [0 39] (:cursor s)))))
  (testing "DECRC with no prior DECSC homes the cursor and resets attributes"
    (let [s (e/feed-str (e/make 3 10) (str ESC "[2;5H" ESC "[31m" ESC "8"))] ; move, set fg, restore (no save)
      (is (= [0 0] (:cursor s)) "cursor homed")
      (is (= :default (:fg (:pen s))) "attributes reset to default"))))

(deftest wide-char-editing-heals-orphaned-halves
  ;; ICH/DCH/ECH are wide-aware — splitting a double-width char blanks the
  ;; orphaned half rather than leaving a dangling spacer or lead.
  (testing "DCH over a wide char leaves no orphaned spacer"
    (let [s (e/feed-str (e/make 2 10) (str "世界" ESC "[1;1H" ESC "[1P"))] ; delete 世's lead cell
      (is (not (:wide-cont (get-in s [:grid 0 0]))) "col 0 healed to a blank, not a spacer")
      (is (= " 界" (e/line-text s 0)) "the surviving wide char stays intact")))
  (testing "ECH over half a wide char blanks the whole glyph"
    (let [s (e/feed-str (e/make 2 10) (str "世界" ESC "[1;1H" ESC "[1X"))] ; erase 1 cell (世's lead)
      (is (not (:wide-cont (get-in s [:grid 0 1]))) "the orphaned spacer at col 1 is healed")
      (is (= "  界" (e/line-text s 0))))))

(defn- rowtext [row] (clojure.string/trimr (apply str (map :glyph row))))

(deftest scrollback
  (let [s (scr 3 10 "l0\r\nl1\r\nl2\r\nl3\r\nl4")]   ; 5 lines into 3 rows
    (is (= 2 (e/max-scroll s)) "l0 and l1 scrolled into history")
    (testing "offset 0 = the live screen"
      (is (= ["l2" "l3" "l4"] (mapv rowtext (e/scrollback-view s 0)))))
    (testing "offset 1 brings one history line into view at the top"
      (is (= ["l1" "l2" "l3"] (mapv rowtext (e/scrollback-view s 1)))))
    (testing "offset at max shows the oldest history"
      (is (= ["l0" "l1" "l2"] (mapv rowtext (e/scrollback-view s 2)))))
    (testing "offset is clamped past max"
      (is (= (e/scrollback-view s 2) (e/scrollback-view s 99))))))

(deftest sixel-hardening
  ;; the decode is bounded so an untrusted stream can't hang or OOM it (would
  ;; otherwise loop ~10^9 times / allocate a gigantic array) — see docs/SIXEL.md.
  (testing "a huge run-length repeat is clamped to the width cap, not looped unbounded"
    (let [s   (e/feed-str (e/make 6 20) (str ESC "Pq#0;2;100;0;0!999999999~" ESC "\\"))
          img (first (:images s))]
      (is (some? img) "an image was still produced")
      (is (<= (:w img) 4096) "decoded width is clamped to the sixel dimension cap")))
  (testing "an out-of-range sixel colour component is clamped (no channel/alpha bleed)"
    (let [s   (e/feed-str (e/make 6 20) (str ESC "Pq#0;2;500;0;0#0~" ESC "\\"))
          img (first (:images s))]
      (is (= (unchecked-int 0xffff0000) (aget ^ints (:argb img) 0)) "500 clamps to full red"))))

(deftest sixel-hls-colour
  ;; DEC sixel HLS is blue-origin: hue 0=blue, 120=red, 240=green (verified vs the
  ;; VT340 colour map / wezterm#775). Full-saturation, mid-lightness primaries.
  (let [pixel (fn [h] (let [s (e/feed-str (e/make 3 10)
                                          (str ESC "Pq#0;1;" h ";50;100#0~" ESC "\\"))]
                        (aget ^ints (:argb (first (:images s))) 0)))]
    (is (= (unchecked-int 0xffff0000) (pixel 120)) "hue 120 = red")
    (is (= (unchecked-int 0xff0000ff) (pixel 0))   "hue 0 = blue")
    (is (= (unchecked-int 0xff00ff00) (pixel 240)) "hue 240 = green")))

(deftest sixel-images-alt-screen-and-erase
  (testing "a primary-screen image is hidden on the alt screen, restored on exit"
    (let [s0 (e/feed-str (e/make 6 20) (str ESC "Pq#0;2;100;0;0#0~~~~" ESC "\\"))]
      (is (= 1 (count (:images s0))) "image placed on the primary screen")
      (let [alt  (e/feed-str s0 (str ESC "[?1049h"))
            back (e/feed-str alt (str ESC "[?1049l"))]
        (is (empty? (:images alt)) "images hidden while on the alt screen")
        (is (= 1 (count (:images back))) "and restored on exit"))))
  (testing "ED 2 (clear screen) drops the on-screen image"
    (let [s (e/feed-str (e/make 6 20) (str ESC "Pq#0;2;100;0;0#0~~~~" ESC "\\" ESC "[2J"))]
      (is (empty? (:images s)) "clear removed the on-screen image"))))

(deftest non-sixel-dcs-is-ignored
  ;; a DCS whose introducer is not `<digits;>* q` (e.g. DECRQSS `$q…`) must not be
  ;; fed to the sixel decoder.
  (let [s (e/feed-str (e/make 6 20) (str ESC "P$q\"p" ESC "\\" "x"))]
    (is (empty? (:images s)) "no image from a non-sixel DCS")
    (is (= "x" (e/line-text s 0)) "and the terminal keeps working")))

(deftest insert-replace-mode-irm
  (testing "IRM (CSI 4h) shifts the row right as chars arrive; CSI 4l restores overwrite"
    (let [s (e/feed-str (e/make 2 10) (str "abc" ESC "[1;1H" ESC "[4h" "XY"))]
      (is (= "XYabc" (e/line-text s 0)) "XY inserted, abc shifted right")
      (is (contains? (:modes s) :insert)))
    (let [s (e/feed-str (e/make 2 10) (str "abc" ESC "[1;1H" ESC "[4h" "XY" ESC "[4l" ESC "[1;1H" "Z"))]
      (is (= "ZYabc" (e/line-text s 0)) "after 4l printing overwrites again"))))

(deftest overlong-utf8-rejected
  (testing "an overlong 2-byte encoding of '/' (0xC0 0xAF) becomes U+FFFD, not '/'"
    (let [s (e/feed (e/make 2 10) (byte-array (map unchecked-byte [0xc0 0xaf])))]
      (is (= (str (char 0xfffd)) (e/line-text s 0)) "overlong slash rejected to the replacement char")))
  (testing "a minimal 2-byte encoding still decodes (é = 0xC3 0xA9)"
    (let [s (e/feed (e/make 2 10) (byte-array (map unchecked-byte [0xc3 0xa9])))]
      (is (= "é" (e/line-text s 0))))))

(deftest sos-pm-apc-consumed
  (testing "an APC string (ESC _ … ST) is swallowed, not printed as garbage"
    (is (= "after" (e/line-text (e/feed-str (e/make 2 20) (str ESC "_payload" ESC "\\" "after")) 0))))
  (testing "PM (ESC ^) and SOS (ESC X) are consumed likewise"
    (is (= "x" (e/line-text (e/feed-str (e/make 2 20) (str ESC "^stuff" ESC "\\" "x")) 0)))
    (is (= "y" (e/line-text (e/feed-str (e/make 2 20) (str ESC "Xstuff" ESC "\\" "y")) 0)))))

(deftest alt-screen-1047-and-cursor-1048
  (testing "DECSET 1047 enters/exits the alt screen"
    (is (contains? (:modes (e/feed-str (e/make 3 10) (str "home" ESC "[?1047h"))) :alt-screen))
    (let [s (e/feed-str (e/make 3 10) (str "home" ESC "[?1047h" "alt" ESC "[?1047l"))]
      (is (= "home" (e/line-text s 0)) "primary restored on exit")))
  (testing "DECSET 1048 saves the cursor; 1048l restores it"
    (let [s (e/feed-str (e/make 3 10) (str ESC "[2;5H" ESC "[?1048h" ESC "[1;1H" ESC "[?1048l"))]
      (is (= [1 4] (:cursor s)) "cursor restored to the saved position"))))

(deftest soft-hyphen-is-zero-width
  ;; U+00AD (SOFT HYPHEN, category Cf) takes no cell — it composes onto the base.
  (let [s (e/feed-str (e/make 2 10) (str "a" (char 0xad) "b"))]
    (is (= [0 2] (:cursor s)) "the soft hyphen consumed no column")))

(deftest resize-clamps-saved-cursor-and-alt-state
  (testing "DECRC after a shrink restores a clamped cursor; printing works (was: IndexOutOfBounds)"
    (let [s (-> (e/make 24 80)
                (e/feed-str (str ESC "[20;70H" ESC "7"))   ; save deep in the old geometry
                (e/resize 5 10)
                (e/feed-str (str ESC "8" "x")))]           ; restore + print
      (is (= [4 9] (:cursor s)) "restored cursor clamped into the new bounds")
      (is (= "x" (subs (e/line-text s 4) 9 10)) "and the print landed")))
  (testing "resizing while ON the alt screen resizes the saved primary too (was: painter crash on exit)"
    (let [s (-> (e/make 5 10)
                (e/feed-str (str "primary" ESC "[?1049h" "alt"))
                (e/resize 8 20)
                (e/feed-str (str ESC "[?1049l")))]
      (is (= [8 20] [(count (:grid s)) (count (first (:grid s)))])
          "the restored grid matches the current geometry")
      (is (vector? (e/scrollback-view s 0)) "the render view materializes")
      (is (= "primary" (e/line-text s 0)) "primary content survived, reflowed"))))

(deftest csi-colon-and-embedded-controls
  (testing "a colon subparameter (SGR 38:5:…) consumes the whole sequence, never printing its tail"
    (let [s (e/feed-str (e/make 3 20) (str ESC "[38:5:196m" "X"))]
      (is (= "X" (e/line-text s 0)) "only the real text prints")))
  (testing "a C0 control inside a CSI executes and the sequence continues (ECMA-48)"
    ;; BS mid-sequence moves the cursor; CHA 1 still applies afterwards
    (let [s (e/feed-str (e/make 3 20) (str "ab" ESC "[" (char 8) "1G" "Z"))]
      (is (= "Zb" (e/line-text s 0)))))
  (testing "ESC inside a CSI restarts the escape instead of dumping text"
    (let [s (e/feed-str (e/make 3 20) (str ESC "[1" ESC "[31m" "x"))]
      (is (= "x" (e/line-text s 0)) "no sequence bytes printed")
      (is (= 1 (:fg (get-in s [:grid 0 0]))) "the restarted SGR applied"))))

(deftest osc-decodes-utf8
  (testing "a non-ASCII title survives (was: byte-per-char mojibake)"
    (is (= "héllo→" (:title (e/feed-str (e/make 3 10) (str ESC "]0;héllo→" (char 7)))))))
  (testing "a non-ASCII hyperlink URI survives too"
    (let [s (e/feed-str (e/make 2 40) (str ESC "]8;;https://x.io/päth" ESC "\\" "L"))]
      (is (= "https://x.io/päth" (:link (get-in s [:grid 0 0])))))))

(deftest alt-1047-switches-without-cursor-restore
  ;; 1049 = 1047 + a DECSC-style save; plain 1047 must NOT move the cursor back
  (let [s (e/feed-str (e/make 5 10) (str "primary" ESC "[?1047h" ESC "[2;2H" ESC "[?1047l"))]
    (is (= "primary" (e/line-text s 0)) "the primary grid is restored")
    (is (= [1 1] (:cursor s)) "…but the cursor stays where the alt session left it"))
  (let [s (e/feed-str (e/make 5 10) (str ESC "[3;3H" ESC "[?1049h" ESC "[1;1H" ESC "[?1049l"))]
    (is (= [2 2] (:cursor s)) "1049 still restores the saved cursor")))

(deftest wide-char-at-last-column-without-autowrap-is-discarded
  ;; writing it would overwrite its own lead with the spacer and leave an orphan
  (let [s (e/feed-str (e/make 3 4) (str ESC "[?7l" "abc" "世"))]
    (is (= "abc" (e/line-text s 0)) "the wide char that can't fit is not displayed")
    (is (not-any? :wide-cont (first (:grid s))) "no orphaned spacer in the row")))

(deftest ris-keeps-scrollback-and-cell-size
  (let [s (-> (e/set-cell-px (e/make 3 10) 8 16)
              (e/feed-str (str "a\r\nb\r\nc\r\nd\r\ne" ESC "c")))]
    (is (clojure.string/blank? (e/text s)) "the screen is reset")
    (is (= 2 (e/max-scroll s)) "saved lines survive RIS (only ED 3 clears them)")
    (is (= [8 16] (:cell-px s)) "the widget-provided cell size survives")))

(deftest erase-drops-only-the-images-it-touches
  (let [img-at (fn [row] (str ESC "[" (inc row) ";1H" ESC "Pq#0;2;100;0;0#0~" ESC "\\"))]
    (testing "ED 0 (cursor→end) drops an image below the cursor, keeps one above"
      (let [s (e/feed-str (e/set-cell-px (e/make 6 20) 8 6)
                          (str (img-at 0) (img-at 4) ESC "[3;1H" ESC "[0J"))]
        (is (= 1 (count (:images s))) "the image below the cursor is gone")
        (is (= 0 (:line (first (:images s)))) "the one above survives")))
    (testing "ED 1 (start→cursor) is the mirror image"
      (let [s (e/feed-str (e/set-cell-px (e/make 6 20) 8 6)
                          (str (img-at 0) (img-at 4) ESC "[3;1H" ESC "[1J"))]
        (is (= 1 (count (:images s))))
        (is (= 4 (:line (first (:images s)))) "the one below the cursor survives")))))

(deftest sgr-intensity-blink-conceal
  (let [attrs #(-> (e/feed-str (e/make 2 10) (str ESC "[" % "m" "x"))
                   (get-in [:grid 0 0]) :attrs)]
    (is (= #{:faint} (attrs "2")) "SGR 2 sets faint")
    (is (= #{:blink} (attrs "5")))
    (is (= #{:conceal} (attrs "8")))
    (is (= #{} (attrs "1;2;22")) "SGR 22 clears BOTH bold and faint (normal intensity)")
    (is (= #{} (attrs "5;25")))
    (is (= #{} (attrs "8;28")))))

(deftest alt-screen-images-track-alt-scrolling
  ;; :base is primary-anchored and frozen on the alt screen, so alt images ride
  ;; a full-screen scroll by shifting their anchor line (and die off the top)
  (let [s  (-> (e/set-cell-px (e/make 4 20) 8 6)
               (e/feed-str (str ESC "[?1049h" ESC "[4;1H" ESC "Pq#0;2;100;0;0#0~" ESC "\\")))
        l0 (:line (first (:images s)))
        s' (e/feed-str (assoc s :cursor [3 0]) "\n")]      ; LF at the bottom scrolls the alt grid
    (is (= (dec l0) (:line (first (:images s')))) "the image moved up with the content")
    ;; the cursor sits at the bottom after each LF-at-bottom, so more LFs keep scrolling
    (let [gone (e/feed-str s' (apply str (repeat 10 "\n")))]
      (is (empty? (:images gone))
          "scrolled past the top → evicted (the alt screen has no history)"))))

(deftest dsr6-is-region-relative-under-origin-mode
  (let [[_ out] (e/take-out (e/feed-str (e/make 6 10)
                                        (str ESC "[2;4r" ESC "[?6h" ESC "[1;1H" ESC "[6n")))]
    (is (= (str ESC "[1;1R") (apply str (map char out)))
        "CPR reports 1;1 at the region origin, not the absolute 2;1")))

(deftest combining-mark-flood-is-capped
  ;; a zero-width mark appends to the base cell's glyph — without a cap that is
  ;; an unbounded per-cell memory growth from a hostile stream
  (let [s (e/feed (e/make 3 10)
                  (concat [(int \a)] (apply concat (repeat 1000 [0xcc 0x81]))))]
    (is (<= (count (:glyph (get-in s [:grid 0 0]))) 32) "the cell glyph stays bounded")))

(deftest intermediate-bytes-are-capped
  ;; ESC[ followed by an endless run of 0x20-0x2F must not grow parser state
  (let [s (e/feed (e/make 3 10) (concat [0x1b 0x5b] (repeat 10000 0x20)))]
    (is (<= (count (:inter (:parser s))) 8) "CSI intermediates capped"))
  (let [s (e/feed (e/make 3 10) (concat [0x1b 0x28] (repeat 10000 0x20)))]
    (is (<= (count (:inter (:parser s))) 8) "escape intermediates capped")))

(deftest image-pixel-budget-evicts-oldest
  ;; :image-budget makes the (normally 64 MiB) budget testable: two 4×6 images
  ;; are 96 bytes each — a 100-byte budget keeps only the newest
  (let [s (-> (e/make 6 20)
              (assoc :image-budget 100)
              (e/feed-str (str ESC "Pq#0;2;100;0;0#0~~~~" ESC "\\"
                               ESC "Pq#0;2;0;100;0#0~~~~" ESC "\\")))]
    (is (= 1 (count (:images s))) "over budget → oldest evicted")
    (is (= (unchecked-int 0xff00ff00) (aget ^ints (:argb (first (:images s))) 0))
        "the survivor is the newer (green) image")))

(deftest bel-is-counted
  (let [s (e/feed (e/make 2 10) (byte-array [(int \a) 7 (int \b) 7]))]
    (is (= 2 (:bell s)) "each BEL increments the counter")
    (is (= "ab" (e/line-text s 0)) "and prints nothing")))

(deftest parser-fuzz-invariants
  ;; Generative guard the hand-written cases can't be: feed many random byte
  ;; streams (seeded → deterministic, no test.check dependency so it stays
  ;; dependency-light) and assert the parser upholds its invariants — it never
  ;; throws, the grid stays rectangular at the declared size, the cursor stays in
  ;; bounds, and every untrusted-input cap holds. This is the class of test that
  ;; would have surfaced the unbounded sixel decode before it shipped.
  (let [rng   (java.util.Random. 42)
        ;; bias the byte distribution toward ESC + control + CSI/OSC/DCS/sixel
        ;; punctuation so those parser states are actually reached, not just
        ;; printable ASCII that never leaves :ground.
        specials (byte-array (map int [\[ \] \P \; \q \# \! \~ \0 \2 \h \l \m \r \? \: \7 \8]))
        rbyte (fn []
                (let [r (.nextInt rng 100)]
                  (unchecked-byte
                   (cond (< r 15) 0x1b
                         (< r 35) (aget specials (.nextInt rng (alength specials)))
                         (< r 55) (.nextInt rng 0x20)          ; C0 controls
                         (< r 75) (+ 0x20 (.nextInt rng 0x5f)) ; printable
                         :else    (.nextInt rng 256)))))]      ; anything, incl. high/UTF-8
    (dotimes [_ 400]
      (let [n     (.nextInt rng 300)
            bytes (byte-array (repeatedly n rbyte))
            rows  (inc (.nextInt rng 12))
            cols  (inc (.nextInt rng 40))
            ;; feed half, RESIZE mid-stream (the widget does this while the
            ;; child keeps writing — stale :saved/:alt geometry after a resize
            ;; is exactly the class the hand-written cases missed), feed the rest
            half  (quot n 2)
            rows' (inc (.nextInt rng 12))
            cols' (inc (.nextInt rng 40))
            s     (-> (e/set-cell-px (e/make rows cols) 8 16)  ; cell-px on → exercise sixel advance
                      (e/feed (java.util.Arrays/copyOfRange bytes 0 half))
                      (e/resize rows' cols')
                      (e/feed (java.util.Arrays/copyOfRange bytes half n)))]
        ;; reaching here means feed didn't throw; now the structural invariants:
        (is (= rows' (count (:grid s))) "grid keeps its row count")
        (is (every? #(= cols' (count %)) (:grid s)) "every row keeps its column count")
        (let [[cr cc] (:cursor s)]
          (is (and (<= 0 cr) (< cr rows') (<= 0 cc) (< cc cols')) "cursor stays in bounds"))
        (is (vector? (e/scrollback-view s (.nextInt rng (inc (e/max-scroll s)))))
            "the render view materializes at any scroll offset")
        (is (every? #(and (<= (:w %) 4096) (<= (:h %) 4096)) (:images s)) "sixel images stay bounded")
        (is (<= (count (:osc (:parser s))) 4096) "OSC buffer cap held")
        (is (<= (count (:inter (:parser s))) 8) "intermediates cap held")
        (is (<= (count (:dcs (:parser s))) (* 1024 1024)) "DCS buffer cap held")))))
