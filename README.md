# intellij-pb

**pb — Protocol Buffers** (`com.greatliontech.pb`) for JetBrains IDEs (`2026.2+` — IntelliJ IDEA, GoLand, PyCharm, CLion, WebStorm, RustRover, Android Studio), powered natively by `pb lsp`.

## Features

- **Native JetBrains LSP integration (`pb lsp`):** Live diagnostics, Go to Definition (including into cached dependencies and read-only `google/protobuf/*.proto` Well-Known Types), Find References, Document Highlights, Selection Ranges, Hover (signatures, wire tags, resolved Editions features, comments), Completion (auto-imports, descriptor-driven custom options & textformat aggregates, and dynamic `pb.yaml` / `*.rules.yaml` completions), Symbols, Semantic Highlighting, Canonical Formatting (`pb fmt` for `.proto`, `pb.yaml`, `pb.work`, `*.rules.yaml`, and `*.test.yaml`), and Safe Cross-File Rename.
- **CodeLens & Quick Fixes:** Inline CodeLens (`pb.test` / `pb.test.rule`) to execute declarative rule tests over live unsaved buffers, deterministic CEL `fix` replacements, `// pb:ignore <RULE>` suppression insertion, missing-import insertion, unused-import removal, next available field tag, and `pb dep tidy` / `pb dep download` actions.
- **Bundled TextMate Grammars:** Syntax highlighting and bracket/comment configuration for `*.proto` (`proto2`, `proto3`, Editions), `pb.yaml` / `pb.work` / `pb.lock`, and `*.rules.yaml` / `*.test.yaml` (with embedded CEL highlighting inside `cel:` and `replacement_cel:`).
- **Read-Only Cache Protection:** Prevents accidental writes to materialized `@v/*.dir` dependency cache files and embedded `google/protobuf/*.proto` Well-Known Types via a custom `WritingAccessProvider`.

## Requirements

- Any `2026.2+` JetBrains IDE (`sinceBuild = 262`) with native LSP support
- `pb` installed on `PATH` (or configured under **Settings | Tools | pb**) — see [`greatliontech/pb`](https://github.com/greatliontech/pb)

## Installation

Download `intellij-pb-<version>.zip` (and optional `checksums.txt`) from [GitHub Releases](https://github.com/greatliontech/intellij-pb/releases), verify the SHA-256 digest, and install from disk:

```sh
sha256sum -c checksums.txt
```

1. Open **Settings | Plugins** (`Ctrl+Alt+S` / `Cmd+,`).
2. Click the gear icon and choose **Install Plugin from Disk...**.
3. Select `intellij-pb-<version>.zip` and restart the IDE when prompted.

## Configuration

Configure per-project options under **Settings | Tools | pb**:

| Field | Default | Description |
| :--- | :--- | :--- |
| **pb executable path** | `pb` | Path or command name of the `pb` executable. |
| **Include directories (`-I`, one per line)** | *(empty)* | Repeatable `-I` roots passed to `pb lsp` for manifest-free `.proto` projects. |
| **Explicit `pb.yaml` path (`--config`)** | *(empty)* | Optional `--config` path passed to `pb lsp` and CLI actions. |
| **Default breaking baseline (`--against`)** | *(empty)* | Optional baseline ref, directory, or archive pre-filled by *Breaking Diff Against Baseline...*. |

Changing the executable path, include directories, or `--config` path restarts `pb lsp` automatically.

## Menu Actions

Available under **Tools | pb**:

- **Check (Lint & Breaking)** — run `pb check` in the governing project root
- **Breaking Diff Against Baseline...** — prompt for `--against` and run `pb breaking`
- **Generate** — run `pb generate` in the governing project root
- **Tidy Dependencies** — run `pb dep tidy` in the governing project root
- **Download Dependencies** — run `pb dep download` in the governing project root
- **Run Rule Tests** — run `pb test` in the governing project root or current rule suite
- **Restart Language Server** — restart the `pb lsp` process

## Troubleshooting

- **`pb` executable not found:** Confirm `pb version` succeeds in a terminal, or set an explicit absolute path in **Settings | Tools | pb** (desktop IDE launchers on macOS/Linux often omit `~/.local/bin` or `~/go/bin` from `PATH`).
- **Inspecting LSP logs:** Check the JetBrains status-bar LSP widget or open **Help | Show Log in Files** (`idea.log`) and **pb Notifications** balloon messages.
- **Unsaved buffers during `pb dep tidy` / `pb dep download`:** `intellij-pb` prompts to save modified `pb.yaml`/`pb.work` manifests, refuses dirty `pb.lock` edits, and automatically saves dirty scoped `.proto` buffers; save any unsaved files outside the active project scope (such as external `replace` directories) manually first. Passive LSP diagnostics always inspect unsaved editor snapshots.
- **Manifest-free `.proto` folders:** List each root on its own line under **Include directories (`-I`)** in **Settings | Tools | pb**.

## Development & Verification

```sh
./gradlew check buildPlugin --no-daemon
# Or via Task:
task check
```

## License

Apache-2.0 — see [LICENSE](LICENSE).
