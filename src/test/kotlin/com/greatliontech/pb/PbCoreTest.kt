package com.greatliontech.pb

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.greatliontech.pb.actions.PbRunner
import com.greatliontech.pb.core.PbCore
import com.greatliontech.pb.textmate.PbTextMateBundleProvider
import com.intellij.textmate.joni.JoniRegexFactory
import org.jetbrains.plugins.textmate.bundles.BundleType
import org.jetbrains.plugins.textmate.bundles.TextMateFileNameMatcher
import org.jetbrains.plugins.textmate.bundles.TextMateNioResourceReader
import org.jetbrains.plugins.textmate.bundles.readVSCBundle
import org.jetbrains.plugins.textmate.language.TextMateConcurrentMapInterner
import org.jetbrains.plugins.textmate.language.syntax.TextMateSyntaxTableBuilder
import org.jetbrains.plugins.textmate.language.syntax.lexer.TextMateElementType
import org.jetbrains.plugins.textmate.language.syntax.lexer.TextMateHighlightingLexer
import org.jetbrains.plugins.textmate.language.syntax.lexer.TextMateSyntaxMatcherImpl
import org.jetbrains.plugins.textmate.language.syntax.selector.TextMateSelectorWeigherImpl
import org.jetbrains.plugins.textmate.plist.JsonPlistReader
import org.jetbrains.plugins.textmate.regex.DefaultRegexProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PbCoreTest {
    @Test
    fun supportedFormattableAndRuleSuiteFileClassification() {
        assertTrue(PbCore.isSupportedFileName("order.proto"))
        assertTrue(PbCore.isSupportedFileName("pb.yaml"))
        assertTrue(PbCore.isSupportedFileName("pb.work"))
        assertTrue(PbCore.isSupportedFileName("pb.lock"))
        assertTrue(PbCore.isSupportedFileName("naming.rules.yaml"))
        assertTrue(PbCore.isSupportedFileName("naming.test.yaml"))
        assertFalse(PbCore.isSupportedFileName(".proto"))
        assertFalse(PbCore.isSupportedFileName(".rules.yaml"))
        assertFalse(PbCore.isSupportedFileName(".test.yaml"))
        assertFalse(PbCore.isSupportedFileName("docker-compose.yaml"))

        assertTrue(PbCore.isFormattableFileName("order.proto"))
        assertTrue(PbCore.isFormattableFileName("pb.yaml"))
        assertTrue(PbCore.isFormattableFileName("pb.work"))
        assertTrue(PbCore.isFormattableFileName("naming.rules.yaml"))
        assertTrue(PbCore.isFormattableFileName("naming.test.yaml"))
        assertFalse(PbCore.isFormattableFileName("pb.lock"))
        assertFalse(PbCore.isFormattableFileName(".test.yaml"))
        assertFalse(PbCore.isFormattableFileName(".proto"))

        assertTrue(PbCore.isRuleSuiteFileName("naming.rules.yaml"))
        assertTrue(PbCore.isRuleSuiteFileName("naming_test.proto"))
        assertTrue(PbCore.isRuleSuiteFileName("naming.test.yaml"))
        assertFalse(PbCore.isRuleSuiteFileName("_test.proto"))
        assertFalse(PbCore.isRuleSuiteFileName(".rules.yaml"))
        assertFalse(PbCore.isRuleSuiteFileName("pb.yaml"))
    }

    @Test
    fun buildLspArgsRelativeSettingResolutionAndWorkUseParsing() {
        assertEquals(listOf("lsp"), PbCore.buildLspArgs(emptyList(), "", "/repo"))
        assertEquals(
            listOf("lsp", "-I", "/repo/api", "-I", "/repo/proto", "-I", "/shared", "--config", "/repo/etc/pb.yaml"),
            PbCore.buildLspArgs(
                listOf("\${workspaceFolder}/api", "proto", "  ", "/shared"),
                "etc/pb.yaml",
                "/repo",
            ),
        )
        // Breaking `--against` expansion must preserve Git refs, `pinned`, module coordinates, and `.git#` URLs!
        assertEquals("main", PbCore.expandWorkspaceVar("main", "/repo"))
        assertEquals("pinned", PbCore.expandWorkspaceVar("pinned", "/repo"))
        assertEquals("github.com/acme/orders@v1.0.0", PbCore.expandWorkspaceVar("github.com/acme/orders@v1.0.0", "/repo"))
        assertEquals("https://github.com/acme/orders.git#main", PbCore.expandWorkspaceVar("https://github.com/acme/orders.git#main", "/repo"))
        assertEquals("./baseline", PbCore.expandWorkspaceVar("./baseline", "/repo"))
        assertEquals("/repo/baseline.binpb", PbCore.expandWorkspaceVar("\${workspaceFolder}/baseline.binpb", "/repo"))
        assertEquals(
            listOf(".", "payments/v1", "orders/v1", "dir[1]", "it's/v2"),
            PbCore.parseWorkUseDirs(
                "\"use\": [\n  \".\", # root\n  'payments/v1',\n  orders/v1,\n  \"dir[1]\",\n  'it''s/v2',\n] # trailing\n",
            ),
        )
        assertEquals(
            listOf("svc/a", "svc/b"),
            PbCore.parseWorkUseDirs("{ use: [\"svc/a\", 'svc/b'] }\n"),
        )
        assertEquals(
            listOf("svc/a", "svc/b"),
            PbCore.parseWorkUseDirs("use:\n  [svc/a, svc/b]\n"),
        )
    }

    @Test
    fun discoverProjectRootEnforcesWorkspaceMembershipSymlinksAndCoexistence() {
        val tmp = PbCore.evalExistingPath(Files.createTempDirectory("intellij-pb-discover-"))
        try {
            val wsDir = tmp.resolve("ws")
            val modDir = wsDir.resolve("payments/v1")
            val unlistedDir = wsDir.resolve("unlisted")
            val nestedUnlisted = modDir.resolve("submod")
            val sharedRules = wsDir.resolve("shared_rules")
            Files.createDirectories(nestedUnlisted)
            Files.createDirectories(unlistedDir)
            Files.createDirectories(sharedRules)

            Files.writeString(wsDir.resolve("pb.work"), "use:\n  - payments/v1\n")
            Files.writeString(modDir.resolve("pb.yaml"), "module: github.com/acme/payments\nroot: proto\n")
            Files.writeString(unlistedDir.resolve("pb.yaml"), "module: github.com/acme/unlisted\n")
            Files.writeString(nestedUnlisted.resolve("pb.yaml"), "module: github.com/acme/submod\n")

            assertEquals(wsDir, PbCore.discoverProjectRoot(modDir.resolve("order.proto")))
            assertEquals(wsDir, PbCore.discoverProjectRoot(wsDir))
            assertNull(PbCore.discoverProjectRoot(unlistedDir.resolve("a.proto")))
            assertNull(PbCore.discoverProjectRoot(nestedUnlisted.resolve("b.proto")))
            assertNull(PbCore.discoverProjectRoot(sharedRules.resolve("style.test.yaml")))
            assertEquals(wsDir, PbCore.discoverEnclosingWorkRoot(sharedRules.resolve("style.test.yaml")))

            val dirNamedYaml = tmp.resolve("dir_yaml")
            Files.createDirectories(dirNamedYaml.resolve("pb.yaml"))
            assertNull(PbCore.discoverProjectRoot(dirNamedYaml.resolve("a.proto")))

            val symManifestDir = tmp.resolve("sym_manifest")
            Files.createDirectories(symManifestDir)
            Files.writeString(tmp.resolve("real_pb.yaml"), "module: github.com/acme/real\n")
            Files.createSymbolicLink(symManifestDir.resolve("pb.yaml"), tmp.resolve("real_pb.yaml"))
            assertNull(PbCore.discoverProjectRoot(symManifestDir.resolve("a.proto")))

            val symWs = tmp.resolve("sym_ws")
            Files.createSymbolicLink(symWs, wsDir)
            assertEquals(wsDir, PbCore.discoverProjectRoot(symWs.resolve("payments/v1/order.proto")))
            assertEquals(
                "$symWs/pb.lock",
                PbCore.findDirtyLockConflict(wsDir.toString(), listOf("$symWs/pb.lock")),
            )

            val invalidCoexist = tmp.resolve("bad_coexist")
            Files.createDirectories(invalidCoexist.resolve("sub"))
            Files.writeString(invalidCoexist.resolve("pb.work"), "use:\n  - sub\n")
            Files.writeString(invalidCoexist.resolve("pb.yaml"), "module: github.com/acme/root\n")
            assertNull(PbCore.discoverProjectRoot(invalidCoexist))

            val governed = PbCore.collectGovernedManifestPaths(
                wsDir,
                "/custom/pb.yaml",
                listOf("use:\n  - payments/v1\n  - orders/v2\n"),
            )
            assertTrue(governed.contains(wsDir.resolve("pb.work")))
            assertTrue(governed.contains(modDir.resolve("pb.yaml")))
            assertTrue(governed.contains(wsDir.resolve("orders/v2/pb.yaml")))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun dirtyLockConflictReadOnlyCachePathsAndHtmlNotificationEscaping() {
        assertEquals(
            "c:\\users\\dev\\proj\\pb.lock",
            PbCore.findDirtyLockConflict("C:\\Users\\dev\\proj", listOf("c:\\users\\dev\\proj\\pb.lock")),
        )
        assertEquals(
            "c:/users/dev/proj/pb.lock",
            PbCore.findDirtyLockConflict("C:\\Users\\dev\\sub\\..\\proj", listOf("c:/users/dev/proj/pb.lock")),
        )
        assertNull(PbCore.findDirtyLockConflict("/repo/a", listOf("/repo/b/pb.lock")))

        assertTrue(
            PbCore.isCachedReadOnlyPath("/tmp/custom_pbcache/wkt/0123456789abcdef01234567/google/protobuf/timestamp.proto"),
        )
        assertTrue(
            PbCore.isCachedReadOnlyPath("C:\\Cache\\github.com\\acme\\mod\\@v\\v1.0.0.h1_abc.dir\\a.proto"),
        )
        assertTrue(
            PbCore.isCachedReadOnlyPath("/tmp/cache/github.com/acme/mod/@v/v1.0.0.h1_abc.dir"),
        )
        assertFalse(PbCore.isCachedReadOnlyPath("/repo/proto/wkt/wrapper.proto"))

        assertEquals(
            "invalid map&lt;string, int32&gt;<br/>line 2",
            PbRunner.formatNotificationHtml("invalid map<string, int32>\nline 2"),
        )
    }

    @Test
    fun commandArgExtractionAndTestResultNormalization() {
        assertEquals(
            "C:\\Users\\dev\\workspace",
            PbCore.extractCommandStringArg(JsonPrimitive("C:\\Users\\dev\\workspace")),
        )
        assertEquals("/repo/root", PbCore.extractCommandStringArg("/repo/root"))
        assertNull(PbCore.extractCommandStringArg("   "))
        assertNull(PbCore.extractCommandStringArg(null))

        val jsonPayload = JsonParser.parseString(
            """
            {
              "passed": 2,
              "failed": 1,
              "cases": [
                {"SuiteFile": "a.test.yaml", "CaseName": "ok_case", "Passed": true, "Failures": []},
                {"SuiteFile": "a.test.yaml", "CaseName": "bad_case", "Passed": false, "Failures": ["line 3 mismatch"]}
              ]
            }
            """.trimIndent(),
        )
        val norm = PbCore.normalizeTestCommandResult(jsonPayload)
        assertEquals(2, norm.passed)
        assertEquals(1, norm.failed)
        assertEquals(2, norm.cases.size)
        val (ok, summary) = PbCore.formatTestResultNotification("Run test: MSG_PASCAL", norm)
        assertFalse(ok)
        assertTrue(summary.contains("bad_case: line 3 mismatch"))
    }

    @Test
    fun textMateBundleExtractsIdempotentlyAndLexesWithPlatformJoniEngine() {
        val tmp = Files.createTempDirectory("intellij-pb-tm-")
        try {
            val extracted1 = PbTextMateBundleProvider.ensureExtractedBundle(tmp)
            val extracted2 = PbTextMateBundleProvider.ensureExtractedBundle(tmp)
            assertNotNull(extracted1)
            assertEquals(extracted1, extracted2)

            val resourceReader = TextMateNioResourceReader(extracted1!!)
            assertEquals(BundleType.VSCODE, BundleType.detectBundleType(resourceReader, "pb"))
            val reader = readVSCBundle(JsonPlistReader(), resourceReader)
            assertNotNull(reader)
            val grammars = reader!!.readGrammars().toList()
            assertEquals(3, grammars.size)
            val scopes = grammars.mapNotNull { it.overrideScopeName }.toSet()
            assertEquals(setOf("source.proto", "source.pb.yaml", "source.pb.rules.yaml"), scopes)

            val rulesGrammar = grammars.first { it.overrideScopeName == "source.pb.rules.yaml" }
            val patterns = rulesGrammar.fileNameMatchers.filterIsInstance<TextMateFileNameMatcher.Pattern>().map { it.pattern }.toSet()
            assertEquals(setOf("?*.rules.yaml", "?*.test.yaml"), patterns)

            val builder = TextMateSyntaxTableBuilder(TextMateConcurrentMapInterner())
            for (g in grammars) {
                builder.addSyntax(g.plist.value)
            }
            val table = builder.build()
            val matcher = TextMateSyntaxMatcherImpl(DefaultRegexProvider(JoniRegexFactory()), TextMateSelectorWeigherImpl())

            fun lexSample(scopeName: String, text: String): List<Pair<String, String>> {
                val desc = table.getLanguageDescriptor(scopeName)
                assertNotNull("Missing descriptor for $scopeName", desc)
                val lexer = TextMateHighlightingLexer(desc, matcher, 10_000)
                lexer.start(text)
                val out = mutableListOf<Pair<String, String>>()
                while (lexer.tokenType != null) {
                    val el = lexer.tokenType as? TextMateElementType
                    val slice = text.substring(lexer.tokenStart, lexer.tokenEnd.coerceAtMost(text.length))
                    out.add(slice to (el?.scope?.toString().orEmpty()))
                    lexer.advance()
                }
                return out
            }

            val protoTokens = lexSample(
                "source.proto",
                "edition = \"2024\";\n// pb:ignore FIELD_LOWER_SNAKE_CASE\nimport option \"acme/opt.proto\";\n",
            )
            assertTrue(protoTokens.any { (txt, sc) -> txt == "pb:ignore" && sc.contains("keyword.control.directive.pb-ignore.proto") })
            assertTrue(protoTokens.any { (txt, sc) -> txt == "option" && sc.contains("storage.modifier.proto") })

            val pbYamlTokens = lexSample(
                "source.pb.yaml",
                "module: github.com/acme/orders\ndeps:\n  github.com/acme/common: v1.2.0\n",
            )
            assertTrue(pbYamlTokens.isNotEmpty())

            val rulesSample = """
                celEnv: 1
                rules:
                  - id: R1
                    cel: message.name != "foo # bar" # trailing comment
                    message: { cel: "field.number > 0" }
                    fix:
                      replacement_cel: |-
                        case(message.name, 'pascal')
                  - cel: |
                      enum.name != ""
                    message: enum name must not be empty
                  - id: R3
                    cel: 'case(message.name, ''pascal'') == message.name'
            """.trimIndent() + "\n"
            val rulesTokens = lexSample("source.pb.rules.yaml", rulesSample)

            // Verify `"foo # bar"` is lexed as a CEL string rather than a YAML `#` comment!
            assertTrue(
                rulesTokens.any { (txt, sc) -> txt.contains("foo # bar") && sc.contains("string.quoted.double.cel") },
            )
            assertTrue(
                rulesTokens.any { (txt, sc) -> txt.contains("# trailing comment") && sc.contains("comment.line.number-sign.yaml") },
            )
            // Verify flow `{ cel: "field.number > 0" }` embeds CEL tokens!
            assertTrue(
                rulesTokens.any { (txt, sc) -> txt == "field" && sc.contains("variable.language.pb.cel") },
            )
            // Verify `replacement_cel: |-` block scalar embeds CEL tokens!
            assertTrue(
                rulesTokens.any { (txt, sc) -> txt == "case" && sc.contains("support.function.cel") },
            )
            // Verify `- cel: |` does NOT swallow sibling `message:` key on the next item line!
            assertTrue(
                rulesTokens.any { (txt, sc) ->
                    txt == "message" && sc.contains("entity.name.tag.yaml") && !sc.contains("meta.embedded.block.cel")
                },
            )
            // Verify single-quoted `''pascal''` stays inside `meta.embedded.inline.cel` past `''` escapes!
            assertTrue(
                rulesTokens.any { (txt, sc) -> txt == "==" && sc.contains("meta.embedded.inline.cel") },
            )
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
