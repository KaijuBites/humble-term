# Security

humble-term runs a **real child process in a PTY** (via pty4j) and parses the
**untrusted byte stream** it writes back. Two trust boundaries matter: the
process you spawn, and the output that process emits.

## The process you spawn

`(start {:command …})` executes a program with a PTY attached, inheriting the
JVM's environment (plus `TERM=xterm-256color`). It is exactly as privileged as
the JVM. **You choose the command** — humble-term does not sanitize or sandbox
it. Don't feed a caller-controlled string as `:command`; pass an explicit vector
(`["bash" "-l"]`), and set `:env`/`:dir` deliberately if the child should not see
the host environment.

## The output the process emits

The child's stdout/stderr is arbitrary bytes — including from *its* children, or
from anything it `cat`s. The emulator (`humble-term.emulator`) is a **pure state
machine** with no IO, so a malicious stream cannot read files, open sockets, or
execute code through it. It is hardened against the stream itself:

| Vector | Defense |
|--------|---------|
| **Out-of-range or overlong UTF-8** (a `0xf5`–`0xf7` lead, continuations encoding > U+10FFFF or a surrogate, or a non-minimal/overlong encoding such as `0xC0 0xAF` → `/`) | The code point is validated (range, surrogate, and minimum-for-length) before `Character/toChars`; anything illegal becomes U+FFFD instead of throwing or smuggling a control character. |
| **Numeric-parameter overflow** (`ESC[<many digits>m`) | CSI parameters saturate at 65535; sixel numeric params saturate at 1,000,000 (no unbounded `(* 10 …)` → no long-overflow throw). |
| **State-growth DoS** (unterminated OSC, a flood of `;` parameters or intermediate bytes, a long DCS payload, a combining-mark flood) | The OSC string is length-capped (4096), the CSI parameter list (256) and intermediate-byte list (8) are length-capped, the DCS payload is accumulated in O(1)-append form and length-capped (1 MiB) — no quadratic re-`str` on the growing buffer — and a cell's glyph (base + combining marks) is capped at 32 chars, so a mark flood cannot grow one cell without bound. |
| **Sixel resource-exhaustion** (`ESC P q !999999999~ …`) | The decoded image is clamped to 4096×4096: the run-length repeat, pixel map, `int-array` allocation, and the resulting cursor advance are all bounded, so a small payload cannot hang or OOM the parser. |
| **Cursor escaping the grid** (IND/RI with the cursor outside a scroll region) | LF/IND and RI clamp the cursor to the screen, so they can't corrupt the grid or index out of bounds. |

These bounds are constants at the top of `emulator.clj`; a genuinely untrusted
source can be tightened further by lowering them.

## Clipboard

- **Paste** into a bracketed-paste-aware app strips any embedded `ESC[201~` from
  the clipboard text, so crafted clipboard content cannot close the paste bracket
  early and inject bytes the app treats as typed input.
- **Window title** (OSC 0/2) is delivered verbatim (UTF-8-decoded) to your
  `:on-title` callback and may contain control characters. If you render it in a
  native title bar or log it, sanitize it there.
- **Hyperlink URIs (OSC 8)** are attacker-controlled — anything the child (or
  whatever it `cat`s) prints can embed one. The widget only underlines and hands
  the raw URI to your `:on-link` on Ctrl+click; if your handler opens it (e.g.
  `xdg-open`), allowlist schemes first (`https`/`http`), or a crafted stream can
  hand you `file://` or an arbitrary custom-scheme URI.

## Residual limits (caller's responsibility)

- **No wall-clock bound on a single render/feed.** A pathological but well-formed
  stream can still be CPU-heavy to parse. `feed` is pure and cheap per byte, but
  volume is unbounded — apply back-pressure at the PTY if you accept a fully
  untrusted producer.
- **Live parsed surfaces**: charset switching, DCS/sixel decoding, and mouse
  reporting are implemented, bounded per the table above; each is a pure state
  transition with no IO.

## Reporting

This is a personal/experimental library with no formal security process. Open an
issue, or contact the maintainer privately for anything sensitive.
