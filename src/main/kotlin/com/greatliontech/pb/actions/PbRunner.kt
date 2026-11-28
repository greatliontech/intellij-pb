package com.greatliontech.pb.actions

import com.greatliontech.pb.core.PbCore
import com.greatliontech.pb.lsp.PbLspLifecycle
import com.greatliontech.pb.settings.PbSettings
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.charset.StandardCharsets
import java.nio.file.Path

object PbRunner {
    private const val NOTIFICATION_GROUP = "pb Notifications"

    internal fun formatNotificationHtml(raw: String): String {
        return StringUtil.escapeXmlEntities(raw)
            .replace("\r\n", "\n")
            .replace("\n", "<br/>")
    }

    fun notifyInfo(project: Project, content: String) {
        if (project.isDisposed) return
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("pb", formatNotificationHtml(content), NotificationType.INFORMATION)
            .notify(project)
    }

    fun notifyWarn(project: Project, content: String) {
        if (project.isDisposed) return
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("pb", formatNotificationHtml(content), NotificationType.WARNING)
            .notify(project)
    }

    fun notifyError(project: Project, content: String) {
        if (project.isDisposed) return
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("pb", formatNotificationHtml(content), NotificationType.ERROR)
            .notify(project)
    }

    private fun runOnEdt(project: Project, block: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            if (!project.isDisposed) {
                block()
            }
        } else {
            app.invokeLater({
                if (!project.isDisposed) {
                    block()
                }
            })
        }
    }

    fun resolveTargetRoot(
        project: Project,
        explicitRoot: String? = null,
        contextFile: VirtualFile? = null,
    ): Path? {
        if (!explicitRoot.isNullOrBlank()) {
            return PbCore.evalExistingPath(Path.of(explicitRoot.trim()))
        }
        val rawVf = contextFile ?: FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        val vf = rawVf?.takeIf { it.isInLocalFileSystem && !PbCore.isCachedReadOnlyPath(it.path) }
        val base = project.basePath
        val basePath = base?.takeIf { it.isNotBlank() }?.let { PbCore.evalExistingPath(Path.of(it)) }

        if (vf != null) {
            val path = Path.of(vf.path)
            val discovered = PbCore.discoverProjectRoot(path)
            if (discovered != null) {
                return discovered
            }
            val evalVf = PbCore.evalExistingPath(path)
            if (basePath != null && evalVf.startsWith(basePath)) {
                return PbCore.discoverProjectRoot(basePath) ?: basePath
            }
            return if (vf.isDirectory) evalVf else evalVf.parent
        }
        if (basePath != null) {
            return PbCore.discoverProjectRoot(basePath) ?: basePath
        }
        return null
    }

    private fun collectActiveScopeRoots(
        project: Project,
        targetRoot: Path,
    ): List<Path> {
        val roots = linkedSetOf<Path>(PbCore.evalExistingPath(targetRoot))
        val wsRoot = project.basePath
        if (!wsRoot.isNullOrBlank()) {
            try {
                roots.add(PbCore.evalExistingPath(Path.of(wsRoot)))
            } catch (_: Exception) {
                // Ignore malformed basePath.
            }
        }
        val st = PbSettings.getInstance(project).state
        for (inc in st.includePaths) {
            val resolved = PbCore.resolveSettingPath(inc, wsRoot)
            if (resolved.isNotEmpty()) {
                try {
                    roots.add(PbCore.evalExistingPath(Path.of(resolved)))
                } catch (_: Exception) {
                    // Ignore malformed include path.
                }
            }
        }
        return roots.toList()
    }

    /**
     * Flushes unsaved local `pb` documents scoped strictly to [targetRoot] and configured project
     * roots so CLI subprocesses never read stale `.proto` or rule files on disk while leaving
     * `pb.lock`, non-`pb` files, un-governed manifests, and other open IDE project windows untouched.
     * Must be called on the EDT.
     */
    internal fun flushScopedPbDocuments(
        project: Project,
        targetRoot: Path,
        explicitConfigPath: String? = null,
        includeManifests: Boolean,
        extraRoots: List<Path> = emptyList(),
    ) {
        val scopeRoots = collectActiveScopeRoots(project, targetRoot) +
            extraRoots.map { PbCore.evalExistingPath(it) }
        val st = PbSettings.getInstance(project).state
        val cfgRaw = explicitConfigPath?.takeIf { it.isNotBlank() }
            ?: PbCore.resolveSettingPath(st.configPath, project.basePath)
        val explicitCfgFile = cfgRaw.takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { PbCore.evalExistingPath(Path.of(raw)) }.getOrNull()
        }

        val fdm = FileDocumentManager.getInstance()
        for (doc in fdm.unsavedDocuments) {
            val vf = fdm.getFile(doc) ?: continue
            if (!vf.isInLocalFileSystem || !vf.isWritable) continue
            val name = vf.name
            if (name == "pb.lock" || PbCore.isCachedReadOnlyPath(vf.path)) continue
            val evalVf = try {
                PbCore.evalExistingPath(Path.of(vf.path))
            } catch (_: Exception) {
                continue
            }
            if (includeManifests && explicitCfgFile != null && evalVf == explicitCfgFile) {
                fdm.saveDocument(doc)
                continue
            }
            if (!includeManifests && (name == "pb.yaml" || name == "pb.work")) continue
            if (!PbCore.isSupportedFileName(name)) continue
            if (scopeRoots.any { evalVf.startsWith(it) }) {
                fdm.saveDocument(doc)
            }
        }
    }

    internal fun collectDirtyGovernedManifests(
        targetRoot: Path,
        dirtyDocs: List<Pair<Document, VirtualFile>>,
        explicitConfigPath: String?,
    ): List<Pair<Document, VirtualFile>> {
        val wantWorkKey = PbCore.normalizeFsPathKey(targetRoot.resolve("pb.work").toString())
        val openWorkTexts = dirtyDocs
            .filter { (_, vf) -> PbCore.normalizeFsPathKey(vf.path) == wantWorkKey }
            .map { (doc, _) -> doc.text }

        val governedKeys = PbCore.collectGovernedManifestPaths(targetRoot, explicitConfigPath, openWorkTexts)
            .map { PbCore.normalizeFsPathKey(it.toString()) }
            .toSet()

        return dirtyDocs.filter { (_, vf) ->
            governedKeys.contains(PbCore.normalizeFsPathKey(vf.path))
        }
    }

    /**
     * Enforces clean `pb.lock` (refusing rather than silently overwriting unsaved editor changes),
     * prompts to save modified governed `pb.yaml` / `pb.work` documents (including newly added
     * `use` members in an unsaved `pb.work` buffer), and flushes scoped `.proto` / rule buffers.
     * Must be called on the EDT.
     */
    fun ensureCleanManifestAndLockState(
        project: Project,
        targetRoot: Path,
        opLabel: String,
        explicitConfigPath: String?,
    ): Boolean {
        val fdm = FileDocumentManager.getInstance()
        val dirtyDocs = fdm.unsavedDocuments.mapNotNull { doc ->
            val vf = fdm.getFile(doc)
            if (vf != null && vf.isInLocalFileSystem) doc to vf else null
        }

        val lockConflict = PbCore.findDirtyLockConflict(
            targetRoot.toString(),
            dirtyDocs.map { it.second.path },
        )
        if (lockConflict != null) {
            notifyError(
                project,
                "Cannot run \"$opLabel\": $lockConflict has unsaved editor changes. Save or revert pb.lock first.",
            )
            return false
        }

        val dirtyManifests = collectDirtyGovernedManifests(targetRoot, dirtyDocs, explicitConfigPath)
        if (dirtyManifests.isNotEmpty()) {
            if (ApplicationManager.getApplication().isHeadlessEnvironment) {
                notifyError(
                    project,
                    "Cannot run \"$opLabel\": unsaved manifest changes in ${dirtyManifests.first().second.path}.",
                )
                return false
            }
            val names = dirtyManifests.joinToString(", ") { it.second.name }
            val ans = Messages.showYesNoDialog(
                project,
                "$names has unsaved changes. Save before running \"$opLabel\"?",
                "Save Modified Manifests",
                "Save and Run",
                "Cancel",
                Messages.getQuestionIcon(),
            )
            if (ans != Messages.YES) {
                return false
            }
            for ((doc, _) in dirtyManifests) {
                fdm.saveDocument(doc)
                if (fdm.isDocumentUnsaved(doc)) {
                    return false
                }
            }
        }

        flushScopedPbDocuments(project, targetRoot, explicitConfigPath, includeManifests = false)
        return true
    }

    fun runDepVerb(
        project: Project,
        subverb: String,
        explicitRoot: String? = null,
        contextFile: VirtualFile? = null,
    ) {
        runOnEdt(project) {
            val root = resolveTargetRoot(project, explicitRoot, contextFile)
            if (root == null) {
                notifyError(project, "Open a project folder or .proto / pb.yaml file first.")
                return@runOnEdt
            }
            val settings = PbSettings.getInstance(project)
            val resolvedCfg = PbCore.resolveSettingPath(settings.state.configPath, project.basePath)
            val label = "pb dep $subverb"
            if (!ensureCleanManifestAndLockState(project, root, label, resolvedCfg)) {
                return@runOnEdt
            }
            val refreshFiles = listOf(root.resolve("pb.lock")) + PbCore.collectGovernedManifestPaths(root, resolvedCfg)
            executeBackgroundCli(
                project = project,
                title = "Running $label...",
                commandLabel = label,
                workDir = root,
                args = listOf("dep", subverb),
                refreshPaths = refreshFiles,
                refreshRecursive = false,
                onSuccess = {
                    runOnEdt(project) {
                        PbLspLifecycle.restart(project)
                        notifyInfo(project, "$label completed.")
                    }
                },
            )
        }
    }

    fun runGenerate(project: Project, contextFile: VirtualFile? = null) {
        runOnEdt(project) {
            val root = resolveTargetRoot(project, null, contextFile)
            if (root == null) {
                notifyError(project, "Open a project folder or .proto / pb.yaml file first.")
                return@runOnEdt
            }
            val settings = PbSettings.getInstance(project)
            val st = settings.state
            val wsRoot = project.basePath
            val resolvedCfg = PbCore.resolveSettingPath(st.configPath, wsRoot)
            val label = "pb generate"
            if (!ensureCleanManifestAndLockState(project, root, label, resolvedCfg)) {
                return@runOnEdt
            }
            val args = mutableListOf("generate")
            PbCore.appendCliContextArgs(args, st.includePaths, st.configPath, wsRoot)

            executeBackgroundCli(
                project = project,
                title = "Running $label...",
                commandLabel = label,
                workDir = root,
                args = args,
                refreshPaths = listOf(root),
                refreshRecursive = true,
                onSuccess = { notifyInfo(project, "$label completed.") },
            )
        }
    }

    fun runCheck(project: Project, contextFile: VirtualFile? = null) {
        runOnEdt(project) {
            val root = resolveTargetRoot(project, null, contextFile)
            if (root == null) {
                notifyError(project, "Open a project folder or .proto / pb.yaml file first.")
                return@runOnEdt
            }
            val st = PbSettings.getInstance(project).state
            val resolvedCfg = PbCore.resolveSettingPath(st.configPath, project.basePath)
            flushScopedPbDocuments(project, root, resolvedCfg, includeManifests = true)
            val args = mutableListOf("check")
            PbCore.appendCliContextArgs(args, st.includePaths, st.configPath, project.basePath)

            executeBackgroundCli(
                project = project,
                title = "Running pb check...",
                commandLabel = "pb check",
                workDir = root,
                args = args,
                refreshPaths = emptyList(),
                refreshRecursive = false,
                onSuccess = { out ->
                    if (out.isNotEmpty()) {
                        notifyWarn(project, "pb check completed with warnings:\n$out")
                    } else {
                        notifyInfo(project, "pb check passed with zero findings.")
                    }
                },
            )
        }
    }

    fun runBreaking(project: Project, contextFile: VirtualFile? = null) {
        runOnEdt(project) {
            val root = resolveTargetRoot(project, null, contextFile)
            if (root == null) {
                notifyError(project, "Open a project folder or .proto / pb.yaml file first.")
                return@runOnEdt
            }
            val st = PbSettings.getInstance(project).state
            val baseline = Messages.showInputDialog(
                project,
                "Git ref, directory, or archive for --against (leave blank to use pb.yaml breaking.against):",
                "pb: Breaking Diff Against Baseline",
                null,
                st.breakingBaseline,
                null,
            ) ?: return@runOnEdt

            val resolvedCfg = PbCore.resolveSettingPath(st.configPath, project.basePath)
            flushScopedPbDocuments(project, root, resolvedCfg, includeManifests = true)
            val args = mutableListOf("breaking")
            val expandedBaseline = PbCore.expandWorkspaceVar(baseline, project.basePath)
            if (expandedBaseline.isNotEmpty()) {
                args.add("--against")
                args.add(expandedBaseline)
            }
            PbCore.appendCliContextArgs(args, st.includePaths, st.configPath, project.basePath)

            executeBackgroundCli(
                project = project,
                title = "Running pb breaking...",
                commandLabel = "pb breaking",
                workDir = root,
                args = args,
                refreshPaths = emptyList(),
                refreshRecursive = false,
                onSuccess = { out ->
                    if (out.isNotEmpty()) {
                        notifyWarn(project, "pb breaking completed with warnings:\n$out")
                    } else {
                        notifyInfo(project, "pb breaking passed with zero breaking changes.")
                    }
                },
            )
        }
    }

    internal fun resolveTestExecutionPlan(
        project: Project,
        contextFile: VirtualFile? = null,
    ): Pair<Path, List<String>>? {
        val rawVf = contextFile ?: FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        val suiteVf = rawVf?.takeIf {
            !it.isDirectory &&
                it.isInLocalFileSystem &&
                !PbCore.isCachedReadOnlyPath(it.path) &&
                PbCore.isRuleSuiteFileName(it.name)
        }
        if (suiteVf != null) {
            val suitePath = PbCore.evalExistingPath(Path.of(suiteVf.path))
            val targetArg = if (suiteVf.name.endsWith(".rules.yaml")) {
                (suitePath.parent ?: suitePath).toString()
            } else {
                suitePath.toString()
            }
            val workDir = PbCore.discoverProjectRoot(suitePath)
                ?: PbCore.discoverEnclosingWorkRoot(suitePath)
                ?: resolveTargetRoot(project, null, suiteVf)
                ?: (suitePath.parent ?: suitePath)
            return workDir to listOf(targetArg)
        }
        val root = resolveTargetRoot(project, null, contextFile) ?: return null
        return root to emptyList()
    }

    fun runTest(project: Project, contextFile: VirtualFile? = null) {
        runOnEdt(project) {
            val plan = resolveTestExecutionPlan(project, contextFile)
            if (plan == null) {
                notifyError(project, "Open a project folder or rule file first.")
                return@runOnEdt
            }
            val (workDir, targets) = plan
            val st = PbSettings.getInstance(project).state
            val resolvedCfg = PbCore.resolveSettingPath(st.configPath, project.basePath)
            val extraTargetPaths = targets.mapNotNull { runCatching { Path.of(it) }.getOrNull() }
            flushScopedPbDocuments(project, workDir, resolvedCfg, includeManifests = true, extraRoots = extraTargetPaths)

            val args = mutableListOf("test")
            args.addAll(targets)
            PbCore.appendCliContextArgs(args, st.includePaths, st.configPath, project.basePath)

            executeBackgroundCli(
                project = project,
                title = "Running pb test...",
                commandLabel = "pb test",
                workDir = workDir,
                args = args,
                refreshPaths = emptyList(),
                refreshRecursive = false,
                onSuccess = { out -> notifyInfo(project, out.ifBlank { "pb test passed." }) },
            )
        }
    }

    private fun executeBackgroundCli(
        project: Project,
        title: String,
        commandLabel: String,
        workDir: Path,
        args: List<String>,
        refreshPaths: List<Path>,
        refreshRecursive: Boolean,
        onSuccess: (String) -> Unit,
    ) {
        val pbPath = PbSettings.getInstance(project).effectivePbPath
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                val cmd = GeneralCommandLine()
                    .withExePath(pbPath)
                    .withParameters(args)
                    .withWorkDirectory(workDir.toFile())
                    .withCharset(StandardCharsets.UTF_8)

                try {
                    val out = CapturingProcessHandler(cmd).runProcessWithProgressIndicator(indicator)
                    if (refreshPaths.isNotEmpty()) {
                        LocalFileSystem.getInstance().refreshIoFiles(
                            refreshPaths.map { it.toFile() },
                            false,
                            refreshRecursive,
                            null,
                        )
                    }
                    val combined = listOf(out.stdout.trim(), out.stderr.trim())
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                    if (out.isCancelled) {
                        return
                    }
                    if (out.exitCode == 0) {
                        onSuccess(combined)
                    } else {
                        notifyWarn(project, "$commandLabel exited with ${out.exitCode}:\n$combined")
                    }
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    notifyError(project, "Failed to run \"$pbPath\": ${e.message ?: e.toString()}")
                }
            }
        })
    }
}
