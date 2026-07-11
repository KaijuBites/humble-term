# humble-term

A terminal-emulator widget for [HumbleUI](https://github.com/HumbleUI/HumbleUI)
— a real PTY (via [pty4j](https://github.com/JetBrains/pty4j)), a clean-room
VT100/xterm emulator, and a Skija-painted character grid. Runs interactive
programs (`vim`, `htop`, pagers, prompts), not just piped command output.

There is no existing terminal widget for HumbleUI; this fills that gap.

## Layers

- **`humble-term.emulator`** — a *pure* state machine: `(feed screen bytes)
  → screen`. No IO, no threads, no rendering. HumbleUI-free and dependency-
  free; usable to drive any renderer. Implemented from public specs only. It
  lives in **[`emulator/`](emulator/README.md)** as its own zero-dep artifact —
  consumable on its own (`:deps/root "emulator"`) and **babashka-compatible**,
  independent of everything below.
- **`humble-term.widget`** — the HumbleUI/Skija component + pty4j glue.
  `(start opts)` spawns the PTY + reader thread and returns a handle;
  `[render handle opts]` is the HumbleUI component (a `ui/focusable` that owns
  keyboard input while focused, repaints on output, and does select-to-copy,
  paste, and scrollback); `(stop! handle)` tears it down.

## Status

Emulator: v1 subset (enough for bash/vim/less/htop) — CSI cursor/erase/
insert-delete/scroll-region, SGR incl. 256-color + truecolor, alt-screen,
autowrap + deferred wrap, insert mode (IRM), UTF-8 with **double-width
(CJK/emoji) and combining characters**, **charset switching** (DEC Special
Graphics box-drawing + national replacement sets), OSC title + OSC-8 hyperlinks,
**sixel graphics** (DCS), DSR/DA reports. Unit-tested.

Widget: usable — mouse select-to-copy, mouse-wheel scrollback, clipboard
paste (bracketed-paste aware), **mouse reporting** (apps like vim/tmux/htop
drive the mouse; hold Shift to select locally), programming **ligatures**
(`:font-path` a ligature font), **OSC-8 hyperlinks** (underlined, Ctrl+click →
`:on-link`), **resize reflow**, **sixel graphics** (inline bitmaps — a thing
almost no terminal delivers), and a themeable palette. Unit-tested.

Not yet supported: Windows ConPTY (Linux-only for now).

Sixel: images are anchored to an absolute line, so they render wherever that
line sits — **live view and up in the scrollback** — the cursor advances the
exact `ceil(image-height / cell-height)` rows past an image, and images are
bounded by a pixel budget and evicted with their history. Deferred: a default
colour palette, transparency, and `DECSDM` scrolling modes. Design rationale and
the v1→v2 reasoning are in [`docs/SIXEL.md`](docs/SIXEL.md).

## Use

```clojure
;; deps.edn — the tagged release, straight from git
io.github.KaijuBites/humble-term
{:git/url "https://github.com/KaijuBites/humble-term"
 :git/tag "v0.1.0"
 :git/sha "…"}   ; fill in with: clojure -X:deps git-resolve-tags
```

```clojure
(require '[humble-term.widget :as term])

;; spawn a shell, then drop the component anywhere in your HumbleUI tree.
;; start opts: :command (a vector), :env, :dir (working directory), :cols/:rows
;; (the initial PTY size), and callbacks :on-title / :on-exit / :on-error /
;; :on-bell. :on-exit fires only when the child exits on its own — stop! is silent.
(def t (term/start {:command ["bash" "-l"] :on-title #(println "title:" %)}))
[term/render t {}]

;; optional theming via render opts (0xAARRGGBB ints; :palette is 16 RGB ints;
;; :font-size in logical px, default 13; :scroll-step rows per wheel notch):
[term/render t {:fg 0xffe0e0e0 :bg 0xff101010 :font-size 15}]

;; Pick a ligature font (Fira Code / JetBrains Mono) for programming ligatures
;; (-> ⇒ != >= …) — by family name (the ergonomic way) or by an explicit .ttf
;; path (for a bundled font). With neither, an installed ligature family is used
;; if present, else a plain monospace fallback.
[term/render t {:font-family "Fira Code"}]
[term/render t {:font-path "/usr/share/fonts/FiraCode-Regular.ttf"}]  ; takes precedence

;; …and when you're done:
(term/stop! t)
```

**Keys & mouse** (while the widget is focused): typing and control keys go to
the child program; **Ctrl+Shift+C** copies the mouse selection and
**Ctrl+Shift+V** pastes (plain Ctrl+C still sends `^C`; pasted newlines become
CR, as terminals do). **Shift+PageUp/PageDown** page through local history. Drag
with the primary mouse button to select text (the selection is anchored to the
content, so it survives scrolling); the mouse wheel scrolls back through history
— on the alt screen (vim, less) it sends arrow keys instead, so full-screen apps
scroll their own content.

Cursor, navigation, and function keys (arrows, Home/End, PageUp/Down,
Insert/Delete, F1–F12) carry their Ctrl/Alt/Shift modifiers in the xterm
`ESC[1;<mod>` form, so Ctrl+←/→ word-nav and modified function keys reach the
child. **Alt+&lt;letter&gt;** is sent as the readline meta/ESC-prefix
(`Alt+b`→`ESC b`, `Alt+f`→`ESC f`, `Alt+d`→`ESC d`), so readline word-motion
works. On this stack JWM delivers Alt+letter as *both* a modified key event and a
bare character, so the widget suppresses the duplicate character while Alt is
held. (To inspect key delivery on another platform, run the bundled key-probe —
`clojure -M:probe`, or `clojure -T:build probe` then `java -jar
target/keyprobe.jar` — and read `key-probe.edn`.)

**Tab (embedding note):** HumbleUI's `FocusController` consumes **Tab** for focus
traversal *before* it reaches a focused widget, so shell completion / indent
would never get it. Pass `(term/window-event-handler t)` as your `ui/window`'s
`:on-event` — the window's `:on-event` fires ahead of the focus controller, so
Tab reaches the child. See `dev/demoterm.clj`. **Caveat:** the window ignores
the handler's return value and always dispatches onward, so the focus controller
still sees Tab too — a no-op with a single focusable, but in a multi-focusable
app Tab will *also* move focus; hosts that need both behaviors must manage focus
themselves (see the `window-event-handler` docstring).

## Tests

```bash
clojure -M:test                 # full suite; add -e :integration to skip the live-PTY tests
```

## Development tools

Two dev tools drive the real widget on a display (both build to a self-contained
uberjar via `clojure -T:build …`):

```bash
clojure -M:demo    # a standalone terminal — the widget running a shell (ligatures, sixel, mouse, keys)
clojure -M:probe   # logs key-delivery events (used to verify Alt/meta-key handling), see dev/keyprobe.clj
```

## License

MIT (this code). Dependencies: pty4j (EPL-1.0), JNA (Apache-2.0 elected),
HumbleUI (Apache-2.0). See `THIRD_PARTY.md`. The emulator is original
clean-room work.
