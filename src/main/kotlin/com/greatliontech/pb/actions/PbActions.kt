package com.greatliontech.pb.actions

import com.greatliontech.pb.lsp.PbLspLifecycle
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys

abstract class PbBaseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }
}

class PbCheckAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runCheck(project, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbBreakingAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runBreaking(project, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbGenerateAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runGenerate(project, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbTidyAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runDepVerb(project, "tidy", null, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbDownloadAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runDepVerb(project, "download", null, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbTestAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbRunner.runTest(project, e.getData(CommonDataKeys.VIRTUAL_FILE))
    }
}

class PbRestartServerAction : PbBaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PbLspLifecycle.restart(project)
        PbRunner.notifyInfo(project, "Restarted pb language server.")
    }
}
