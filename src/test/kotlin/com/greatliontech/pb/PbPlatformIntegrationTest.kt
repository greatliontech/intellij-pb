package com.greatliontech.pb

import com.greatliontech.pb.actions.PbRunner
import com.greatliontech.pb.lsp.PbLspClientDescriptor
import com.greatliontech.pb.settings.PbConfigurable
import com.greatliontech.pb.settings.PbSettings
import com.greatliontech.pb.vfs.PbReadOnlyWritingAccessProvider
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

class PbPlatformIntegrationTest : BasePlatformTestCase() {
    private lateinit var tempDir: Path

    override fun setUp() {
        super.setUp()
        tempDir = Files.createTempDirectory("intellij-pb-platform-")
    }

    override fun tearDown() {
        try {
            if (::tempDir.isInitialized) {
                tempDir.toFile().deleteRecursively()
            }
        } finally {
            super.tearDown()
        }
    }

    fun testReadOnlyWritingAccessProviderBlocksCachedModuleAndWktPaths() {
        val provider = PbReadOnlyWritingAccessProvider()
        val wktFile = tempDir.resolve("wkt/0123456789abcdef01234567/google/protobuf/timestamp.proto")
        val modFile = tempDir.resolve("github.com/acme/mod/@v/v1.0.0.h1_abc.dir/acme/v1/a.proto")
        val userFile = tempDir.resolve("workspace/acme/v1/order.proto")
        Files.createDirectories(wktFile.parent)
        Files.createDirectories(modFile.parent)
        Files.createDirectories(userFile.parent)
        Files.writeString(wktFile, "syntax = \"proto3\";\n")
        Files.writeString(modFile, "syntax = \"proto3\";\n")
        Files.writeString(userFile, "syntax = \"proto3\";\n")

        val lfs = LocalFileSystem.getInstance()
        val wktVf = lfs.refreshAndFindFileByNioFile(wktFile)!!
        val modVf = lfs.refreshAndFindFileByNioFile(modFile)!!
        val userVf = lfs.refreshAndFindFileByNioFile(userFile)!!

        assertFalse(provider.isPotentiallyWritable(wktVf))
        assertFalse(provider.isPotentiallyWritable(modVf))
        assertTrue(provider.isPotentiallyWritable(userVf))
        assertEquals(listOf(wktVf, modVf), provider.requestWriting(listOf(wktVf, modVf, userVf)).toList())

        val rulesMatcher = FileTypeManager.parseFromString("?*.rules.yaml")
        assertTrue(rulesMatcher.acceptsCharSequence("naming.rules.yaml"))
        assertFalse(rulesMatcher.acceptsCharSequence(".rules.yaml"))
    }

    fun testSettingsConfigurableNormalizesBlankPbPathAndDescriptorFormatting() {
        val settings = PbSettings.getInstance(project)
        settings.loadState(PbSettings.State())

        val configurable = PbConfigurable(project)
        val component = configurable.createComponent()
        assertNotNull(component)
        assertFalse(configurable.isModified)

        settings.state.pbPath = "/custom/pb"
        settings.state.includePaths = mutableListOf("proto")
        settings.state.configPath = "etc/pb.yaml"
        configurable.reset()
        assertFalse(configurable.isModified)

        // Clearing pbPath via state reset + blank UI normalization test:
        val textFields = UIUtilHelper.collectTextFields(component)
        textFields[0].text = "   "
        assertTrue(configurable.isModified)
        configurable.apply()
        assertEquals("pb", settings.state.pbPath)
        assertFalse("Apply must leave configurable unmodified when pbPath was cleared", configurable.isModified)
        configurable.disposeUIResources()

        val descriptor = PbLspClientDescriptor(project)
        val nonLocalProto = LightVirtualFile("order.proto", "syntax = \"proto3\";\n")
        assertFalse("Non-local (e.g. JAR/in-memory) files must not trigger pb lsp", descriptor.isSupportedFile(nonLocalProto))

        val localDir = tempDir.resolve("dir_named.proto")
        Files.createDirectories(localDir)
        val dirVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(localDir)!!
        assertFalse("Directories named *.proto must not trigger pb lsp", descriptor.isSupportedFile(dirVf))

        val protoPath = tempDir.resolve("order.proto")
        val testYamlPath = tempDir.resolve("naming.test.yaml")
        val lockPath = tempDir.resolve("pb.lock")
        val cachedProto = tempDir.resolve("wkt/0123456789abcdef01234567/google/protobuf/empty.proto")
        Files.createDirectories(cachedProto.parent)
        Files.writeString(protoPath, "syntax = \"proto3\";\n")
        Files.writeString(testYamlPath, "cases: []\n")
        Files.writeString(lockPath, "version: 1\n")
        Files.writeString(cachedProto, "syntax = \"proto3\";\n")

        val protoVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(protoPath)!!
        val testYamlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(testYamlPath)!!
        val lockVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(lockPath)!!
        val cachedVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(cachedProto)!!
        assertTrue(descriptor.isSupportedFile(protoVf))
        assertTrue(descriptor.isSupportedFile(testYamlVf))
        assertTrue(descriptor.isSupportedFile(lockVf))

        val fmt = descriptor.lspCustomization.formattingCustomizer as LspFormattingSupport
        assertTrue(fmt.shouldFormatThisFileExclusivelyByServer(protoVf, true, true))
        assertTrue("*.test.yaml must be formatted via pb lsp", fmt.shouldFormatThisFileExclusivelyByServer(testYamlVf, true, true))
        assertFalse("pb.lock must not be formatted", fmt.shouldFormatThisFileExclusivelyByServer(lockVf, true, true))
        assertFalse("Cached read-only files must not be formatted", fmt.shouldFormatThisFileExclusivelyByServer(cachedVf, true, true))
    }

    fun testCachedTargetRootSafetyDirtyLockGuardAndRuleSuiteTestPlan() {
        val wsDir = tempDir.resolve("ws")
        val svcA = wsDir.resolve("svc_a")
        val svcB = wsDir.resolve("svc_b")
        val sharedRules = wsDir.resolve("shared_rules")
        val cachedModDir = tempDir.resolve("pbcache/github.com/acme/dep/@v/v1.0.0.h1_xyz.dir")
        Files.createDirectories(svcA)
        Files.createDirectories(svcB)
        Files.createDirectories(sharedRules)
        Files.createDirectories(cachedModDir)

        Files.writeString(wsDir.resolve("pb.work"), "use:\n  - svc_a\n")
        Files.writeString(wsDir.resolve("pb.lock"), "version: 1\n")
        Files.writeString(svcA.resolve("pb.yaml"), "module: github.com/acme/a\n")
        Files.writeString(svcA.resolve("a.proto"), "syntax = \"proto3\";\n")
        Files.writeString(svcB.resolve("pb.yaml"), "module: github.com/acme/b\n")
        Files.writeString(sharedRules.resolve("style.test.yaml"), "cases: []\n")
        Files.writeString(sharedRules.resolve("style.rules.yaml"), "celEnv: 1\n")
        Files.writeString(cachedModDir.resolve("pb.yaml"), "module: github.com/acme/dep\n")
        Files.writeString(cachedModDir.resolve("dep.proto"), "syntax = \"proto3\";\n")

        val lfs = LocalFileSystem.getInstance()
        val cachedProtoVf = lfs.refreshAndFindFileByNioFile(cachedModDir.resolve("dep.proto"))!!
        val resolvedFromCache = PbRunner.resolveTargetRoot(project, null, cachedProtoVf)
        assertFalse(
            "Viewing a cached @v/*.dir file must never resolve targetRoot inside PBCACHE",
            resolvedFromCache.toString().contains(".dir"),
        )

        val standaloneSuiteVf = lfs.refreshAndFindFileByNioFile(sharedRules.resolve("style.test.yaml"))!!
        val suitePlan = PbRunner.resolveTestExecutionPlan(project, standaloneSuiteVf)!!
        assertEquals(wsDir.toRealPath(), suitePlan.first)
        assertEquals(listOf(sharedRules.resolve("style.test.yaml").toRealPath().toString()), suitePlan.second)

        val rulesVf = lfs.refreshAndFindFileByNioFile(sharedRules.resolve("style.rules.yaml"))!!
        val rulesPlan = PbRunner.resolveTestExecutionPlan(project, rulesVf)!!
        assertEquals(wsDir.toRealPath(), rulesPlan.first)
        assertEquals(listOf(sharedRules.toRealPath().toString()), rulesPlan.second)

        // Verify unsaved `pb.lock` Document blocks mutating commands, and unsaved `.proto` flushes cleanly when manifests/lock are clean!
        val fdm = FileDocumentManager.getInstance()
        val lockVf = lfs.refreshAndFindFileByNioFile(wsDir.resolve("pb.lock"))!!
        val protoVf = lfs.refreshAndFindFileByNioFile(svcA.resolve("a.proto"))!!
        val workVf = lfs.refreshAndFindFileByNioFile(wsDir.resolve("pb.work"))!!
        val svcBYamlVf = lfs.refreshAndFindFileByNioFile(svcB.resolve("pb.yaml"))!!

        val lockDoc = fdm.getDocument(lockVf)!!
        WriteCommandAction.runWriteCommandAction(project) {
            lockDoc.setText("version: 1\n# dirty\n")
        }
        assertTrue(fdm.isDocumentUnsaved(lockDoc))
        assertFalse(PbRunner.ensureCleanManifestAndLockState(project, wsDir, "pb dep tidy", null))

        // Revert pb.lock; edit BOTH workDoc (adding svc_b) and svcBDoc in memory without saving either,
        // and directly assert `collectDirtyGovernedManifests` discovers `svc_b/pb.yaml` via `openWorkTexts`!
        WriteCommandAction.runWriteCommandAction(project) {
            lockDoc.setText("version: 1\n")
        }
        fdm.saveDocument(lockDoc)

        val workDoc = fdm.getDocument(workVf)!!
        val svcBDoc = fdm.getDocument(svcBYamlVf)!!
        val unlistedYamlPath = wsDir.resolve("unlisted_mod/pb.yaml")
        val sharedCfgDir = tempDir.resolve("shared_configs")
        val customCfgPath = sharedCfgDir.resolve("custom-lint.yaml")
        val unrelatedProtoPath = sharedCfgDir.resolve("sibling_other.proto")
        val nonPbKtPath = svcA.resolve("Main.kt")
        Files.createDirectories(unlistedYamlPath.parent)
        Files.createDirectories(sharedCfgDir)
        Files.writeString(unlistedYamlPath, "module: github.com/acme/unlisted\n")
        Files.writeString(customCfgPath, "module: github.com/acme/custom\n")
        Files.writeString(unrelatedProtoPath, "syntax = \"proto3\";\n")
        Files.writeString(nonPbKtPath, "fun main() {}\n")

        val unlistedVf = lfs.refreshAndFindFileByNioFile(unlistedYamlPath)!!
        val customCfgVf = lfs.refreshAndFindFileByNioFile(customCfgPath)!!
        val unrelatedProtoVf = lfs.refreshAndFindFileByNioFile(unrelatedProtoPath)!!
        val nonPbKtVf = lfs.refreshAndFindFileByNioFile(nonPbKtPath)!!
        val unlistedDoc = fdm.getDocument(unlistedVf)!!
        val customCfgDoc = fdm.getDocument(customCfgVf)!!
        val unrelatedProtoDoc = fdm.getDocument(unrelatedProtoVf)!!
        val nonPbKtDoc = fdm.getDocument(nonPbKtVf)!!

        WriteCommandAction.runWriteCommandAction(project) {
            workDoc.setText("use:\n  - svc_a\n  - svc_b\n")
            svcBDoc.setText("module: github.com/acme/b_dirty\n")
            unlistedDoc.setText("module: github.com/acme/unlisted_dirty\n")
            customCfgDoc.setText("module: github.com/acme/custom_edited\n")
            unrelatedProtoDoc.setText("syntax = \"proto3\";\nmessage OtherProject {}\n")
            nonPbKtDoc.setText("fun main() { println(1) }\n")
        }
        val dirtyPairs = fdm.unsavedDocuments.mapNotNull { d -> fdm.getFile(d)?.let { d to it } }
        val governedDirtyVfs = PbRunner.collectDirtyGovernedManifests(wsDir, dirtyPairs, null).map { it.second }.toSet()
        assertEquals(setOf(workVf, svcBYamlVf), governedDirtyVfs)
        assertFalse(PbRunner.ensureCleanManifestAndLockState(project, wsDir, "pb dep tidy", null))

        // Save governed manifests, modify `svc_a/a.proto` in memory, and verify scoped flushing saves ONLY `a.proto`
        // while leaving un-governed `unlisted_mod/pb.yaml`, `Main.kt`, and `shared_configs/sibling_other.proto` unsaved!
        fdm.saveDocument(workDoc)
        fdm.saveDocument(svcBDoc)
        val protoDoc = fdm.getDocument(protoVf)!!
        WriteCommandAction.runWriteCommandAction(project) {
            protoDoc.setText("syntax = \"proto3\";\nmessage Added {}\n")
        }
        assertTrue(fdm.isDocumentUnsaved(protoDoc))
        assertTrue(PbRunner.ensureCleanManifestAndLockState(project, wsDir, "pb dep tidy", null))
        assertFalse("Editable .proto buffers in targetRoot must flush to disk", fdm.isDocumentUnsaved(protoDoc))
        assertTrue(Files.readString(svcA.resolve("a.proto")).contains("message Added"))
        assertTrue("Un-governed pb.yaml must remain unsaved", fdm.isDocumentUnsaved(unlistedDoc))
        assertTrue("Non-pb .kt buffer must remain unsaved", fdm.isDocumentUnsaved(nonPbKtDoc))
        assertTrue("Sibling .proto in shared_configs must remain unsaved", fdm.isDocumentUnsaved(unrelatedProtoDoc))

        // Verify `flushScopedPbDocuments(..., includeManifests = true)` flushes an explicit `--config custom-lint.yaml`
        // file without widening scope to sibling `.proto` files in `shared_configs`!
        PbRunner.flushScopedPbDocuments(
            project = project,
            targetRoot = wsDir,
            explicitConfigPath = customCfgPath.toString(),
            includeManifests = true,
        )
        assertFalse("Explicit --config custom-lint.yaml must flush on read-only CLI runs", fdm.isDocumentUnsaved(customCfgDoc))
        assertTrue("Sibling .proto next to --config must NOT flush", fdm.isDocumentUnsaved(unrelatedProtoDoc))

        fdm.saveDocument(unlistedDoc)
        fdm.saveDocument(unrelatedProtoDoc)
        fdm.saveDocument(nonPbKtDoc)
    }
}

private object UIUtilHelper {
    fun collectTextFields(root: java.awt.Component): List<javax.swing.JTextField> {
        val out = mutableListOf<javax.swing.JTextField>()
        fun walk(c: java.awt.Component) {
            if (c is javax.swing.JTextField) {
                out.add(c)
            }
            if (c is java.awt.Container) {
                for (child in c.components) {
                    walk(child)
                }
            }
        }
        walk(root)
        return out
    }
}
