# Sixel graphics — design notes

humble-term decodes sixel (`DCS q … ST`) inline images and blits them onto the
Skija canvas. Graphics *in* the terminal — a thing almost no terminal ships, and
a natural fit for a backend that already paints every glyph with the GPU.

## The split: a pixel-agnostic emulator

The emulator is a pure `(feed screen bytes) → screen` state machine that works in
**cells**, not pixels, and runs under babashka. Sixel is the one feature with an
inherently pixel-shaped question — "how far down does the cursor go past an
image?" — so the pixel size enters as **explicit, optional config**, never as a
HumbleUI/Skija dependency:

- `decode-sixel` turns the payload into a packed `0xAARRGGBB` int-array plus
  `w`/`h` — pure arithmetic, no rendering.
- Each image is stored as `{:line :col :w :h :argb}` where `:line` is an
  **absolute line number**, not a live-grid row.
- `set-cell-px` lets the widget tell the emulator its font cell size; the
  emulator uses only the height, and only to place the cursor.

The widget builds a Skija `Image` from the int-array (`makeRasterFromBytes` +
`ImageInfo/makeN32`, N32 little-endian = BGRA), caches it, and draws it.

## Why absolute-line anchoring

The screen is a window over `scrollback ++ grid`. If an image is pinned to a
*live-grid row*, it has to be re-shifted on every scroll and it vanishes the
moment it leaves the live screen. Pinning it to the **absolute line** it was
emitted on makes it scroll-invariant: `:base` (the absolute line of grid row 0)
advances as content scrolls off the top, and the widget places any image at

    screen-row = image-line − base + scroll

so it renders wherever that line currently sits — **including up in the
scrollback**. Images are evicted when their line falls out of retained history,
bounded by a total-pixel byte budget (a 10×10 icon and a full-screen render no
longer cost the same, the way a flat count would).

## v1 → v2: which "limitations" were walls, and which were choices

The first cut shipped the honest core — decode, blit, scroll-tracking — with
three documented limits. Two were conservatism; one was a real design boundary.
All three are resolved in v2:

| v1 limit | What it actually was | v2 |
|----------|----------------------|----|
| Images only in the live view | **Conservatism.** Images already carried their own pixels and tracked scroll; the paint pass was just gated to `scroll = 0` to avoid drawing at a stale position. | Absolute-line anchoring → images render in scrollback. |
| Flat cap of 32 images | **An arbitrary memory guard.** A tiny icon and a full-screen image counted the same. | History-based eviction + a total-pixel byte budget. |
| Cursor advance ≈ one line | **A real boundary.** The emulator is pixel-free by design and cannot convert image-pixels → rows without a cell height it deliberately doesn't hold. | The widget supplies the cell height via `set-cell-px`; the cursor now drops the exact `ceil(img-h / cell-h)` rows. |

The distinction matters: only the third was a genuine "can't from here" — and even
that was a *deliberate tradeoff* (keep the core pixel-clean), dissolved by letting
the pixel size in through a narrow, explicit door rather than by coupling the
emulator to the renderer.

## Since v2

- Primary DA advertises sixel (`ESC[?62;4;22c`), so capability-probing clients
  (img2sixel, chafa, notcurses) emit sixel instead of falling back to ASCII;
  the widget also reports the PTY pixel size (TIOCGWINSZ), so they can size
  images to cells.
- Display erases (ED 0/1/2) remove the images whose rows they touch
  (row-granular, like xterm); RIS keeps only scrollback images.
- Images drawn on the alt screen track full-screen alt scrolling (their anchors
  shift; anything pushed above the top is dropped — the alt screen has no
  history).

## Still deferred (documented, not hidden)

- No default 16-colour palette — colour registers never defined render white.
- No transparency / background colour select (`Pc` with `0` sixels).
- No `DECSDM` sixel-scrolling-mode variations; cursor lands at the image's
  column on the line below.
- Region-scroll (a scroll region narrower than the screen) does not re-anchor
  images; anchoring tracks full-screen scrolls, which is how content that emits
  sixel actually scrolls.
- `resize` reflow does not re-anchor images to their reflowed text (their
  absolute line and column stay put).

## Future idea — a sixel test runner

A Clojure test runner that emits **sixel** for its output: red/green suite
grids, timing sparklines, a coverage heatmap, a pass/fail bar. Because
humble-term decodes sixel, it renders in Tezcatl's embedded terminal — and, for
free, in any sixel-capable host (foot, wezterm, mlterm, xterm `-ti vt340`,
contour). The one real piece of engineering is capability detection (Primary DA
reports `4` for sixel) with an ASCII fallback where it's absent — kitty and
iTerm2 use their own image protocols, and several terminals have none.

And if it only ever looks great inside Tezcatl, that alone is worth it: Tezcatl
is the guaranteed-sixel home that justifies building it at all.
