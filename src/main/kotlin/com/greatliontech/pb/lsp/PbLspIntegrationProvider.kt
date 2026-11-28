package com.greatliontech.pb.lsp

import com.greatliontech.pb.actions.PbRunner
import com.greatliontech.pb.core.PbCore
import com.greatliontech.pb.settings.PbSettings
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCommandsCustomizer
import com.intellij.platform.lsp.api.customization.LspCommandsSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ExecuteCommandParams
import java.io.File
import java.nio.charset.StandardCharsets

object PbLspLifecycle {
    fun restart(project: Project) {
        if (!project.isDisposed) {
            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(PbLspIntegrationProvider::class.java)
        }
    }
}

class PbLspIntegrationProvider : LspIntegrationProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        if (PbLspClientDescriptor.isSupportedLocalFile(file)) {
            clientStarter.ensureClientStarted(PbLspClientDescriptor(project))
        }
    }
}

class PbLspClientDescriptor(project: Project) : ProjectWideLspClientDescriptor(project, "pb") {
    override fun isSupportedFile(file: VirtualFile): Boolean {
        return isSupportedLocalFile(file)
    }

    override fun createCommandLine(): GeneralCommandLine {
        val settings = PbSettings.getInstance(project)
        val st = settings.state
        val wsRoot = project.basePath
        val args = PbCore.buildLspArgs(st.includePaths, st.configPath, wsRoot)

        val cmd = GeneralCommandLine()
            .withExePath(settings.effectivePbPath)
            .withParameters(args)
            .withCharset(StandardCharsets.UTF_8)
        if (!wsRoot.isNullOrBlank()) {
            val dir = File(wsRoot)
            if (dir.isDirectory) {
                cmd.withWorkDirectory(dir)
            }
        }
        return cmd
    }

    override val lspCustomization: LspCustomization = object : LspCustomization() {
        override val formattingCustomizer: LspFormattingCustomizer = object : LspFormattingSupport() {
            override fun shouldFormatThisFileExclusivelyByServer(
                file: VirtualFile,
                ideCanFormatThisFileItself: Boolean,
                serverExplicitlyWantsToFormatThisFile: Boolean,
            ): Boolean {
                return !file.isDirectory &&
                    file.isInLocalFileSystem &&
                    !PbCore.isCachedReadOnlyPath(file.path) &&
                    PbCore.isFormattableFileName(file.name)
            }
        }

        override val commandsCustomizer: LspCommandsCustomizer = object : LspCommandsSupport() {
            override fun executeCommand(lspClient: LspClient, contextFile: VirtualFile, command: Command) {
                when (command.command) {
                    "pb.dep.tidy" -> {
                        val explicitRoot = PbCore.extractCommandStringArg(command.arguments?.firstOrNull())
                        PbRunner.runDepVerb(project, "tidy", explicitRoot, contextFile)
                    }
                    "pb.dep.download" -> {
                        val explicitRoot = PbCore.extractCommandStringArg(command.arguments?.firstOrNull())
                        PbRunner.runDepVerb(project, "download", explicitRoot, contextFile)
                    }
                    "pb.test", "pb.test.rule" -> {
                        val label = command.title.ifBlank { command.command }
                        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Running $label...", true) {
                            override fun run(indicator: ProgressIndicator) {
                                try {
                                    val raw = lspClient.sendRequestSync { lsp4jServer ->
                                        lsp4jServer.workspaceService.executeCommand(
                                            ExecuteCommandParams(command.command, command.arguments ?: emptyList()),
                                        )
                                    }
                                    if (raw == null) {
                                        PbRunner.notifyWarn(project, "$label did not return a result from pb lsp.")
                                        return
                                    }
                                    val norm = PbCore.normalizeTestCommandResult(raw)
                                    val (ok, msg) = PbCore.formatTestResultNotification(label, norm)
                                    if (ok) {
                                        PbRunner.notifyInfo(project, msg)
                                    } else {
                                        PbRunner.notifyWarn(project, msg)
                                    }
                                } catch (e: ProcessCanceledException) {
                                    throw e
                                } catch (e: Exception) {
                                    PbRunner.notifyError(project, "$label failed: ${e.message ?: e.toString()}")
                                }
                            }
                        })
                    }
                    else -> super.executeCommand(lspClient, contextFile, command)
                }
            }
        }
    }

    companion object {
        fun isSupportedLocalFile(file: VirtualFile): Boolean {
            return !file.isDirectory && file.isInLocalFileSystem && PbCore.isSupportedFileName(file.name)
        }
    }
}
