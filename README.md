<img src="src/main/resources/META-INF/pluginIcon.svg" width="80" height="80" alt="KakouneBrain icon" align="left"/>

# KakouneBrain

<br/>

[Kakoune](https://kakoune.org/) modal text editing for JetBrains IDEs, implemented natively in Kotlin/Java with **no external Kakoune installation required**.

KakouneBrain follows upstream Kakoune's selection-first editing model: every selection is an inclusive `(anchor, cursor)` pair (covering at least one character), movements replace or extend selections, and editing commands act on all active selections simultaneously.

<img src="assets/screenshot1.png" alt="screenshot of goto menu"/>

## Features

- **Native Kakoune selection model** — inclusive `(anchor, cursor)` selections with direction tracking, sticky vertical column, primary/secondary cursor highlighting, and overlapping-selection merging.
- **Multiple selections** — regex select/split (`s`, `S`), line/boundary splitting (`<a-s>`, `<a-S>`), regex filtering (`<a-k>`, `<a-K>`), line cloning (`C`, `<a-C>`), rotation (`(`, `)`, `<a-(>`, `<a-)>`), duplication (`+`), and merging (`<a-_>`, `<a-+>`).
- **Inline prompts with live preview** — non-focus-stealing prompt overlay for search (`/`, `?`, `<a-/>`, `<a-?>`), selection (`s`, `S`, `<a-k>`, `<a-K>`), shell filters (`|`, `<a-|>`, `!`, `<a-!>`, `$`), custom objects (`c`), and commands (`:`), with incremental preview, history navigation, and prompt line editing.
- **Counts & registers** — numeric counts (`0`–`9`, edited with `<backspace>`), register selection (`"<reg>`), multi-selection yank/paste registers, capture groups (`0`–`9`), history registers, and dynamic registers (`%`, `.`, `#`, `_`).
- **All text-object modes** — `<a-i>`, `<a-a>`, `[`, `]`, `{`, `}`, `<a-[>`, `<a-]>`, `<a-{>`, `<a-}>`, `<a-I>`, and `<a-A>`, including nested and custom delimiter objects.
- **Modes & overlays** — Normal, Insert, one-shot Normal (`<a-;>`), Goto (`g`, `G`), View (`v`, locked `V`), Object, Combine (`<a-z>`, `<a-Z>`), Register, and User (`<space>`) modes with Kakoune-style autoinfo boxes.
- **Macros & repeat** — keystroke-accurate macros in `@` and `a`–`z` (`Q`, `q`) with counts and recursion checks, plus `.` (repeat last insert) and `<a-.>` (repeat last character find or text object).
- **Selection history, marks & jump list** — selection undo/redo (`<a-u>`, `<a-U>`), document-tracked marks (`z`, `Z`, `<a-z>`, `<a-Z>`), and jump navigation (`<c-s>`, `<c-o>`, `<c-i>`).
- **Instant toggle** — enable or disable cleanly at any time from the status bar icon or **Tools → Enable / Disable** without restarting the IDE.

## Key Notation

Key descriptions match Kakoune's notation:

- Single letters represent themselves (uppercase means Shift, e.g. `W` extends `w`).
- `<a-x>` = `Alt+x`, `<a-X>` = `Alt+Shift+x`
- `<c-x>` = `Ctrl+x`, `<c-X>` = `Ctrl+Shift+x`
- `<s-key>` = `Shift+key`
- Special keys: `<esc>`, `<ret>`, `<space>`, `<tab>`, `<backspace>`, `<del>`, `<left>`, `<right>`, `<up>`, `<down>`, `<home>`, `<end>`, `<pageup>`, `<pagedown>`

## Prefixes (Normal Mode)

| Key | Action |
| :--- | :--- |
| `0`–`9` | Accumulate numeric `count` for the next command |
| `<backspace>` | Remove the last digit of the pending `count` |
| `"<reg>` | Select target register `<reg>` for the next command |
| `\` | Disable auto-indent / trim-indent hooks for the next command (e.g. `\o`, `\O`) |
| `<esc>` | Clear pending `count`, register, or status (preserves selections) |

## Keybindings

### Movement & Selection

| Key | Extend | Action |
| :--- | :--- | :--- |
| `h` / `<left>` | `H` / `<s-left>` | Move left `count` characters (crosses line boundaries) |
| `j` / `<down>` | `J` / `<s-down>` | Move down `count` lines (preserves target column) |
| `k` / `<up>` | `K` / `<s-up>` | Move up `count` lines (preserves target column) |
| `l` / `<right>` | `L` / `<s-right>` | Move right `count` characters (crosses line boundaries) |
| `w` | `W` | Select to next `word` start (word + trailing horizontal blanks) |
| `e` | `E` | Select to next `word` end |
| `b` | `B` | Select to previous `word` start |
| `<a-w>` | `<a-W>` | Select to next `WORD` start (non-whitespace) |
| `<a-e>` | `<a-E>` | Select to next `WORD` end |
| `<a-b>` | `<a-B>` | Select to previous `WORD` start |
| `f<c>` | `F<c>` | Select onto `count`-th next occurrence of `<c>` |
| `t<c>` | `T<c>` | Select until `count`-th next occurrence of `<c>` |
| `<a-f><c>` | `<a-F><c>` | Select onto `count`-th previous occurrence of `<c>` |
| `<a-t><c>` | `<a-T><c>` | Select until `count`-th previous occurrence of `<c>` |
| `<a-.>` | — | Repeat last `f`/`t` character find or text-object selection |
| `m` | `M` | Select to next matching pair (`()`, `{}`, `[]`, `<>`) |
| `<a-m>` | `<a-M>` | Select to previous matching pair |
| `<a-h>` / `<home>` | `<a-H>` / `<s-home>` | Select to line start |
| `<a-l>` / `<end>` | `<a-L>` / `<s-end>` | Select to line end (before newline) |
| `x` | — | Expand selections to full lines (including trailing newline) |
| `<a-x>` | — | Trim partial lines from selections |
| `%` | — | Select entire buffer |
| `;` | — | Reduce each selection to its cursor |
| `<a-;>` | — | Flip anchor and cursor of each selection |
| `<a-:>` | — | Ensure each selection is forward (cursor at or after anchor) |
| `<c-b>` / `<pageup>` | — | Scroll one page up (`count` pages) |
| `<c-f>` / `<pagedown>` | — | Scroll one page down (`count` pages) |
| `<c-u>` | — | Scroll half a page up (`count` half pages) |
| `<c-d>` | — | Scroll half a page down (`count` half pages) |
| `<c-l>` | — | Force editor redraw |

> `word` consists of alphanumeric characters and `_`; punctuation forms separate runs. `f`/`t` also accept `<ret>` (newline) and `<tab>`.

### Changes & Insert Entry

Yanking, deleting, and pasting default to the `"` register.

| Key | Action |
| :--- | :--- |
| `i` | Enter Insert mode before each selection (preserves selection anchor) |
| `a` | Enter Insert mode after each selection (restores cursor on exit) |
| `I` | Enter Insert mode at first non-blank character of each selection's start line |
| `A` | Enter Insert mode at end of each selection's end line |
| `o` / `O` | Open `count` (default 1) auto-indented new lines below / above each selection and enter Insert mode (use `\o` / `\O` to skip auto-indent; untouched whitespace-only lines are trimmed on exit) |
| `<a-o>` / `<a-O>` | Insert `count` empty lines below / above each selection (stay in Normal mode) |
| `d` / `<a-d>` | Delete selections, with / without yanking to register |
| `c` / `<a-c>` | Delete selections and enter Insert mode, with / without yanking |
| `r<c>` | Replace every character in each selection with `<c>` |
| `.` | Repeat last insert-mode change (`i`, `a`, `I`, `A`, `o`, `O`, `c`, `<a-c>`) |
| `y` | Yank selections to register |
| `p` / `P` | Paste after / before each selection (`count` times); selects pasted text |
| `<a-p>` / `<a-P>` | Paste all yanked strings after / before each selection, selecting each |
| `R` / `<a-R>` | Replace selections with yanked text / all yanked strings |
| `>` / `<a->>` | Indent selected lines (`count` levels), skipping / including empty lines |
| `<` / `<a-<>` | Unindent selected lines (`count` levels), removing / keeping incomplete indent |
| `` ` `` / `~` / `` <a-`> `` | Convert selection to lowercase / uppercase / swap case |
| `<a-j>` / `<a-J>` | Join selected lines (preserving selections / selecting inserted spaces) |
| `&` | Align selection cursors column-wise |
| `<a-&>` | Copy indentation from main selection (or `count`-th selection) to all others |
| `@` / `<a-@>` | Convert tabs to spaces / spaces to tabs (`count` overrides tabstop) |
| `_` | Trim surrounding whitespace from each selection (dropping whitespace-only ones) |
| `<a-)>` / `<a-(>` | Rotate selection contents forward / backward (`count` sets group size) |
| `u` / `U` | Undo / redo (`count` times) |
| `<c-k>` / `<c-j>` | Move backward / forward in change history (`count` times) |
| `<a-u>` / `<a-U>` | Undo / redo selection change (`count` times) |

### Searching

Search commands default to the `/` register and populate capture groups `0`–`9`.

| Key | Action |
| :--- | :--- |
| `/` / `<a-/>` | Select next / previous regex match after / before each selection |
| `?` / `<a-?>` | Extend to next / previous regex match (drops selections that wrap) |
| `n` / `<a-n>` | Select next / previous match of current search pattern after / before main selection |
| `N` / `<a-N>` | Append next / previous match as a new main selection |
| `*` / `<a-*>` | Set search register to escaped selection(s), with / without smart `\b` word boundaries |

### Multiple Selections

`s`, `S`, `<a-k>`, and `<a-K>` default to the `/` register.

| Key | Action |
| :--- | :--- |
| `s` | Select all regex matches inside each selection (`count` selects capture group `count`) |
| `S` | Split each selection on regex matches (`count` splits on capture group `count`) |
| `<a-s>` | Split selections on line boundaries (`count` groups lines together) |
| `<a-S>` | Select first and last character of each selection |
| `C` / `<a-C>` | Duplicate selections onto the next / preceding `count` lines (skipping shorter lines) |
| `,` | Keep only the main selection (or `count`-th 1-based selection) |
| `<a-,>` | Remove the main selection (or `count`-th 1-based selection) |
| `<a-k>` / `<a-K>` | Keep selections matching / not matching regex |
| `)` / `(` | Rotate main selection forward / backward (`count` steps) |
| `<a-_>` | Ensure selections are forward and merge consecutive selections |
| `+` | Duplicate each unique selection (`count` copies, default 2) |
| `<a-+>` | Ensure selections are forward and merge overlapping selections |

### Text Objects

Prefix with a mode, then an object type (`count` chooses outer nesting level where applicable):

| Mode Key | Meaning |
| :--- | :--- |
| `<a-a>` / `<a-i>` | Select whole / inner surrounding object |
| `[` / `<a-[>` | Select to whole / inner object start |
| `]` / `<a-]>` | Select to whole / inner object end |
| `{` / `<a-{>` | Extend to whole / inner object start |
| `}` / `<a-}>` | Extend to whole / inner object end |
| `<a-A>` / `<a-I>` | Select each whole / inner nested object inside current selections |

| Object Key | Object |
| :--- | :--- |
| `b`, `(`, `)` | Parentheses `(...)` |
| `B`, `{`, `}` | Braces `{...}` |
| `r`, `[`, `]` | Brackets `[...]` |
| `a`, `<`, `>` | Angle brackets `<...>` |
| `Q`, `"` | Double-quoted string `"..."` |
| `q`, `'` | Single-quoted string `'...'` |
| `g`, `` ` `` | Grave-quoted string `` `...` `` |
| `w` / `<a-w>` | Word / WORD |
| `s` / `p` | Sentence / paragraph |
| `<space>` | Whitespace (inner excludes newlines) |
| `i` | Indentation block |
| `n` | Number (whole includes `.`) |
| `u` | Function/list argument |
| `c` | Custom object (`<open regex>,<close regex>`, escape commas with `\,`) |
| *any punctuation* | Self-delimiting pair (e.g. `<a-a>/`) |

### Goto (`g` / `G`)

Prefixing with a `count` jumps (or extends) directly to 1-based line `count` and centers it. Otherwise:

| Key | Action |
| :--- | :--- |
| `g`, `k` | Buffer top (pushes jump) |
| `j` | Start of last line (pushes jump) |
| `e` | Last character of buffer (pushes jump) |
| `h` / `l` / `i` | Line start / line end / first non-blank character |
| `u` / `d` | Up / down one display line |
| `t` / `c` / `b` | First / middle / last visible line |
| `a` | Previous editor tab (pushes jump) |
| `f` | Open file whose path is selected (pushes jump) |
| `.` | Last buffer modification position (pushes jump) |

### View (`v` / `V`)

`v` runs a single view command; `V` enters locked view mode until `<esc>` or `<c-c>`.

| Key | Action |
| :--- | :--- |
| `v`, `c` | Center main cursor vertically |
| `m` | Center main cursor horizontally |
| `t` / `b` | Place main cursor at top / bottom of viewport |
| `<` / `>` | Place main cursor at left / right edge of viewport |
| `h` / `j` / `k` / `l` | Scroll `count` columns/lines left / down / up / right (preserves selections) |

### Marks, Jump List, Macros & User Mode

| Key | Action |
| :--- | :--- |
| `Z` / `z` | Save / restore selections in register (default `^`; `a`–`z` also allowed) |
| `<a-z>` / `<a-Z>` | Combine saved selections into current / current into saved (`a` append, `u` union, `i` intersect, `<` leftmost cursor, `>` rightmost cursor, `+` longest, `-` shortest) |
| `<c-s>` | Push current selections onto the jump list |
| `<c-o>` / `<c-i>` | Jump backward / forward `count` steps in the jump list |
| `Q` | Start or stop macro recording (default `@`; `a`–`z` also allowed) |
| `q` | Replay recorded macro `count` times (default `@`; blocks self-recursion) |
| `<space>` | Enter User mode (empty by default; press `<esc>` to cancel) |

### External Shell Commands

Shell commands run via the system shell (`/bin/sh -c` on Unix, `cmd /c` on Windows, with a 10-second timeout) and default to the `|` history register. `kak_selection`, `kak_bufname`, `kak_buffile`, `kak_selection_count`, `kak_count`, and `kak_main_selection_index` are exported to the child process.

| Key | Action |
| :--- | :--- |
| `\|` | Pipe each selection through a command and replace it with stdout |
| `<a-\|>` | Pipe each selection through a command and ignore stdout |
| `!` / `<a-!>` | Insert / append and select command stdout before / after each selection |
| `$` | Pipe each selection through a command and keep those exiting with status `0` |

### Insert Mode

Standard IDE typing, arrows, `<home>`, `<end>`, `<backspace>`, `<del>`, `<ret>`, `<tab>`, and code completion work normally across all carets.

| Key | Action |
| :--- | :--- |
| `<esc>` | Dismiss active completion popup, or leave Insert mode |
| `jk` | Dismiss chord to leave Insert mode across all carets (use `j<c-v>k` for literal `jk`) |
| `<c-c>` | Leave Insert mode |
| `<c-r><reg>` | Insert contents of register `<reg>` at each caret |
| `<c-v><key>` | Insert the next keystroke literally |
| `<c-u>` | Commit current undo group |
| `<a-;>` | Execute a single Normal-mode command and return to Insert mode |
| `<c-n>` / `<c-p>` | Next / previous item when the IDE completion popup is open |

### Prompt Mode

| Key | Action |
| :--- | :--- |
| `<ret>` | Validate prompt (empty reuses default register value) |
| `<esc>`, `<c-c>` | Abort prompt (restores selections and scroll position on regex prompts) |
| `<backspace>` / `<c-h>` | Delete character left, or abort when prompt is empty |
| `<del>` / `<c-d>` | Delete character at cursor |
| `<left>` / `<c-b>`, `<right>` / `<c-f>` | Move cursor left / right |
| `<home>` / `<c-a>`, `<end>` / `<c-e>` | Move cursor to start / end |
| `<a-f>`, `<a-b>`, `<a-e>` (+ Shift for `WORD`) | Word motions |
| `<c-w>` / `<a-backspace>`, `<c-W>` | Erase to previous word / `WORD` start (into prompt clipboard) |
| `<a-d>`, `<a-D>` | Erase to next word / `WORD` start |
| `<c-k>` / `<c-u>` | Erase to end / start of prompt |
| `<c-y>` | Paste prompt clipboard |
| `<up>` / `<c-p>`, `<down>` / `<c-n>` | Prefix-filtered history navigation |
| `<c-r><reg>` | Insert main value of `<reg>` (hold `Alt` to join all values with spaces) |
| `<c-v><key>` | Insert next keystroke literally |
| `<a-;>` | Execute a single Normal-mode command and return to the prompt |

## Command Prompt (`:`)

| Command | Action |
| :--- | :--- |
| `:w`, `:write` | Save current document |
| `:wa`, `:write-all` | Save all documents |
| `:q`, `:quit`, `:db`, `:delete-buffer` | Close current editor tab |
| `:wq`, `:write-quit` | Save current document and close its tab |
| `:bn`, `:buffer-next` | Switch to next editor tab |
| `:bp`, `:buffer-previous` | Switch to previous editor tab |
| `:e <path>`, `:edit <path>` | Open file (absolute, relative to current file, or relative to project root) |
| `:echo <text>` | Display `<text>` in the status overlay |
| `:reg <name> [<value>]` | Inspect or set a register (also `:set-register`; accepts Kakoune long names like `dquote`, `slash`, `caret`) |

## Registers

- **Static (`a`–`z`, `"`, `^`, `@`)** — case-insensitive `a`–`z`; store lists of strings (one per selection).
- **History (`/`, `|`, `:`, `\`)** — deduplicated, reverse-chronological prompt history (up to 1000 entries).
- **Dynamic (read-only except `0`–`9`)** — `%` (buffer display name), `.` (current selection contents), `#` (1-based selection indices), `0`–`9` (regex capture groups), `_` (null register).

## Regex Behavior

Powered by Java's `Pattern` configured to match Kakoune's defaults:

- `.` matches newlines by default (`(?S)` disables, `(?s)` re-enables).
- `^` and `$` match `\n` line boundaries only, and transparent non-anchoring bounds ensure `^`, `$`, and `\b` respect surrounding buffer text outside the selection.
- Case-sensitive by default; `\w`, `\b`, `\d`, `\s`, and `(?i)` are Unicode-aware.
- Single and combined inline modifiers are supported: `(?i)` / `(?I)` (case), `(?s)` / `(?S)` (dotall), e.g. `(?iS)` and `(?IS)`.
- `\N` matches any non-newline character; `\h` and `\H` match Kakoune's Unicode horizontal-blank class; `\Q...\E` quotes literals.

## Differences from Upstream Kakoune & IDE Notes

- **No `kak` binary required** — everything runs inside the IDE process.
- **No Kakoune scripting/hooks/CLI** — `map`, `unmap`, `hook`, `declare-option`, `evaluate-commands`, and `:` completions are not implemented (so `<space>` user mode is currently empty; `\` disables `o`/`O` auto-indent and exit-time whitespace-only line trimming).
- **Registers vs. system clipboard** — `"` is an internal Kakoune multi-selection register and does not overwrite the OS clipboard. When idle in Normal mode (no pending count/register), `Ctrl+C` and `Ctrl+V` remain available for system clipboard copy/paste.
- **Undo tree** — IntelliJ provides a linear undo stack, so `<c-k>` and `<c-j>` map to undo/redo rather than branching change-tree traversal.
- **Trailing newlines & empty files** — unlike Kakoune (where every buffer ends with `\n`), IntelliJ documents may be empty or omit a final newline. Linewise edits and insert entry handle both cleanly without forcing a trailing newline.
- **Overlapping duplicate carets** — IntelliJ's `CaretModel` merges carets at the exact same offset visually; KakouneBrain retains the full selection list internally across Normal-mode commands (such as `+`), while entering Insert mode uses IntelliJ's deduplicated carets.
- **`jk` dismiss chord** — unlike vanilla Kakoune, typing adjacent `jk` in Insert mode deletes the `j` and exits to Normal mode (including with multiple carets); use `<esc>` / `<c-c>` as well, or `j<c-v>k` to insert literal `jk`. Other non-Kakoune shortcuts that previously conflicted with Kakoune (`;`, `,`, `X`, `r`, `` ` ``, `z`, `.`, `/`, `gd`, `gm`, `<a-j>`, `<a-k>`, `<a-p>`, `<c-i>`, `<c-j>`, `<c-k>`, `<c-r>`, `<a-w>`) follow Kakoune.
- **Indent & tab settings** — `>`, `<`, `&`, `@`, `<a-@>`, and indent objects read IntelliJ's editor/code-style tab and indent settings.

## Building & Testing

Requires JDK 25 (configured via Gradle Kotlin JVM toolchain) and IntelliJ Platform 2026.2+.

```bash
./gradlew check          # Compile, run tests, and verify plugin structure
./gradlew runIde         # Launch a sandboxed IDE with KakouneBrain installed
./gradlew buildPlugin    # Build the distributable plugin archive
```

To build against a local IDE installation instead of downloading one, pass `-PlocalPlatformPath=/path/to/ide`.

## License

MIT — see [LICENCE.txt](LICENCE.txt).
