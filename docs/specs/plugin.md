# intellij-pb — JetBrains IntelliJ Platform Plugin Specification

`intellij-pb` (Marketplace ID `com.greatliontech.pb`, display name `pb — Protocol Buffers`) is the thin IntelliJ Platform (`2026.2+` unified/community and commercial JetBrains IDEs) client for `pb` (`pb lsp` and explicit `pb` CLI commands).

## Ownership and non-mutation invariants

- **Zero semantic duplication:** `intellij-pb` delegates all Protocol Buffers, `pb.yaml`/`pb.work`/`pb.lock`, CEL rule analysis, navigation, document highlights, selection ranges, completion (including auto-imports, custom option and textformat aggregate completions, and dynamic YAML completions), hover, semantic tokens, rename, quick fixes, and canonical formatting (`LspFormattingSupport` exclusively formatting writable local `.proto`, `pb.yaml`, `pb.work`, `*.rules.yaml`, and `*.test.yaml` documents via `pb lsp`) to `pb lsp` via the open-sourced platform LSP client API (`com.intellij.platform.lsp.integrationProvider` / `LspIntegrationProvider`).
- **No silent lockfile or disk mutation:** Background IDE sessions never run `pb dep tidy`, `pb dep download`, or `pb generate` automatically. Explicit mutating actions (`Tidy Dependencies`, `Download Dependencies`, `Generate`, and `pb.dep.tidy` / `pb.dep.download` Quick Fix CodeActions) resolve symlinks (`EvalExistingPath` parity), refuse with an error notification when `pb.lock` in the target project root has unsaved `Document` modifications, prompt to save modified governed `pb.yaml` or `pb.work` documents (including `pb.work` `use` members in unsaved `pb.work` buffers and explicit `--config` files), and flush remaining editable `.proto`/rule documents before running the CLI on disk.
- **Read-only external sources:** Materialized external module files (`**/@v/*.dir/**`) and materialized Well-Known Types (`**/wkt/<24-hex>/**`) are protected from editing in the IDE via `WritingAccessProvider` (`PbReadOnlyWritingAccessProvider`), and explicit IDE actions invoked while viewing a cached file resolve against the open project root rather than `$PBCACHE`.

## TextMate syntax bundle (`org.jetbrains.plugins.textmate`)

- Extracts and registers an immutable, content-addressed TextMate bundle (`<systemPath>/pb-textmate/<sha256>`) covering:
  - `<stem>.proto` (`source.proto` — `proto2`, `proto3`, Editions `edition = "..."`, `features.(...)`, `import option`, `export`/`local` visibility, `// pb:ignore <RULE>`)
  - `pb.yaml`, `pb.work`, `pb.lock` (`source.pb.yaml`)
  - `<stem>.rules.yaml`, `<stem>.test.yaml` (`source.pb.rules.yaml` — YAML with embedded CEL highlighting inside `cel:` and `replacement_cel:` plain, quoted, flow-mapping, and block-scalar expressions)

## Native LSP lifecycle (`PbLspIntegrationProvider`)

- Starts a project-wide `pb lsp` process (`<pbPath> lsp [-I <dir>...] [--config <file>]`, expanding `${workspaceFolder}` and anchoring relative setting paths against `project.basePath`) whenever a supported local non-directory file (`<stem>.proto`, `pb.yaml`, `pb.work`, `pb.lock`, `<stem>.rules.yaml`, `<stem>.test.yaml`) is opened (ignoring non-local archive/JAR entries).
- Intercepts client-side LSP commands via `LspCustomization.commandsCustomizer` (`LspCommandsSupport`):
  - `pb.dep.tidy` and `pb.dep.download` (triggered by `pb lsp`'s `unpinned` Quick Fix CodeActions with `projectRoot` in `arguments[0]`), refreshing `pb.lock` and governed manifests synchronously in VFS and restarting `pb lsp` so `$PBCACHE` and `pb.lock` updates take effect immediately.
  - `pb.test` and `pb.test.rule` (triggered by `pb lsp` CodeLens actions, forwarding `workspace/executeCommand` to `pb lsp` off the EDT over live unsaved buffers and surfacing HTML-escaped pass/fail notifications).
- Automatically restarts `pb lsp` when project settings under *Settings | Tools | pb* (`pbPath`, `includePaths`, `configPath`) are modified.

## Explicit IDE actions (`Tools -> pb`)

- **Check (Lint & Breaking)** (`pb check`)
- **Breaking Diff Against Baseline** (`pb breaking [--against <baseline>]`)
- **Generate** (`pb generate`)
- **Tidy Dependencies** (`pb dep tidy`)
- **Download Dependencies** (`pb dep download`)
- **Run Rule Tests** (`pb test` — targets the active `*_test.proto` / `*.test.yaml` suite or `*.rules.yaml` directory when focused, or the governing project root otherwise)
- **Restart Language Server**
