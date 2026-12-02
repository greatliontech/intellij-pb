# intellij-pb

**pb — Protocol Buffers** (`com.greatliontech.pb`) for JetBrains IDEs (`2026.2+` — IntelliJ IDEA, GoLand, PyCharm, CLion, WebStorm, RustRover, Android Studio), powered natively by `pb lsp`.

## Features

- **Native JetBrains LSP integration (`pb lsp`):** Live diagnostics, Go to Definition (including into cached dependencies and read-only `google/protobuf/*.proto` Well-Known Types), Find References, Document Highlights, Selection Ranges, Hover, Completion (auto-imports, descriptor-driven custom options & textformat aggregates, and dynamic `pb.yaml` / `*.rules.yaml` completions), Symbols, Semantic Highlighting, Canonical Formatting (`pb fmt` for `.proto`, `pb.yaml`, `pb.work`, `*.rules.yaml`, and `*.test.yaml`), Safe Cross-File Rename, CodeLens (`pb.test` / `pb.test.rule`), and Quick Fixes (`fix` edits, `// pb:ignore`, missing-import insertion, unused-import removal, next field tag, and `pb dep tidy` / `pb dep download`).
- **Bundled TextMate Grammars:** Syntax highlighting and bracket/comment configuration for `*.proto` (proto2, proto3, Editions), `pb.yaml` / `pb.work` / `pb.lock`, and `*.rules.yaml` / `*.test.yaml` (with embedded CEL highlighting inside `cel:` and `replacement_cel:`).
- **Project Settings & Actions:** Configurable under *Settings | Tools | pb* (`pb` path, `-I` include roots, `--config` path, default breaking baseline) and *Tools | pb* menu actions (*Check*, *Breaking Diff Against Baseline*, *Generate*, *Tidy Dependencies*, *Download Dependencies*, *Run Rule Tests*, *Restart Language Server*).

## Requirements

- Any `2026.2+` JetBrains IDE
- `pb` on `PATH` (or configured in *Settings | Tools | pb*)

## Verification

```sh
./gradlew check buildPlugin --no-daemon
```
