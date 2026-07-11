# Third-party components

| Component | Version | License | Notes |
|---|---|---|---|
| org.clojure/clojure | 1.12.5 | EPL-1.0 | Dependency |
| io.github.humbleui/humbleui | git SHA `ebb540a915420fc9d5c65fc6715424c6c2bbc6ab` | Apache-2.0 | The UI toolkit the widget renders on; **widget layer only** (the emulator is HumbleUI-free). Pinned to the same SHA as the reference consumer |
| io.github.humbleui/{types,jwm,skija-linux-x64} | 0.2.0 / 0.4.25 / 0.143.17 | Apache-2.0 | HumbleUI platform artifacts |
| org.jetbrains.pty4j/pty4j | 0.13.10 | EPL-1.0 (verified: bundled POM) | The pseudo-terminal — allocates the PTY and spawns the child process. Dependency only, source never copied |
| net.java.dev.jna/jna, jna-platform | 5.14.0 | Apache-2.0 / LGPL-2.1-or-later (dual) — **Apache-2.0 elected** (verified: 5.14.0 POM `<licenses>` lists both) | Transitive of pty4j; native access for the PTY syscalls |
| org.slf4j/slf4j-api | 2.0.13 | MIT (per slf4j.org/license.html) | Transitive of pty4j (logging facade) |
| org.clojure/spec.alpha, core.specs.alpha | 0.5.238 / 0.4.74 | EPL-1.0 (verified: pom `<licenses>`) | Transitive of Clojure (part of the Clojure distribution) |
| io.github.humbleui/skija-shared | 0.143.17 | Apache-2.0 (verified: pom) | Transitive of skija-linux-x64 (platform-independent core) |
| io.github.tonsky/extend-clj | 0.1.0 | MIT (verified: pom `<name>MIT`) | Transitive of HumbleUI |
| org.jetbrains.kotlin/kotlin-stdlib | 2.1.21 | Apache-2.0 (verified: pom) | Transitive of pty4j (its Kotlin runtime) |
| org.jetbrains/annotations | 24.0.1 | Apache-2.0 (verified: pom) | Transitive of pty4j |

*Scope: this table covers the **runtime** dependency closure — everything a
consumer's build resolves and ships. The rows from spec.alpha down were added
2026-07-11 after a full transitive-closure audit found them resolved-and-bundled
but unlisted. All permissive/EPL; no GPL/AGPL is present anywhere in the
dependency tree. A `licenses.edn` allowlist + the `license-check` build task
(CI-gated) enforce completeness for the runtime closure.*

Dev-time tools (never distributed, used only to build/test this repo):
cognitect test-runner (EPL-2.0, verified: repo LICENSE), clj-kondo (EPL-1.0,
verified: pom), tools.build (EPL-1.0, verified: inherited from the org.clojure
pom.contrib parent pom). All consumed across the tool boundary only.

The VT/ANSI emulator (`humble-term.emulator`) is **original, clean-room**
work, implemented solely from public specifications (ECMA-48, DEC VT manuals,
xterm `ctlseqs`, the Williams parser state diagram). No terminal-emulator
source (JediTerm or otherwise) was consulted.
