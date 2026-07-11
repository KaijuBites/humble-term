# humble-term.emulator

A **pure** VT100/xterm terminal emulator: a state machine that turns a PTY byte
stream into a screen model — `(feed screen bytes) → screen`. No IO, no threads,
no rendering.

This is the parsing layer of [humble-term](../README.md), split out so it can be
used on its own. It has **zero third-party dependencies** (only `clojure.string`
and `java.lang.Character`), which means it runs unmodified on **babashka** — many
Clojure VT parsers can't, because they pull `schema` / `clojure.core.match` /
records that babashka's interpreter rejects.

## Use it

```clojure
;; JVM, straight from git — just this subdirectory, no HumbleUI/pty4j.
io.github.KaijuBites/humble-term {:git/url "https://github.com/KaijuBites/humble-term"
                                  :git/tag "v0.1.0"
                                  :git/sha "…"   ; clojure -X:deps git-resolve-tags
                                  :deps/root "emulator"}
```

```clojure
(require '[humble-term.emulator :as vt])

(-> (vt/make 24 80)
    (vt/feed-str (str "hi\rX" (char 27) "[31mworld"))  ; CR overwrite + a colour
    (vt/text))                                          ; => the resolved screen text
```

It correctly resolves cursor motion, erases, scroll regions, wide (CJK/emoji) and
combining characters, DEC line-drawing + national charsets, and queues device
reports — the things a regex "strip-ANSI" gets wrong. Handy for scraping TUI
output, rendering recordings to text, or golden-file fixtures.

### On babashka

```bash
cd emulator
bb -e '(require (quote [humble-term.emulator :as vt]))
       (println (vt/text (vt/feed-str (vt/make 3 10) "abc\rX")))'   ;; => Xbc
```

## Public API
`make` · `feed` / `feed-str` · `text` / `line-text` · `scrollback-view` ·
`max-scroll` · `resize` · `take-out` (device-report bytes to send back — pure;
`take-out!` remains as a deprecated alias) · `set-cell-px` (tell the emulator
the font cell size so a sixel can advance the cursor by its exact height).

It also decodes **sixel** graphics (`DCS q … ST`) into `:images` — pure
`{:line :col :w :h :argb}` maps (`:argb` an int-array of `0xAARRGGBB` pixels) for
a renderer to blit; the decode is bounded against untrusted input (see
[`../docs/SIXEL.md`](../docs/SIXEL.md)).

## Design constraint
Keep it dependency-light. **No `schema`, no `clojure.core.match`, no records** in
anything scripts must load — that constraint is exactly what keeps it
babashka-compatible.

## Tests
```bash
clojure -M:test      # from this directory — runs with only Clojure on the path
```

## License
MIT (same as humble-term). Clean-room from public specs (ECMA-48, DEC VT manuals,
xterm ctlseqs, the Williams parser diagram) — no terminal-emulator source consulted.
