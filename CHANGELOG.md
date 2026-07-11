# Changelog

All notable changes to **humble-term** are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/); this project aims to
follow [Semantic Versioning](https://semver.org/) from its first release.

## [0.1.0] — 2026-07-11

A terminal-emulator widget for HumbleUI: a real PTY (pty4j) driving a clean-room
VT100/xterm emulator, painted as a Skija character grid. Runs interactive
programs (`vim`, `htop`, pagers, prompts), not just piped output.

### Fixed (2026-07-11 deep-review round)

- **Resize vs saved state** (crashers): `resize` now reflows the saved-primary
  `:alt` grid and clamps both the `:alt` and DECSC `:saved` cursors — resizing
  while a full-screen app was open (or after a DECSC) could previously restore
  out-of-bounds geometry and throw `IndexOutOfBoundsException` in the painter
  or on the next print.
- **CSI robustness**: a colon subparameter (`ESC[38:5:196m`) now consumes the
  whole sequence instead of printing its tail as text; C0 controls execute
  mid-sequence; ESC restarts; CAN/SUB abort — in CSI, escape, OSC, and DCS
  states alike (per ECMA-48 / the Williams diagram).
- **Legacy X10 mouse reports** are written as raw ISO-8859-1 bytes — UTF-8
  encoding expanded any coordinate byte > 0x7F (windows wider than ~95 cols)
  into two bytes, corrupting reports for non-SGR apps.
- **OSC payloads decode as UTF-8** — non-ASCII titles and hyperlink URIs no
  longer arrive as byte-per-char mojibake.
- **F1–F4** send SS3 (`ESC O P`…) in both cursor-key modes, as xterm does — the
  old unmodified CSI form collided with DCH/SU.
- **DoS bounds completed**: CSI/escape intermediate bytes capped (8), and a
  cell's glyph is capped at 32 chars so a combining-mark flood can't grow one
  cell without bound (both previously unbounded, contradicting SECURITY.md).
- Wheel on the alt screen sends arrow keys (alternate-scroll) instead of
  compositing primary scrollback over a TUI; zero-delta (horizontal) scroll
  events are ignored instead of scrolling down.
- Paste converts LF/CRLF to CR (xterm behavior); the selection is anchored to
  content (absolute lines) so it survives scrolling, and copy extracts the
  selected content even when it is off-screen.
- 1047 exits the alt screen without restoring the cursor (that is 1048/1049's
  job); RIS keeps scrollback and the cell size; ED 0/1/2 remove the sixel
  images their rows touch; alt-screen sixels track alt-screen scrolling; DSR 6
  is region-relative under origin mode; a wide char at the last column with
  autowrap off is discarded instead of corrupting itself.

### Added (same round)

- Primary DA now advertises sixel + ANSI color (`ESC[?62;4;22c`) and the PTY
  gets its pixel size, so sixel-probing clients work end-to-end.
- SGR 2/5/8 (faint/blink/conceal) attributes: faint dims the foreground,
  conceal paints background only; blink is tracked (rendered steady).
- `:font-size` and `:scroll-step` render opts; a short `:palette` is rejected
  at construction. **Shift+PageUp/PageDown** page through local history.
- `:on-bell` callback (BEL is counted by the emulator); `stop!` no longer fires
  `:on-exit` (reserved for the child exiting on its own); Ctrl+Space → NUL and
  Ctrl+/ → 0x1f.
- `take-out` replaces `take-out!` (which was always pure; the alias remains,
  deprecated). Shaped text runs are cached across frames.
- CI: emulator suite runs in isolation against its own deps.edn, dev-tool
  uberjars build headless, dependency caching; `clojure -T:build probe`
  replaces the `uber` task and the two tool jars now coexist in `target/`.

### Added

- **`humble-term.emulator`** — a pure `(feed screen bytes) → screen` state
  machine (HumbleUI-free), implemented from public specs: CSI cursor/erase/
  insert-delete/scroll-region, SGR incl. 256-color + truecolor, alt-screen,
  autowrap + deferred wrap, UTF-8, OSC title, DSR/DA reports, scrollback.
- **Character-width awareness** — double-width East Asian and emoji characters
  occupy two cells (the second a `:wide-cont` spacer, and they never straddle a
  line wrap); zero-width combining marks compose onto the preceding cell.
- **Charset switching** — `ESC ( ) * +` designation into G0–G3 with `SI`/`SO`
  shifts, covering **DEC Special Graphics** (box-drawing, so `lqqk`-style ncurses
  frames render `┌──┐`) and the **national replacement sets** (UK, French,
  German, Italian, Spanish, Swedish, Finnish, Norwegian/Danish, Swiss, French-
  Canadian, Dutch — the pre-Unicode way 7-bit terminals produced accented text).
- **`humble-term.widget`** — the HumbleUI/Skija component + pty4j glue:
  `start` / `[render handle opts]` / `stop!`, with select-to-copy, paste
  (bracketed-paste aware), and mouse-wheel scrollback.
- **OSC-8 hyperlinks** — `OSC 8 ; params ; URI` tags printed cells with a link;
  the widget underlines them and calls `:on-link` with the URI on Ctrl+click
  (opening the URI is left to the consumer).
- **Programming ligatures** — glyphs are drawn in shaped runs (Skija/HarfBuzz),
  so a ligature font renders `-> ⇒ != >= …`. Choose it by family name
  (`:font-family "Fira Code"`) or by an explicit `.ttf` (`:font-path`); with
  neither, an installed ligature family is used. Runs break on colour, blanks,
  and wide chars; the exact glyph advance is the cell width so runs stay aligned.
- **Insert mode (IRM)** — `CSI 4 h` / `CSI 4 l`: printed characters shift the
  rest of the row right instead of overwriting.
- **Meta / Alt keys** — `Alt+<letter>` is sent as the readline meta escape-prefix
  (`Alt+b` → `ESC b`), `Ctrl+Alt+<letter>` as `ESC` + control byte. The duplicate
  character some platforms also emit as `:text-input` is suppressed (ASCII letters
  only, so AltGr-composed symbols still type).
- **Tab routing helper** — `window-event-handler` forwards Tab past HumbleUI's
  FocusController (which otherwise steals it) so shell completion / indent reach
  the child; wire it into the hosting `ui/window`'s `:on-event`. An optional
  `focused?` thunk gates it for multi-pane hosts.
- **Resize reflow** — soft-wrapped lines are rejoined and re-wrapped to the new
  width instead of being truncated (hard newlines preserved).
- **Sixel graphics** — inline bitmaps: a `DCS q … ST` sixel is decoded (colour
  registers in both RGB and HLS, run-length repeat, six-pixel bands) to an image and blitted onto
  the Skija canvas — graphics in the terminal, which almost no terminal delivers.
  Images are anchored to an **absolute line**, so they render wherever that line
  sits — live view **and up in the scrollback**; the cursor advances the exact
  `ceil(image-height / cell-height)` rows past an image (the widget tells the
  emulator its cell size via `set-cell-px`); images are bounded by a total-pixel
  budget and evicted with their scrollback history. Rationale and the pixel-clean
  emulator design are in [`docs/SIXEL.md`](docs/SIXEL.md).
- **Mouse reporting** — when the child enables mouse mode (DECSET 1000/1002/
  1003), clicks/drag/wheel are forwarded to it (SGR-1006 and legacy X10
  encodings, per-cell motion dedup); holding Shift bypasses to local selection.
  Toggle with the `:mouse-reporting?` render opt (default on).
- **`SECURITY.md`** — trust model for the spawned process and its untrusted
  output, and the parser hardening below.

### Fixed / hardened (untrusted-output robustness)

- Illegal UTF-8 (out-of-range or surrogate code points) now yields U+FFFD
  instead of throwing `IllegalArgumentException` and killing the reader loop.
- CSI numeric parameters saturate at 65535 instead of overflowing `long` and
  throwing; the parameter list and OSC string are length-capped (DoS bounds).
- IND/RI (line feed / reverse index) clamp the cursor to the screen when it is
  outside a scroll region — previously this corrupted the grid or indexed out
  of bounds.
- `DL` (delete-lines) no longer pushes the removed lines into scrollback.
- `ED 3` clears only the saved-lines buffer, not the visible screen.
- SGR 256-index and truecolor components are clamped to valid ranges.

### Performance

- The grid painter caches one Skija `Paint` per color instead of allocating a
  native `Paint` per cell per frame.
