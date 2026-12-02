package com.greatliontech.pb

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.greatliontech.pb.core.PbCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class PbLspIntegrationTest {
    private val gson = Gson()

    private fun resolvePbBin(): String? {
        val envBin = System.getenv("PB_BIN")
        if (!envBin.isNullOrBlank() && File(envBin).canExecute()) {
            return envBin
        }
        val localBin = Path.of(System.getProperty("user.home"), ".local", "bin", "pb").toFile()
        if (localBin.canExecute()) {
            return localBin.absolutePath
        }
        return try {
            val p = ProcessBuilder("pb", "version").start()
            if (p.waitFor() == 0) "pb" else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Produces canonical RFC 8089 `file:///...` URIs matching LSP and IntelliJ's `LspClientDescriptor.getFileUri`.
     * (`Path.toUri().toString()` on POSIX yields single-slash `file:/...` without empty authority `//`.)
     */
    private fun toLspFileUri(path: Path): String {
        val raw = path.toAbsolutePath().normalize().toUri()
        return URI("file", "", raw.rawPath.trimEnd('/'), null).toString()
    }

    private fun writeRpcMessage(out: OutputStream, payload: Map<String, Any?>) {
        val json = gson.toJson(payload)
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        out.write(header)
        out.write(bytes)
        out.flush()
    }

    private fun readRpcMessage(input: InputStream): JsonObject {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("Unexpected EOF reading LSP header")
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val header = headerBuf.toString(StandardCharsets.US_ASCII)
        val lenMatch = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(header)
            ?: throw IllegalStateException("Missing Content-Length in header: $header")
        val contentLen = lenMatch.groupValues[1].toInt()
        val body = input.readNBytes(contentLen)
        if (body.size != contentLen) {
            throw IllegalStateException("Truncated LSP payload: got ${body.size}, want $contentLen")
        }
        return JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject
    }

    private fun awaitResponse(input: InputStream, out: OutputStream, wantId: Int): JsonObject {
        while (true) {
            val msg = readRpcMessage(input)
            if (msg.has("id") && !msg.has("method") && msg.get("id").asInt == wantId) {
                return msg
            }
            if (msg.has("id") && msg.has("method")) {
                writeRpcMessage(out, mapOf("jsonrpc" to "2.0", "id" to msg.get("id").asInt, "result" to null))
            }
        }
    }

    @Test(timeout = 60_000L)
    fun livePbLspHandshakeDefinitionAndRuleTestExecution() {
        val pbBin = resolvePbBin()
        if (pbBin == null) {
            assertTrue("pb binary must be present on PATH in CI", System.getenv("CI").isNullOrBlank())
            assumeTrue("pb binary not installed", false)
            return
        }

        val tmp = Files.createTempDirectory("intellij-pb-lsp-")
        val cacheDir = tmp.resolve("custom_pbcache")
        val wsDir = tmp.resolve("workspace")
        Files.createDirectories(wsDir.resolve("acme/v1"))
        Files.createDirectories(wsDir.resolve("rules"))

        val pbYamlFile = wsDir.resolve("pb.yaml")
        Files.writeString(
            pbYamlFile,
            """
            module: github.com/acme/demo
            deps:
              github.com/example/unpinned: v1.0.0
            """.trimIndent() + "\n",
        )

        Files.writeString(
            wsDir.resolve("acme/v1/money.proto"),
            """
            syntax = "proto3";
            package acme.v1;

            message Money {
              string currency_code = 1;
            }
            """.trimIndent() + "\n",
        )

        val protoText = """
            syntax = "proto3";
            package acme.v1;
            import "google/protobuf/timestamp.proto";
            message Order {
              google.protobuf.Timestamp created_at = 1;
              Order parent = 2;
            }
        """.trimIndent() + "\n"
        val protoFile = wsDir.resolve("acme/v1/order.proto")
        Files.writeString(protoFile, protoText)

        val rulesText = """
            celEnv: 1
            rules:
              - id: MSG_PASCAL
                kind: lint
                target: message
                severity: error
                cel: case(message.name, 'pascal') == message.name
                message: message names must be PascalCase
        """.trimIndent() + "\n"
        val rulesFile = wsDir.resolve("rules/style.rules.yaml")
        Files.writeString(rulesFile, rulesText)

        Files.writeString(
            wsDir.resolve("rules/style.test.yaml"),
            """
            cases:
              - name: bad_message_fails
                files:
                  acme/v1/x.proto: |
                    syntax = "proto3";
                    package acme.v1;
                    message bad_name {}
                want:
                  - rule: MSG_PASCAL
                    path: acme/v1/x.proto
                    line: 3
                    message: message names must be PascalCase
            """.trimIndent() + "\n",
        )

        val cmd = mutableListOf(pbBin)
        cmd.addAll(PbCore.buildLspArgs(emptyList(), "", wsDir.toString()))
        val pb = ProcessBuilder(cmd).directory(wsDir.toFile())
        pb.environment()["PBCACHE"] = cacheDir.toString()
        val proc = pb.start()

        try {
            val wsUri = toLspFileUri(wsDir)
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 1,
                    "method" to "initialize",
                    "params" to mapOf(
                        "processId" to ProcessHandle.current().pid(),
                        "rootUri" to wsUri,
                        "workspaceFolders" to listOf(mapOf("uri" to wsUri, "name" to "workspace")),
                        "capabilities" to emptyMap<String, Any>(),
                    ),
                ),
            )
            val initResp = awaitResponse(proc.inputStream, proc.outputStream, 1)
            val caps = initResp.getAsJsonObject("result").getAsJsonObject("capabilities")
            val execCmds = caps
                .getAsJsonObject("executeCommandProvider")
                .getAsJsonArray("commands")
                .map { it.asString }
            assertEquals(listOf("pb.test", "pb.test.rule", "pb.dep.tidy", "pb.dep.download"), execCmds)
            assertTrue(caps.get("documentHighlightProvider").asBoolean)
            assertTrue(caps.get("selectionRangeProvider").asBoolean)
            val triggers = caps.getAsJsonObject("completionProvider")
                .getAsJsonArray("triggerCharacters")
                .map { it.asString }
            assertTrue(triggers.contains("["))
            assertTrue(triggers.contains("{"))

            writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "method" to "initialized", "params" to emptyMap<String, Any>()))

            val pbYamlUri = toLspFileUri(pbYamlFile)
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didOpen",
                    "params" to mapOf(
                        "textDocument" to mapOf(
                            "uri" to pbYamlUri,
                            "languageId" to "yaml",
                            "version" to 1,
                            "text" to Files.readString(pbYamlFile),
                        ),
                    ),
                ),
            )

            // Wait for `unpinned` publishDiagnostics on pb.yaml confirming initial evaluation completed.
            while (true) {
                val msg = readRpcMessage(proc.inputStream)
                if (msg.has("id") && msg.has("method")) {
                    writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "id" to msg.get("id").asInt, "result" to null))
                    continue
                }
                if (msg.has("method") && msg.get("method").asString == "textDocument/publishDiagnostics") {
                    val p = msg.getAsJsonObject("params")
                    if (p.get("uri").asString == pbYamlUri && p.getAsJsonArray("diagnostics").size() > 0) {
                        break
                    }
                }
            }

            // Rewrite pb.yaml cleanly without unpinned dep so `order.proto` compiles cleanly.
            val cleanManifest = "module: github.com/acme/demo\n"
            Files.writeString(pbYamlFile, cleanManifest)
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didChange",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to pbYamlUri, "version" to 2),
                        "contentChanges" to listOf(mapOf("text" to cleanManifest)),
                    ),
                ),
            )

            val protoUri = toLspFileUri(protoFile)
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didOpen",
                    "params" to mapOf(
                        "textDocument" to mapOf(
                            "uri" to protoUri,
                            "languageId" to "proto",
                            "version" to 1,
                            "text" to protoText,
                        ),
                    ),
                ),
            )

            // Wait for pb.yaml diagnostics to clear (`size == 0`), proving clean world compilation finished!
            while (true) {
                val msg = readRpcMessage(proc.inputStream)
                if (msg.has("id") && msg.has("method")) {
                    writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "id" to msg.get("id").asInt, "result" to null))
                    continue
                }
                if (msg.has("method") && msg.get("method").asString == "textDocument/publishDiagnostics") {
                    val p = msg.getAsJsonObject("params")
                    if (p.get("uri").asString == pbYamlUri && p.getAsJsonArray("diagnostics").size() == 0) {
                        break
                    }
                }
            }

            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 2,
                    "method" to "textDocument/definition",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri),
                        "position" to mapOf("line" to 4, "character" to 18),
                    ),
                ),
            )
            val defResp = awaitResponse(proc.inputStream, proc.outputStream, 2)
            val resElem = defResp.get("result")
            val defUri = if (resElem.isJsonArray) {
                resElem.asJsonArray[0].asJsonObject.get("uri").asString
            } else {
                resElem.asJsonObject.get("uri").asString
            }
            val wktPath = Path.of(URI.create(defUri)).toString()
            assertTrue(PbCore.isCachedReadOnlyPath(wktPath))

            // Verify documentHighlight and selectionRange on Order.
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 3,
                    "method" to "textDocument/documentHighlight",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri),
                        "position" to mapOf("line" to 3, "character" to 10),
                    ),
                ),
            )
            val hlResp = awaitResponse(proc.inputStream, proc.outputStream, 3)
            assertTrue(hlResp.getAsJsonArray("result").size() >= 2)

            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 4,
                    "method" to "textDocument/selectionRange",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri),
                        "positions" to listOf(mapOf("line" to 4, "character" to 18)),
                    ),
                ),
            )
            val selResp = awaitResponse(proc.inputStream, proc.outputStream, 4)
            val selArr = selResp.getAsJsonArray("result")
            assertEquals(1, selArr.size())
            assertTrue(selArr[0].asJsonObject.has("parent"))

            // Verify unimported symbol completion auto-import additionalTextEdits and missing-import QuickFix.
            val autoImportDraft = """
                syntax = "proto3";
                package acme.v1;
                import "google/protobuf/timestamp.proto";
                message Order {
                  google.protobuf.Timestamp created_at = 1;
                  Mon
                }
            """.trimIndent() + "\n"
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didChange",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri, "version" to 2),
                        "contentChanges" to listOf(mapOf("text" to autoImportDraft)),
                    ),
                ),
            )
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 5,
                    "method" to "textDocument/completion",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri),
                        "position" to mapOf("line" to 5, "character" to 5),
                    ),
                ),
            )
            val compResp = awaitResponse(proc.inputStream, proc.outputStream, 5).get("result")
            val compItems = if (compResp.isJsonArray) {
                compResp.asJsonArray
            } else {
                compResp.asJsonObject.getAsJsonArray("items")
            }
            val moneyItem = compItems.map { it.asJsonObject }.firstOrNull { it.get("label").asString == "Money" }
            assertTrue("completion must offer unimported sibling message Money", moneyItem != null)
            val addEdits = moneyItem!!.getAsJsonArray("additionalTextEdits")
            assertTrue(
                "Money completion must carry auto-import additionalTextEdits",
                addEdits != null && addEdits.any { it.asJsonObject.get("newText").asString.contains("import \"acme/v1/money.proto\";") },
            )

            val missingImportProto = """
                syntax = "proto3";
                package acme.v1;
                import "google/protobuf/timestamp.proto";
                message Order {
                  google.protobuf.Timestamp created_at = 1;
                  Money total = 2;
                }
            """.trimIndent() + "\n"
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didChange",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri, "version" to 3),
                        "contentChanges" to listOf(mapOf("text" to missingImportProto)),
                    ),
                ),
            )
            var moneyDiag = JsonObject()
            while (true) {
                val msg = readRpcMessage(proc.inputStream)
                if (msg.has("id") && msg.has("method")) {
                    writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "id" to msg.get("id").asInt, "result" to null))
                    continue
                }
                if (msg.has("method") && msg.get("method").asString == "textDocument/publishDiagnostics") {
                    val p = msg.getAsJsonObject("params")
                    if (p.get("uri").asString == protoUri && p.get("version")?.asInt == 3) {
                        val found = p.getAsJsonArray("diagnostics")
                            .map { it.asJsonObject }
                            .firstOrNull { it.get("message").asString.contains("Money") }
                        if (found != null) {
                            moneyDiag = found
                            break
                        }
                    }
                }
            }
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 6,
                    "method" to "textDocument/codeAction",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri),
                        "range" to moneyDiag.getAsJsonObject("range"),
                        "context" to mapOf("diagnostics" to listOf(moneyDiag)),
                    ),
                ),
            )
            val actionResp = awaitResponse(proc.inputStream, proc.outputStream, 6).getAsJsonArray("result")
            assertTrue(
                "missing-import diagnostic must offer Import QuickFix",
                actionResp.any { it.asJsonObject.get("title").asString == "Import \"acme/v1/money.proto\"" },
            )

            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didChange",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to protoUri, "version" to 4),
                        "contentChanges" to listOf(mapOf("text" to protoText)),
                    ),
                ),
            )
            while (true) {
                val msg = readRpcMessage(proc.inputStream)
                if (msg.has("id") && msg.has("method")) {
                    writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "id" to msg.get("id").asInt, "result" to null))
                    continue
                }
                if (msg.has("method") && msg.get("method").asString == "textDocument/publishDiagnostics") {
                    val p = msg.getAsJsonObject("params")
                    if (
                        p.get("uri").asString == protoUri &&
                        p.get("version")?.asInt == 4 &&
                        p.getAsJsonArray("diagnostics").size() == 0
                    ) {
                        break
                    }
                }
            }

            // Verify canonical *.test.yaml formatting over pb lsp.
            val testYamlFile = wsDir.resolve("rules/style.test.yaml")
            val testYamlUri = toLspFileUri(testYamlFile)
            val unformattedTestYaml = "cases:    \n\n" + Files.readString(testYamlFile).substringAfter("cases:\n")
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didOpen",
                    "params" to mapOf(
                        "textDocument" to mapOf(
                            "uri" to testYamlUri,
                            "languageId" to "yaml",
                            "version" to 1,
                            "text" to unformattedTestYaml,
                        ),
                    ),
                ),
            )
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 7,
                    "method" to "textDocument/formatting",
                    "params" to mapOf(
                        "textDocument" to mapOf("uri" to testYamlUri),
                        "options" to mapOf("tabSize" to 2, "insertSpaces" to true),
                    ),
                ),
            )
            val fmtResp = awaitResponse(proc.inputStream, proc.outputStream, 7).getAsJsonArray("result")
            assertTrue("pb lsp must format *.test.yaml", fmtResp.size() > 0)

            val rulesUri = toLspFileUri(rulesFile)
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "method" to "textDocument/didOpen",
                    "params" to mapOf(
                        "textDocument" to mapOf(
                            "uri" to rulesUri,
                            "languageId" to "yaml",
                            "version" to 1,
                            "text" to rulesText,
                        ),
                    ),
                ),
            )
            writeRpcMessage(
                proc.outputStream,
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 8,
                    "method" to "workspace/executeCommand",
                    "params" to mapOf(
                        "command" to "pb.test",
                        "arguments" to listOf(rulesUri),
                    ),
                ),
            )
            val execResp = awaitResponse(proc.inputStream, proc.outputStream, 8)
            val norm = PbCore.normalizeTestCommandResult(execResp.get("result"))
            assertEquals(1, norm.passed)
            assertEquals(0, norm.failed)

            writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "id" to 9, "method" to "shutdown", "params" to null))
            awaitResponse(proc.inputStream, proc.outputStream, 9)
            writeRpcMessage(proc.outputStream, mapOf("jsonrpc" to "2.0", "method" to "exit", "params" to null))
            assertEquals(0, proc.waitFor())
        } finally {
            proc.destroyForcibly()
            tmp.toFile().deleteRecursively()
        }
    }
}
